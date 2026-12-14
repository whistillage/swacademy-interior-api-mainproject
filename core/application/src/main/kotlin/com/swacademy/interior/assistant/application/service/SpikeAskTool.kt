package com.swacademy.interior.assistant.application.service

import com.swacademy.interior.assistant.application.port.out.AgentAnswer
import com.swacademy.interior.assistant.application.port.out.AgentMessage
import com.swacademy.interior.assistant.application.port.out.AgentState
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentException
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentPort
import com.swacademy.interior.assistant.application.port.out.ToolSpec
import com.swacademy.interior.assistant.domain.ShoppingCriteria
import com.swacademy.interior.recommendation.application.port.`in`.BrowseCatalogUseCase
import com.swacademy.interior.recommendation.application.port.`in`.ReviewerAccountUseCase
import com.swacademy.interior.recommendation.application.port.`in`.SearchProductsQuery
import com.swacademy.interior.recommendation.domain.CatalogSort
import com.swacademy.interior.recommendation.domain.Category
import com.swacademy.interior.recommendation.domain.PriceRange
import com.swacademy.interior.recommendation.domain.Product
import com.swacademy.interior.recommendation.domain.ProductId
import com.swacademy.interior.recommendation.domain.ReviewerKey
import com.swacademy.interior.recommendation.domain.ReviewerModel
import com.swacademy.interior.shopping.application.port.`in`.BookmarkUseCase
import com.swacademy.interior.shopping.application.port.`in`.CartUseCase
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * 쇼핑 도우미의 ask_spike 도구: 취향·기록을 바탕으로 한 추천을 SPiKE 추천 에이전트(A2A)에 묻는다.
 * 순위는 SPiKE 가 매기고, 이 서비스는 손님의 말과 참고 데이터를 보내고 에이전트가 되물으면 사이트 데이터로 답한다
 * (「SPiKE 사이트 호출 안내서」 3장).
 *
 *   도메인       품목 묶음(scope)이 다이닝(dining_furniture · tableware · table_linens)이면 interior_dining, 아니면 interior_room.
 *               도우미가 준 품목 → 기준 상품 → 보고 있는 화면의 상품 → 연결된 리뷰어 → 담은 상품이 많은 쪽 순서로 정한다
 *   기준         연결된 리뷰어(시연 회원)가 그 도메인이면 user_id, 아니면 북마크·장바구니(user_items), 기준 상품(viewing_item)
 *   후보         도우미가 품목(여러 개)·가격·태그를 넣었으면 그 조건으로 카탈로그를 찾아 첫 메시지에 함께 보낸다 (1,000개까지,
 *               손님 상황 기준의 피할 것은 뺀다. 9-9b 시험: 에이전트가 품목 조건을 되묻지 않고 그냥 추천하는 일이 있어서).
 *               맞는 상품이 없으면 에이전트에 보내지 않고 도우미에게 알린다. 에이전트가 조건을 되물으면(needs candidates)
 *               같은 후보로 답한다 (에이전트의 조건 글은 읽지 않는다)
 *   말한 상품    needs user_items + mentions → 상품 이름 검색으로 ID 를 찾아 보낸다
 *   그 밖의 되묻기 (기준 없음, 도메인 모름, 무엇을 원하는지 모름) → 도우미가 손님에게 묻고, 손님의 답을 다음 ask_spike 로 보낸다
 *
 * 받는 개수는 10개 (손님 상황 기준으로 몇 개가 빠져도 3개가 남게: 9-9b 실험), 손님이 개수를 말하면 그 2배 (20개까지).
 * 에이전트와의 대화(contextId)와 되물은 작업(taskId)은 회원마다 메모리에 둔다 (손님은 매번 새 대화, 다시 켜면 잊는다).
 * 도우미에서 새 채팅을 시작하면 에이전트와도 새 대화로 시작한다. 한 채팅 안에서는 이어 가고, 새 ask_spike 마다
 * 참고 데이터를 모두 다시 보낸다 (에이전트는 새 작업의 참고 데이터로 앞의 칸을 모두 바꾼다)
 *
 * 추천 이유 (SPiKE 단계 B): 에이전트 답의 상품마다 reason 과 목록의 reason_summary 를 [SpikeReasons] 에 적어 둔다.
 * 도우미가 그 상품을 보이면 카드의 한 줄 이유와 맨 위 요약은 Claude 가 쓴 것 대신 이것이 된다 (코드로, 받은 그대로).
 * Claude 에게도 상품마다의 이유를 보여 주어 답 글이 그 안에서 말하게 한다
 */
