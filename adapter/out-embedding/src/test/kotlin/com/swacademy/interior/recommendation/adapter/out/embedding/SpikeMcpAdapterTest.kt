package com.swacademy.interior.recommendation.adapter.out.embedding

import com.sun.net.httpserver.HttpServer
import com.swacademy.interior.recommendation.application.port.out.TasteScores
import com.swacademy.interior.recommendation.domain.PairModelKind
import com.swacademy.interior.recommendation.domain.ProductId
import com.swacademy.interior.recommendation.domain.ReviewerModel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 가짜 SPiKE MCP 서버 (「SPiKE 사이트 호출 안내서」 2장의 HTTP 모양: initialize → 세션 번호 → notifications/initialized
 * → tools/call, 모르는 세션은 404, 도구 거절은 isError) 에 어댑터를 붙여 본다
 */
class SpikeMcpAdapterTest {

    private val json = JsonMapper.builder().addModule(kotlinModule()).build()

    /** 받은 도구 호출 (이름, 인자) */
    private val calls = mutableListOf<Pair<String, Map<String, Any?>>>()
    private val auths = mutableListOf<String?>()
    private var initializes = 0
    private var session = "s1"
    private var status = 200

    /** 있으면 tools/call 에 JSON-RPC 답 대신 이 본문을 그대로 돌려준다 (모양이 틀린 답) */
    private var raw: String? = null

