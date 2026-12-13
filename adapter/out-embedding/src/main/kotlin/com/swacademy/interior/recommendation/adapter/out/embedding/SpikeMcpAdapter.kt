package com.swacademy.interior.recommendation.adapter.out.embedding

import com.swacademy.interior.recommendation.application.port.out.PersonalTastePort
import com.swacademy.interior.recommendation.application.port.out.ReviewerScores
import com.swacademy.interior.recommendation.application.port.out.ReviewerTastePort
import com.swacademy.interior.recommendation.application.port.out.TasteScores
import com.swacademy.interior.recommendation.domain.PairModelKind
import com.swacademy.interior.recommendation.domain.ProductId
import com.swacademy.interior.recommendation.domain.ReviewerModel
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 회원 취향 점수를 SPiKE 추천 서버(MCP)에서 받는다. 예전에는 팀원이 내보낸 벡터 파일을 직접 읽었지만,
 * 이제 SPiKE 를 읽는 곳은 SPiKE 서버 한 곳이다 (같은 묶음, 같은 계산). 순위는 지금처럼 이 서비스의 규칙이 정하고
 * SPiKE 점수는 그 한 신호다.
 *
 * 도메인: interior_dining (다이닝), interior_room (방 꾸미기, 사진 글로 만든 상품 1만여 개 포함). 두 모델의 벡터는
 * 서로 비교할 수 없어 섞지 않는다 (다이닝을 먼저 본다, 예전 폴더 순서와 같다).
 *
 *   tasteScores        score_items(user_items = 담은 상품, candidates): 담은 상품 벡터 평균 · 후보 벡터 (내적)
 *   userScores         score_items(user_id = 리뷰어, candidates): 학습된 사용자 벡터 · 후보 벡터
 *   pairScores         score_items(viewing_item = 기준 상품, purpose similar): 기준 상품과 후보의 코사인
 *   topFor             recommend(user_id, purpose raw): 규칙 없이 모델 점수 순서 (산 상품만 빠짐)
 *   similarReviewers   similar_users(user_id): 사용자 벡터가 가까운 리뷰어 (코사인)
 *
 * SPiKE 서버가 꺼져 있거나 닿지 않으면 점수 없이(취향 없이) 추천한다: 그동안(down-for) 다시 부르지 않아
 * 페이지가 시간 초과를 기다리지 않는다. 회원이 모델에 없거나 기준이 없다는 거절은 그 모델의 점수만 빈다.
 */