/** SPiKE 의 추천 이유: 상품 ID → 이유 문장, 목록의 이유 요약 (도우미의 한 번의 답 동안) */
class SpikeReasons {
    val byId: MutableMap<String, String> = linkedMapOf()
    var summary: String? = null
}

@Component
class SpikeAskTool(
    private val agent: RecommendationAgentPort?,
    private val catalog: BrowseCatalogUseCase,
    private val toolbox: CatalogToolbox,
    private val bookmarks: BookmarkUseCase? = null,
    private val carts: CartUseCase? = null,
    private val reviewers: ReviewerAccountUseCase? = null,
) {
    /** 시각 (테스트에서 바꾼다) */
    internal var now: () -> Instant = Instant::now

    private class Talk(val contextId: String, val taskId: String?, val at: Instant)

    private val talks = ConcurrentHashMap<String, Talk>()

    fun isEnabled(): Boolean = agent?.isEnabled() == true

    /** 도우미가 부른 ask_spike 하나를 처리해 모델이 읽을 글을 돌려준다. 찾은 상품은 seen 에 넣는다 */
    fun run(
        input: Map<String, Any?>,
        memberId: String?,
        page: String?,
        criteria: ShoppingCriteria,
        seen: MutableMap<String, Product>,
        /** 도우미의 새 채팅 (앞선 도우미 답이 없음): 에이전트와도 새 대화로 */
        newChat: Boolean = false,
        /** 받은 상품의 SPiKE 순위 (1부터)를 적어 둔다: 도우미가 카드를 보일 때 이 순서로 놓는다 */
        ranks: MutableMap<String, Int>? = null,
        /** 받은 상품의 SPiKE 추천 이유와 목록 요약을 적어 둔다: 도우미가 카드와 요약에 붙인다 */
        reasons: SpikeReasons? = null,
    ): String {
        val port = agent?.takeIf { it.isEnabled() } ?: return UNAVAILABLE
        val words = input.str("customer_words") ?: return "customer_words 가 필요해요 (손님이 한 말)"
        if (newChat && memberId != null) talks.remove(memberId)
        val known = catalog.anchorCategories().toSet()
        val asked = (input["categories"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.trim() } + listOfNotNull(input.str("category"))
        val filter = Filter(
            categories = asked.map(::Category).filter { it in known }.distinct().take(SearchProductsQuery.MAX_CATEGORIES).toSet(),
            price = PriceRange(input.long("min_price"), input.long("max_price")),
            tag = input.str("tag"),
        )
        val about = input.str("item_id")?.let(::productOrNull)
        val reviewer = memberId?.let { reviewers?.reviewerOf(it) }
        val basket = memberId?.let(::basket).orEmpty()
        val domain = filter.categories.take(5).mapNotNull(::domainOfCategory).groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: about?.let(::domainOf)
            ?: pageProduct(page)?.let(::domainOf)
            ?: reviewer?.let { if (it.model == ReviewerModel.DINING) DINING else ROOM }
            ?: basket.groupingBy(::domainOf).eachCount().maxByOrNull { it.value }?.key
        val n = input.long("count")?.let { (it * 2).toInt().coerceIn(DEFAULT_N, MAX_N) } ?: DEFAULT_N

        // 조건이 있으면 후보를 미리 찾는다 (없으면 에이전트에 묻지 않고 도우미에게 알린다)
        val found = if (filter.isEmpty()) emptyList() else candidates(filter, domain, criteria)
        if (!filter.isEmpty() && found.isEmpty()) return noneMatch(filter)
        val pool = found.takeIf { it.isNotEmpty() }?.let { mapOf("candidates" to it) }.orEmpty()

        val talk = memberId?.let { talks[it] }?.takeIf { Duration.between(it.at, now()) < MEMORY }
        var message = if (talk?.taskId != null) {
            // 에이전트가 손님에게 물은 것에 대한 답: 같은 작업으로 손님의 말 (+ 조건이 생겼으면 그 후보)
            AgentMessage(words, pool, talk.contextId, talk.taskId)
        } else {
            AgentMessage(words, basisData(domain, n, reviewer, basket, about) + pool, talk?.contextId)
        }
        repeat(MAX_SITE_ANSWERS + 1) {
            val answer = try {
                port.send(message)
            } catch (e: RecommendationAgentException) {
                memberId?.let(talks::remove)
                return UNAVAILABLE
            }
            remember(memberId, answer.contextId, null)
            when (answer.state) {
                AgentState.COMPLETED -> return completed(answer, criteria, seen, ranks, reasons)
                AgentState.INPUT_REQUIRED -> {
                    val reply = siteAnswer(answer.data, filter, found, domain)
                    if (reply == null) {
                        remember(memberId, answer.contextId, answer.taskId)
                        return "SPiKE 추천 에이전트가 손님에게 묻고 싶어해요: 「${answer.text.trim()}」\n" +
                            "ask_user 로 이 질문을 손님 말투에 맞게 전하고 (선택지 2~4개), 손님이 답하면 그 답을 다시 ask_spike 의 customer_words 로 보내세요."
                    }
                    if (reply.stop != null) return reply.stop
                    message = AgentMessage(reply.text, reply.data, answer.contextId, answer.taskId)
                }
                else -> return UNAVAILABLE
            }
        }
        return "SPiKE 추천 에이전트와 주고받다가 끝내지 못했어요. search_products 로 대신 찾아 주세요. $TELL_FALLBACK"
    }

    /** 새 작업의 참고 데이터: 도메인, 개수, 기준 (그 도메인의 것만) */
    private fun basisData(domain: String?, n: Int, reviewer: ReviewerKey?, basket: List<Product>, about: Product?): Map<String, Any?> {
        val data = linkedMapOf<String, Any?>("n" to n)
        domain?.let { data["domain"] = it }
        val reviewerDomain = reviewer?.let { if (it.model == ReviewerModel.DINING) DINING else ROOM }
        if (reviewer != null && (domain == null || reviewerDomain == domain)) {
            data["user_id"] = reviewer.reviewerId
        } else {
            basket.filter { domain == null || domainOf(it) == domain }.map { it.id.value }.take(MAX_ITEMS)
                .takeIf { it.isNotEmpty() }?.let { data["user_items"] = it }
        }
        if (about != null && (domain == null || domainOf(about) == domain)) data["viewing_item"] = about.id.value
        return data
    }

    private class Filter(val categories: Set<Category>, val price: PriceRange, val tag: String?) {
        fun isEmpty() = categories.isEmpty() && price.min == null && price.max == null && tag == null

        fun describe() = listOfNotNull(
            categories.takeIf { it.isNotEmpty() }?.joinToString("·") { it.name },
            price.min?.let { "%,d원 이상".format(it) },
            price.max?.let { "%,d원 이하".format(it) },
            tag?.let { "태그 $it" },
        ).joinToString(", ")
    }

    /** 사이트가 에이전트에 보낼 답 (글 + 데이터). stop 이 있으면 에이전트에 보내지 않고 그 글을 도우미에게 돌려준다 */
    private class SiteReply(val text: String, val data: Map<String, Any?> = emptyMap(), val stop: String? = null)

    /** 에이전트의 되묻기에 사이트 데이터로 답한다. 손님에게 물어야 하면 null */
    private fun siteAnswer(asked: Map<String, Any?>, filter: Filter, found: List<String>, domain: String?): SiteReply? {
        val needs = (asked["needs"] as? List<*>).orEmpty().map { it.toString() }
        if ("candidates" in needs) {
            if (filter.isEmpty()) return SiteReply("사이트가 거를 조건(품목·가격·태그)을 받지 못했어요. 가진 것으로 골라 주세요.")
            // 사이트가 거를 수 있는 조건의 후보는 이미 보냈다: 같은 후보로 답한다 (그 밖의 조건은 사이트가 거르지 못한다)
            return SiteReply(
                "사이트가 거를 수 있는 조건(${filter.describe()})에 맞는 후보 ${found.size}개 (인기 순). 그 밖의 조건은 사이트가 거르지 못해요.",
                mapOf("candidates" to found),
            )
        }
        if ("user_items" in needs) {
            val mentions = (asked["mentions"] as? List<*>).orEmpty().mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
            if (mentions.isEmpty()) return null
            val found = mentions.mapNotNull { name ->
                catalog.search(SearchProductsQuery(keyword = name.take(100), limit = 1, sort = CatalogSort.POPULAR)).firstOrNull()
            }.filter { domain == null || domainOf(it) == domain }.distinctBy { it.id }
            if (found.isEmpty()) return SiteReply("사이트에서 그 상품(${mentions.joinToString(", ")})을 찾지 못했어요.")
            return SiteReply("사이트 검색 결과: ${found.joinToString(", ") { it.name.take(60) }}", mapOf("user_items" to found.map { it.id.value }))
        }
        if ("domain" in needs && domain != null) return SiteReply("사이트가 정한 도메인이에요", mapOf("domain" to domain))
        return null
    }

    private fun noneMatch(filter: Filter) =
        "사이트 카탈로그에 그 조건(${filter.describe()})에 맞는 상품이 없어요 (손님 상황 기준의 피할 것도 뺐어요). 손님에게 조건을 넓힐지 물어보세요."

    /** 조건으로 찾은 후보 (인기 순, 1,000개까지): 도메인이 같고 손님 상황 기준의 피할 것에 걸리지 않는 것 */
    private fun candidates(filter: Filter, domain: String?, criteria: ShoppingCriteria): List<String> {
        val out = mutableListOf<String>()
        var offset = 0
        while (out.size < MAX_CANDIDATES && offset < MAX_PAGES * PAGE) {
            val page = catalog.search(
                SearchProductsQuery(
                    categories = filter.categories,
                    limit = PAGE,
                    offset = offset,
                    price = filter.price,
                    sort = CatalogSort.POPULAR,
                    tag = filter.tag,
                ),
            )
            page.filter { (domain == null || domainOf(it) == domain) && criteria.allows(it) }.forEach { out += it.id.value }
            if (page.size < PAGE) break
            offset += PAGE
        }
        return out.distinct().take(MAX_CANDIDATES)
    }

    /** 완료: 에이전트가 고른 상품을 순위대로 [[ID]] 줄로 (피할 것에 걸린 상품은 뺀다), 상품마다 SPiKE 의 이유와 목록 요약 */
    private fun completed(
        answer: AgentAnswer,
        criteria: ShoppingCriteria,
        seen: MutableMap<String, Product>,
        ranks: MutableMap<String, Int>?,
        reasons: SpikeReasons?,
    ): String {
        val data = answer.data
        val rows = (data["rows"] as? List<*>).orEmpty().flatMap { ((it as? Map<*, *>)?.get("items") as? List<*>).orEmpty() }
        val entries = ((data["items"] as? List<*>).orEmpty() + rows).mapNotNull { it as? Map<*, *> }
        val ids = entries.mapNotNull { (it["item_id"] as? String)?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        val said = entries.mapNotNull { e ->
            val id = (e["item_id"] as? String)?.trim()
            val why = (e["reason"] as? String)?.trim()
            if (id.isNullOrEmpty() || why.isNullOrEmpty()) null else id to why
        }.toMap()
        val summary = (data["reason_summary"] as? String)?.trim()?.takeIf(String::isNotEmpty)
        if (ids.isEmpty()) {
            return "SPiKE 추천 에이전트의 답 (추천 상품 없음): ${answer.text.trim()}\n상품이 필요하면 search_products 로 찾으세요."
        }
        val products = ids.mapNotNull(::productOrNull)
        val allowed = products.filter(criteria::allows)
        if (allowed.isEmpty()) return "SPiKE 추천이 모두 손님 상황 기준의 피할 것에 걸렸어요. search_products 로 찾아 주세요."
        val dropped = products.size - allowed.size
        if (reasons != null && said.isNotEmpty()) reasons.summary = summary
        return listOfNotNull(
            "SPiKE 추천 (기준: ${BASIS[data["basis"]] ?: "손님의 기록"}). 이 순서가 추천 순위예요: show_products 의 picks 는 위에서부터 고르고, " +
                "손님 말과 분명히 어긋나는 상품만 건너뛰세요.",
            said.takeIf { it.isNotEmpty() }?.let {
                "상품마다의 이유와 목록 요약은 서버가 카드와 맨 위 요약에 그대로 붙여요 (picks 의 reason 은 짧게만, 보이지 않아요). " +
                    "답에서 이유를 말할 때는 아래 이유 안에서만 말하고, 이유에 없는 까닭을 지어내지 마세요."
            },
            summary?.takeIf { said.isNotEmpty() }?.let { "목록의 이유 요약: $it" },
            allowed.mapIndexed { i, p ->
                seen[p.id.value] = p
                ranks?.put(p.id.value, i + 1)
                val why = said[p.id.value]
                if (why != null) reasons?.byId?.put(p.id.value, why)
                "${i + 1}. ${toolbox.line(p)}" + (why?.let { "\n   이유: $it" } ?: "")
            }.joinToString("\n"),
            dropped.takeIf { it > 0 }?.let { "(손님 상황 기준의 피할 것에 걸린 상품 ${it}개는 뺐어요)" },
            answer.text.trim().takeIf { it.isNotEmpty() }?.let { "에이전트의 말 (참고만): $it" },
        ).joinToString("\n")
    }

    private fun remember(memberId: String?, contextId: String, taskId: String?) {
        if (memberId != null) talks[memberId] = Talk(contextId, taskId, now())
    }

    private fun basket(memberId: String): List<Product> =
        (bookmarks?.bookmarks(memberId).orEmpty() + carts?.cart(memberId)?.lines?.map { it.product }.orEmpty()).distinctBy { it.id }

    private fun productOrNull(id: String): Product? = runCatching { catalog.product(ProductId(id)) }.getOrNull()

    /** 보고 있는 화면이 상품 상세(/products/{id})면 그 상품 */
    private fun pageProduct(page: String?): Product? =
        page?.let { PRODUCT_PAGE.matchEntire(it)?.groupValues?.get(1) }?.let(::productOrNull)

    /** 품목의 도메인: 그 품목의 인기 상품들의 묶음(scope) 중 많은 쪽 */
    private fun domainOfCategory(category: Category): String? =
        catalog.search(SearchProductsQuery(categories = setOf(category), limit = 20, sort = CatalogSort.POPULAR))
            .groupingBy(::domainOf).eachCount().maxByOrNull { it.value }?.key

    companion object {
        const val NAME = "ask_spike"
        const val DINING = "interior_dining"
        const val ROOM = "interior_room"
        /** SPiKE 의 interior_dining 묶음에 든 품목 묶음 (나머지는 interior_room) */
        val DINING_SCOPES = setOf("dining_furniture", "tableware", "table_linens")
        const val DEFAULT_N = 10
        const val MAX_N = 20
        /** 한 번의 ask_spike 에서 사이트가 되묻기에 답하는 횟수 (에이전트는 한 작업에 2번까지 묻는다) */
        const val MAX_SITE_ANSWERS = 2
        const val MAX_CANDIDATES = 1_000
        const val MAX_ITEMS = 500
        private const val PAGE = 100
        /** 후보를 찾을 때 넘겨 볼 쪽 수 (도메인·피할 것으로 많이 빠져도 끝없이 찾지 않게) */
        private const val MAX_PAGES = 20
        /** 에이전트도 마지막 메시지에서 30분 뒤 대화를 잊는다 */
        private val MEMORY = Duration.ofMinutes(30)
        private val PRODUCT_PAGE = Regex("^/products/([^/?#]+)/?$")
        private val BASIS = mapOf(
            "user_id" to "회원의 구매·리뷰 기록",
            "user_items" to "북마크·장바구니에 담은 상품",
            "viewing_item" to "기준 상품",
            "similar" to "기준 상품과 비슷한 상품",
        )
        /** 대신 고를 때는 손님에게 한 줄로 알린다 (9-10-4: 평소의 맞춤 추천으로 오해하지 않게) */
        const val TELL_FALLBACK = "그때는 답의 첫 문장에서 \"지금은 맞춤 추천을 쓸 수 없어서, 담아 두신 상품과 인기 순으로 골랐어요\"처럼 " +
            "대신 골랐다는 것과 그 기준을 한 줄로 알려 주세요."
        const val UNAVAILABLE = "SPiKE 추천을 지금 받을 수 없어요. search_products(sort recommended)·my_taste 로 대신 찾아 보여 주세요. " + TELL_FALLBACK

        fun domainOf(product: Product): String = if (product.scope in DINING_SCOPES) DINING else ROOM

        val SPEC = ToolSpec(
            NAME,
            "SPiKE 추천 모델에게 손님 취향·기록에 맞는 상품을 묻는다 (로그인 회원의 구매·리뷰 기록, 북마크·장바구니, 기준 상품으로 학습된 모델이 순위를 매긴다). " +
                "'내 취향으로', '나한테 맞는', '내가 담은 것과 어울리는', '이 상품 좋아한 사람들이 산 것'처럼 취향·기록을 바탕으로 한 추천에 쓴다. " +
                "조건만 있는 찾기('8만원 이하 러그')에는 쓰지 않는다 (search_products). 결과는 추천 순위대로 온다",
            CatalogToolbox.obj(
                "customer_words" to CatalogToolbox.str("손님이 한 말 그대로 (앞 대화에서 이어지면 앞의 조건을 합쳐 한 문장으로, 한국어)"),
                "categories" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to "string"),
                    "description" to "손님 말에 품목이 있으면 꼭 넣는다: 시스템 안내의 품목 목록에서 영어 이름 그대로, 넓은 말이면 해당 품목 여러 개 " +
                        "(예: 침구 → Comforter Sets, Duvet Cover Sets, Quilt Sets / 조명 → String Lights / 소품 → Vases, Candleholders, Picture Frames, Wall Art … / 머그컵 → Cups, Mugs, & Saucers)",
                ),
                "min_price" to CatalogToolbox.num("최저 가격 (원). 말에 있을 때만"),
                "max_price" to CatalogToolbox.num("최고 가격 (원). 말에 있을 때만"),
                "tag" to CatalogToolbox.str("스타일·색·소재 태그 하나 (영어 표준 값, search_products 와 같은 값). 말에 있을 때만"),
                "item_id" to CatalogToolbox.str("기준이 되는 상품 ID (손님이 보고 있거나 방금 본 상품을 기준으로 할 때)"),
                "count" to CatalogToolbox.num("손님이 말한 개수 (말했을 때만)"),
                required = listOf("customer_words"),
            ),
        )

        private fun Map<String, Any?>.str(key: String): String? = (this[key] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        private fun Map<String, Any?>.long(key: String): Long? = when (val v = this[key]) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }
}