    /** 도구 이름·인자 → structuredContent, 또는 거절 이유 (String) */
    private var tools: (String, Map<String, Any?>) -> Any = { _, _ -> emptyMap<String, Any>() }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/mcp") { ex ->
            auths += ex.requestHeaders.getFirst("Authorization")
            @Suppress("UNCHECKED_CAST")
            val body = json.readValue(ex.requestBody.readAllBytes(), Map::class.java) as Map<String, Any?>
            val (code, out) = when {
                status != 200 -> status to ""
                body["method"] == "initialize" -> {
                    initializes++
                    ex.responseHeaders.add("mcp-session-id", session)
                    200 to json.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to body["id"], "result" to mapOf("protocolVersion" to "2025-11-25")))
                }
                body["method"] == "notifications/initialized" -> 202 to ""
                ex.requestHeaders.getFirst("mcp-session-id") != session -> 404 to """{"error": "Session not found"}"""
                raw != null -> 200 to raw!!
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val params = body["params"] as Map<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val args = params["arguments"] as Map<String, Any?>
                    val name = params["name"] as String
                    calls += name to args
                    val result = when (val answer = tools(name, args)) {
                        is String -> mapOf("isError" to true, "content" to listOf(mapOf("type" to "text", "text" to "Error executing tool $name: $answer")))
                        else -> mapOf("isError" to false, "content" to listOf(mapOf("type" to "text", "text" to "{}")), "structuredContent" to answer)
                    }
                    200 to json.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to body["id"], "result" to result))
                }
            }
            val bytes = out.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        start()
    }

    private val url = "http://127.0.0.1:${server.address.port}/mcp"

    private var stopped = false

    @AfterEach
    fun stop() {
        if (!stopped) server.stop(0)
    }

    private var now = Instant.parse("2026-12-13T00:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    private fun adapter(key: String = "spk_interior_test") =
        SpikeMcpAdapter(SpikeProperties(mcpUrl = url, key = key, downFor = Duration.ofSeconds(30)), clock)

    private fun ids(vararg s: String) = s.map(::ProductId)

    /** score_items 응답: 후보마다 scores 의 값 (없으면 null) */
    private fun scored(args: Map<String, Any?>, scores: Map<String, Double>, version: String = "v1") = mapOf(
        "domain" to args["domain"], "model_version" to version, "basis" to "user_items",
        "items" to (args["candidates"] as List<*>).map { mapOf("item_id" to it, "score" to scores[it]) },
    )

    private fun scoresOf(t: TasteScores) = t.scores.mapKeys { it.key.value }

    @Test
    fun `담은 상품 취향은 다이닝 먼저, 남은 후보만 방 모델에 묻는다`() {
        tools = { _, args ->
            when (args["domain"]) {
                "interior_dining" -> scored(args, mapOf("A" to 2.0, "B" to 1.0), "d1")
                else -> scored(args, mapOf("BED" to 0.5), "r1")
            }
        }
        val result = adapter().tasteScores(ids("A", "BED"), ids("A", "B", "BED", "X"))
        assertThat(scoresOf(result)).isEqualTo(mapOf("A" to 2.0, "B" to 1.0, "BED" to 0.5))
        assertThat(result.modelVersions).containsExactlyInAnyOrder("d1", "r1")
        assertThat(calls.map { it.second["domain"] to it.second["candidates"] }).containsExactly(
            "interior_dining" to listOf("A", "B", "BED", "X"),
            "interior_room" to listOf("BED", "X"),
        )
        assertThat(calls[0].second["user_items"]).isEqualTo(listOf("A", "BED"))
        assertThat(auths).allMatch { it == "Bearer spk_interior_test" }
        assertThat(initializes).isEqualTo(1) // 세션은 이어서 쓴다
    }

    @Test
    fun `한 모델 쪽 상품을 담은 적이 없으면 그 모델 점수만 빈다`() {
        tools = { _, args ->
            if (args["domain"] == "interior_dining") "기준이 없습니다: user_items의 상품이 모두 묶음에 없습니다"
            else scored(args, mapOf("BED" to 0.5))
        }
        assertThat(scoresOf(adapter().tasteScores(ids("BED2"), ids("BED", "A")))).isEqualTo(mapOf("BED" to 0.5))
        tools = { _, _ -> "기준이 없습니다" }
        assertThat(adapter().tasteScores(ids("Z"), ids("A"))).isSameAs(TasteScores.NONE)
    }

    @Test
    fun `후보가 천 개를 넘으면 나눠 묻는다`() {
        tools = { _, args -> scored(args, (args["candidates"] as List<*>).associate { it as String to 1.0 }) }
        val many = (1..1500).map { ProductId("P$it") }
        assertThat(adapter().userScores(ReviewerModel.DINING, "R1", many).scores).hasSize(1500)
        assertThat(calls.map { (it.second["candidates"] as List<*>).size }).containsExactly(1000, 500)
        assertThat(calls).allMatch { it.second["user_id"] == "R1" && it.second["domain"] == "interior_dining" }
    }

    @Test
    fun `기준 상품 어울림은 기준 상품이 있는 모델의 코사인`() {
        tools = { _, args ->
            if (args["domain"] == "interior_dining") "묶음에 없는 상품입니다 (viewing_item): BED"
            else scored(args, mapOf("C1" to 0.9, "C2" to -0.1), "r1")
        }
        val result = adapter().pairScores(ProductId("BED"), ids("C1", "C2", "C3"))
        assertThat(scoresOf(result)).isEqualTo(mapOf("C1" to 0.9, "C2" to -0.1))
        assertThat(result.pairKind).isEqualTo(PairModelKind.LEARNED)
        assertThat(result.modelVersions).containsExactly("r1")
        assertThat(calls.last().second).containsEntry("viewing_item", "BED").containsEntry("purpose", "similar")
    }

    @Test
    fun `리뷰어 추천은 규칙 없는 모델 순서에서 이 서비스가 아는 리뷰를 뺀다`() {
        tools = { _, args ->
            mapOf("model_version" to "r1", "items" to (1..(args["n"] as Int)).map { mapOf("item_id" to "P$it", "model_score" to 10.0 - it) })
        }
        val result = adapter().topFor(ReviewerModel.ROOM, "R1", 3, exclude = ids("P2", "P9").toSet())
        assertThat(result.items.map { it.first.value to it.second }).containsExactly("P1" to 9.0, "P3" to 7.0, "P4" to 6.0)
        assertThat(result.modelVersion).isEqualTo("r1")
        assertThat(calls.single()).isEqualTo("recommend" to mapOf("domain" to "interior_room", "user_id" to "R1", "purpose" to "raw", "n" to 5))
    }

    @Test
    fun `비슷한 리뷰어`() {
        tools = { _, _ -> mapOf("users" to listOf(mapOf("user_id" to "R2", "cosine" to 0.8), mapOf("user_id" to "R3", "cosine" to 0.1))) }
        assertThat(adapter().similarReviewers(ReviewerModel.DINING, "R1", 30)).containsExactly("R2" to 0.8, "R3" to 0.1)
        assertThat(calls.single()).isEqualTo("similar_users" to mapOf("domain" to "interior_dining", "user_id" to "R1", "n" to 30))
        tools = { _, _ -> "학습 데이터에 없는 사용자입니다: R9" }
        assertThat(adapter().similarReviewers(ReviewerModel.DINING, "R9", 30)).isEmpty()
    }

    @Test
    fun `서버를 다시 켜서 세션을 모르면 새로 열고 한 번 더 보낸다`() {
        tools = { _, args -> scored(args, mapOf("A" to 1.0)) }
        val a = adapter()
        a.userScores(ReviewerModel.DINING, "R1", ids("A"))
        session = "s2"
        assertThat(scoresOf(a.userScores(ReviewerModel.DINING, "R1", ids("A")))).isEqualTo(mapOf("A" to 1.0))
        assertThat(initializes).isEqualTo(2)
        assertThat(calls).hasSize(2)
    }

    @Test
    fun `서버에 닿지 않으면 잠시 부르지 않고 취향 없이 추천한다`() {
        status = 401 // 틀린 키
        tools = { _, args -> scored(args, mapOf("A" to 1.0)) }
        val a = adapter()
        assertThat(a.userScores(ReviewerModel.DINING, "R1", ids("A"))).isSameAs(TasteScores.NONE)
        val asked = auths.size
        assertThat(a.tasteScores(ids("A"), ids("A"))).isSameAs(TasteScores.NONE)
        assertThat(a.topFor(ReviewerModel.DINING, "R1", 3, emptySet()).items).isEmpty()
        assertThat(auths).hasSize(asked) // 30초 동안은 묻지 않는다
        status = 200
        now = now.plusSeconds(31)
        assertThat(scoresOf(a.userScores(ReviewerModel.DINING, "R1", ids("A")))).isEqualTo(mapOf("A" to 1.0))
    }

    @Test
    fun `JSON 이 아닌 답은 닿지 않은 것으로 보고 예외 없이 빈 점수`() {
        raw = "<html>proxy error</html>"
        assertThat(adapter().pairScores(ProductId("A"), ids("B"))).isSameAs(TasteScores.NONE)
    }

    @Test
    fun `서버가 꺼져 있어도 예외 없이 빈 점수`() {
        server.stop(0)
        stopped = true
        assertThat(adapter().pairScores(ProductId("A"), ids("B"))).isSameAs(TasteScores.NONE)
    }

    @Test
    fun `주소나 키가 없으면 꺼진 상태이고 아무것도 부르지 않는다`() {
        val off = SpikeMcpAdapter(SpikeProperties(mcpUrl = url, key = ""), clock)
        assertThat(off.isEnabled()).isFalse()
        assertThat(off.tasteScores(ids("A"), ids("A"))).isSameAs(TasteScores.NONE)
        assertThat(auths).isEmpty()
        assertThat(adapter().isEnabled()).isTrue()
        assertThat(SpikeProperties(mcpUrl = url, key = "spk_interior_secret").toString()).doesNotContain("secret").contains("key=있음")
    }
}