@Component
class SpikeMcpAdapter(
    private val properties: SpikeProperties,
    private val clock: Clock = Clock.systemUTC(),
) : PersonalTastePort, ReviewerTastePort {
    private val log = LoggerFactory.getLogger(javaClass)
    private val client = if (properties.isConfigured()) {
        SpikeMcpClient(properties.mcpUrl, properties.key, properties.connectTimeout, properties.readTimeout)
    } else null

    @Volatile
    private var downUntil: Instant = Instant.MIN

    init {
        if (client == null) log.info("interior.spike.mcp-url 이나 key 가 없어 회원 취향 없이 추천합니다")
        else log.info("회원 취향: SPiKE 서버 {}", properties)
    }

    override fun isEnabled(): Boolean = client != null

    override fun tasteScores(likedIds: List<ProductId>, candidateIds: List<ProductId>): TasteScores {
        if (likedIds.isEmpty() || candidateIds.isEmpty()) return TasteScores.NONE
        val basis = mapOf("user_items" to likedIds.map { it.value })
        val scores = mutableMapOf<ProductId, Double>()
        val used = mutableSetOf<String>()
        var rest = candidateIds
        for (domain in DOMAINS.values) {
            if (rest.isEmpty()) break
            val found = scoreItems(domain, rest, basis) ?: continue // 이 모델 쪽 상품을 담은 적이 없음
            scores += found.first
            used += found.second
            rest = rest.filter { it !in found.first }
        }
        return if (scores.isEmpty()) TasteScores.NONE else TasteScores(scores, used)
    }

    override fun userScores(model: ReviewerModel, userId: String, candidateIds: List<ProductId>): TasteScores {
        if (candidateIds.isEmpty()) return TasteScores.NONE
        val (scores, version) = scoreItems(DOMAINS.getValue(model), candidateIds, mapOf("user_id" to userId))
            ?: return TasteScores.NONE
        return if (scores.isEmpty()) TasteScores.NONE else TasteScores(scores, setOf(version))
    }

    /** 기준 상품이 있는 모델에서만 (모델끼리는 비교할 수 없다). 어느 모델에도 없으면 NONE */
    override fun pairScores(anchorId: ProductId, candidateIds: List<ProductId>): TasteScores {
        if (candidateIds.isEmpty()) return TasteScores.NONE
        val basis = mapOf("viewing_item" to anchorId.value, "purpose" to "similar")
        for (domain in DOMAINS.values) {
            val (scores, version) = scoreItems(domain, candidateIds, basis) ?: continue // 기준 상품이 이 모델에 없음
            if (scores.isNotEmpty()) return TasteScores(scores, setOf(version), PairModelKind.LEARNED)
        }
        return TasteScores.NONE
    }

    /**
     * 모델 점수 순서 그대로 (규칙 없음). 서버는 학습 데이터의 구매만 빼므로, 이 서비스가 아는 리뷰(exclude)만큼
     * 넉넉히 받아 뺀 뒤 limit 개를 남긴다
     */
    override fun topFor(model: ReviewerModel, reviewerId: String, limit: Int, exclude: Set<ProductId>): ReviewerScores {
        val n = (limit + exclude.size).coerceIn(1, MAX_RAW_N)
        val result = call("recommend", mapOf("domain" to DOMAINS.getValue(model), "user_id" to reviewerId, "purpose" to "raw", "n" to n))
            ?: return ReviewerScores.NONE
        val items = result.path("items")
            .mapNotNull { ProductId(it.path("item_id").asString()) to it.path("model_score").asDouble() }
            .filter { it.first !in exclude }
            .take(limit)
        return ReviewerScores(items, result.path("model_version").asString())
    }

    override fun similarReviewers(model: ReviewerModel, reviewerId: String, limit: Int): List<Pair<String, Double>> {
        if (limit < 1) return emptyList()
        val result = call("similar_users", mapOf("domain" to DOMAINS.getValue(model), "user_id" to reviewerId, "n" to limit.coerceAtMost(MAX_USERS)))
            ?: return emptyList()
        return result.path("users").mapNotNull { it.path("user_id").asString() to it.path("cosine").asDouble() }
    }

    /** 후보마다의 점수 (묶음에 없는 후보는 빠짐)와 모델 버전. 후보가 많으면 나눠 부른다. 거절되면 null */
    private fun scoreItems(domain: String, candidateIds: List<ProductId>, basis: Map<String, Any?>): Pair<Map<ProductId, Double>, String>? {
        val scores = mutableMapOf<ProductId, Double>()
        var version = ""
        for (chunk in candidateIds.map { it.value }.distinct().chunked(MAX_CANDIDATES)) {
            val result = call("score_items", basis + mapOf("domain" to domain, "candidates" to chunk)) ?: return null
            version = result.path("model_version").asString()
            for (item in result.path("items")) {
                val score = item.path("score")
                if (score.isNumber) scores[ProductId(item.path("item_id").asString())] = score.asDouble()
            }
        }
        return scores to version
    }

    /** 도구 하나를 부른다. 서버가 꺼졌으면(또는 방금 닿지 않았으면) null, 거절도 null */
    private fun call(tool: String, arguments: Map<String, Any?>): JsonNode? {
        val c = client ?: return null
        if (clock.instant().isBefore(downUntil)) return null
        return try {
            c.call(tool, arguments)
        } catch (e: SpikeToolException) {
            log.debug("SPiKE {} 거절 ({}): {}", tool, arguments["domain"], e.message)
            null
        } catch (e: SpikeUnavailableException) {
            downUntil = clock.instant().plus(properties.downFor)
            log.warn("SPiKE 서버를 쓸 수 없어 {}초 동안 취향 없이 추천합니다: {}", properties.downFor.seconds, e.message)
            null
        }
    }

    companion object {
        val DOMAINS = linkedMapOf(ReviewerModel.DINING to "interior_dining", ReviewerModel.ROOM to "interior_room")
        /** 서버의 한도 (mySPiKE-serving: score_items 후보 1,000개, purpose raw 300개, similar_users 100명) */
        const val MAX_CANDIDATES = 1_000
        const val MAX_RAW_N = 300
        const val MAX_USERS = 100
    }
}

/**
 * SPiKE 추천 서버 (interior.spike). 주소와 키가 둘 다 있어야 켜진다. 키는 SPiKE 쪽에서 받은 interior 사이트 키
 * (spk_interior_…, .env 의 SPIKE_KEY) 이고 로그에 남기지 않는다
 * @param mcpUrl 예: http://host.docker.internal:9301/mcp (docker 안에서), http://127.0.0.1:9301/mcp (로컬)
 * @param downFor 서버에 닿지 않은 뒤 다시 부르지 않고 취향 없이 추천하는 시간
 * @param agentUrl SPiKE 추천 에이전트 (A2A, a2a_server.py). 예: http://host.docker.internal:9302/ (docker 안에서). 비우면 도우미가 ask_spike 를 쓰지 않는다
 * @param agentTimeout 에이전트 응답을 기다리는 시간 (에이전트는 한 메시지에 30초를 넘기면 스스로 실패한다: 안내서 3.5)
 */
@ConfigurationProperties(prefix = "interior.spike")
data class SpikeProperties(
    val mcpUrl: String = "",
    val key: String = "",
    val connectTimeout: Duration = Duration.ofSeconds(2),
    val readTimeout: Duration = Duration.ofSeconds(5),
    val downFor: Duration = Duration.ofSeconds(30),
    val agentUrl: String = "",
    val agentTimeout: Duration = Duration.ofSeconds(35),
) {
    fun isConfigured(): Boolean = mcpUrl.isNotBlank() && key.isNotBlank()

    fun isAgentConfigured(): Boolean = agentUrl.isNotBlank() && key.isNotBlank()

    override fun toString(): String =
        "SpikeProperties(mcpUrl=$mcpUrl, agentUrl=${agentUrl.ifBlank { "없음" }}, key=${if (key.isBlank()) "없음" else "있음"}, readTimeout=$readTimeout, downFor=$downFor)"
}

@Configuration
@EnableConfigurationProperties(SpikeProperties::class)
class SpikeConfig
