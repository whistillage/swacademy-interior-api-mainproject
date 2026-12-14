package com.swacademy.interior.assistant

import com.swacademy.interior.assistant.application.port.`in`.AssistantCommand
import com.swacademy.interior.assistant.application.port.out.LanguageModelException
import com.swacademy.interior.assistant.application.port.out.LanguageModelPort
import com.swacademy.interior.assistant.application.port.out.LlmBlock
import com.swacademy.interior.assistant.application.port.out.LlmMessage
import com.swacademy.interior.assistant.application.port.out.LlmResponse
import com.swacademy.interior.assistant.application.port.out.ToolSpec
import com.swacademy.interior.assistant.application.service.ShoppingAssistantService
import com.swacademy.interior.assistant.domain.ChatMessage
import com.swacademy.interior.assistant.domain.ChatRole
import com.swacademy.interior.assistant.application.port.out.AgentAnswer
import com.swacademy.interior.assistant.application.port.out.AgentMessage
import com.swacademy.interior.assistant.application.port.out.AgentState
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentException
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentPort
import com.swacademy.interior.assistant.application.service.CatalogToolbox
import com.swacademy.interior.assistant.application.service.SpikeAskTool
import com.swacademy.interior.assistant.domain.ShoppingCriteria
import com.swacademy.interior.recommendation.application.fake.product
import com.swacademy.interior.recommendation.application.port.`in`.BrowseCatalogUseCase
import com.swacademy.interior.recommendation.application.port.`in`.RecommendCommand
import com.swacademy.interior.recommendation.application.port.`in`.RecommendCompatibleItemsUseCase
import com.swacademy.interior.recommendation.application.port.`in`.ReviewedProduct
import com.swacademy.interior.recommendation.application.port.`in`.ReviewerAccountUseCase
import com.swacademy.interior.recommendation.application.port.`in`.ReviewerExploration
import com.swacademy.interior.recommendation.application.port.`in`.SearchProductsQuery
import com.swacademy.interior.recommendation.domain.Category
import com.swacademy.interior.recommendation.domain.Product
import com.swacademy.interior.recommendation.domain.ProductId
import com.swacademy.interior.recommendation.domain.Recommendation
import com.swacademy.interior.recommendation.domain.ReviewerKey
import com.swacademy.interior.recommendation.domain.ReviewerModel
import com.swacademy.interior.shopping.application.port.`in`.BookmarkUseCase
import com.swacademy.interior.shopping.application.port.`in`.TrendingProductsUseCase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/** ask_spike: 에이전트는 정해 둔 답을 차례로 돌려주는 가짜, 카탈로그·북마크·리뷰어 연결도 가짜 */
class SpikeAskToolTest {

    private val dinnerware = Category("Dinnerware")
    private val rugs = Category("Area Rugs")
    private val plates = (1..5).map { product("P$it", dinnerware, scope = "tableware", priceKrw = it * 10_000, materials = setOf("Ceramic")) }
    private val glass = product("G1", dinnerware, scope = "tableware", priceKrw = 20_000, materials = setOf("Glass"), name = "Glass Plate")
    private val rug = product("R1", rugs, scope = "decor", priceKrw = 80_000, materials = setOf("Cotton"), name = "Cotton Rug")
    private val all = plates + glass + rug
    private val searches = mutableListOf<SearchProductsQuery>()

    private val catalog = object : BrowseCatalogUseCase {
        override fun search(query: SearchProductsQuery): List<Product> {
            searches += query
            return all.asSequence()
                .filter { query.categories.isEmpty() || it.category in query.categories }
                .filter { p -> query.price.max == null || (p.price?.krw ?: 0) <= query.price.max!! }
                .filter { query.keyword == null || it.name.contains(query.keyword!!, ignoreCase = true) }
                .drop(query.offset).take(query.limit).toList()
        }
        override fun product(id: ProductId): Product = all.first { it.id == id }
        override fun anchorCategories(): List<Category> = listOf(dinnerware, rugs)
    }
    private val toolbox = CatalogToolbox(
        catalog,
        object : RecommendCompatibleItemsUseCase {
            override fun recommend(command: RecommendCommand) = Recommendation(catalog.product(command.anchorId), emptyList())
        },
        TrendingProductsUseCase { emptyList() },
    )

    private class ScriptedAgent(vararg answers: Any, val enabled: Boolean = true) : RecommendationAgentPort {
        private val queue = ArrayDeque(answers.toList())
        val sent = mutableListOf<AgentMessage>()
        override fun isEnabled() = enabled
        override fun send(message: AgentMessage): AgentAnswer {
            sent += message
            return when (val next = queue.removeFirstOrNull() ?: error("답이 더 없음")) {
                is AgentAnswer -> next
                is RecommendationAgentException -> throw next
                else -> error("모르는 답")
            }
        }
    }

    private var liked: List<Product> = emptyList()
    private val bookmarks = object : BookmarkUseCase {
        override fun bookmarks(memberId: String) = liked
        override fun bookmark(memberId: String, itemId: String) = false
        override fun unbookmark(memberId: String, itemId: String) = false
        override fun bookmarkedAmong(memberId: String, itemIds: Collection<String>) = emptySet<String>()
        override fun bookmarkCount(itemId: String) = 0L
    }
    private var linked: ReviewerKey? = null
    private val reviewers = object : ReviewerAccountUseCase {
        override fun link(memberId: String, reviewer: ReviewerKey) = Unit
        override fun tasteOf(memberId: String, limit: Int): ReviewerExploration? = null
        override fun reviewsOf(memberId: String): List<ReviewedProduct> = emptyList()
        override fun reviewerOf(memberId: String) = linked
    }

    private fun tool(agent: RecommendationAgentPort) = SpikeAskTool(agent, catalog, toolbox, bookmarks, null, reviewers)

    private fun done(vararg ids: String, basis: String = "user_id", text: String = "추천이에요") = AgentAnswer(
        AgentState.COMPLETED, text,
        mapOf("kind" to "list", "basis" to basis, "items" to ids.mapIndexed { i, id -> mapOf("rank" to (i + 1).toDouble(), "item_id" to id, "name" to id) }),
        "ctx1", "task1",
    )

    private fun asks(needs: List<String>, text: String = "무엇을 원하세요?", task: String = "task1", extra: Map<String, Any?> = emptyMap()) =
        AgentAnswer(AgentState.INPUT_REQUIRED, text, mapOf("needs" to needs) + extra, "ctx1", task)

    private val seen = linkedMapOf<String, Product>()

    @Test
    fun `연결된 리뷰어는 user_id 로, 결과는 순위대로 ID 줄로 돌려주고 seen 에 넣는다`() {
        linked = ReviewerKey(ReviewerModel.DINING, "AREVIEWER")
        val agent = ScriptedAgent(done("P3", "P1", "NOPE"))

        val out = tool(agent).run(mapOf("customer_words" to "내 취향으로 그릇 추천해줘"), "m1", null, ShoppingCriteria.NONE, seen)

        val data = agent.sent.single().data
        assertThat(data["domain"]).isEqualTo("interior_dining")
        assertThat(data["user_id"]).isEqualTo("AREVIEWER")
        assertThat(data["n"]).isEqualTo(10)
        assertThat(data).doesNotContainKey("user_items")
        assertThat(out.indexOf("[[P3]]")).isLessThan(out.indexOf("[[P1]]"))
        assertThat(out).contains("1. [[P3]]").contains("회원의 구매·리뷰 기록").doesNotContain("NOPE")
        assertThat(seen.keys).containsExactly("P3", "P1")
    }

    @Test
    fun `연결된 리뷰어가 없으면 북마크 중 그 도메인 상품만 user_items 로, 손님이 말한 개수의 2배를 받는다`() {
        liked = listOf(plates[0], rug, plates[1])
        val agent = ScriptedAgent(done("P3", basis = "user_items"))

        tool(agent).run(mapOf("customer_words" to "내가 담은 거랑 어울리는 러그 5개", "categories" to listOf("Area Rugs"), "count" to 8), "m1", null, ShoppingCriteria.NONE, seen)

        val data = agent.sent.single().data
        assertThat(data["domain"]).isEqualTo("interior_room")
        assertThat(data["user_items"]).isEqualTo(listOf("R1"))
        assertThat(data["candidates"]).isEqualTo(listOf("R1"))
        assertThat(data["n"]).isEqualTo(16)
    }

    @Test
    fun `조건이 있으면 그 조건의 후보를 첫 메시지에 함께 보내고 (피할 것은 빼고), 되물어도 같은 후보로 답한다`() {
        val agent = ScriptedAgent(asks(listOf("candidates"), extra = mapOf("conditions" to "3만원 이하 접시, 수납")), done("P2", "P1"))
        val criteria = ShoppingCriteria.of("아이 있음", listOf("sturdy"), listOf("glass"))

        val out = tool(agent).run(
            mapOf("customer_words" to "내 취향으로 3만원 이하 접시", "categories" to listOf("Dinnerware", "Spaceships"), "max_price" to 30_000),
            null, null, criteria, seen,
        )

        assertThat(agent.sent[0].data["candidates"]).isEqualTo(listOf("P1", "P2", "P3"))
        assertThat(agent.sent[0].data["domain"]).isEqualTo("interior_dining")
        val reply = agent.sent[1]
        assertThat(reply.taskId).isEqualTo("task1")
        assertThat(reply.contextId).isEqualTo("ctx1")
        assertThat(reply.data["candidates"]).isEqualTo(listOf("P1", "P2", "P3"))
        assertThat(reply.text).contains("후보 3개").contains("거르지 못해요")
        assertThat(out).contains("1. [[P2]]")
    }

    @Test
    fun `조건 칸이 비었는데 후보를 되물으면 글로만 답하고, 맞는 상품이 없으면 에이전트에 보내지 않고 도우미에게 알린다`() {
        val agent = ScriptedAgent(asks(listOf("candidates")), done("P1"))
        tool(agent).run(mapOf("customer_words" to "수납 많은 걸로 내 취향"), null, null, ShoppingCriteria.NONE, seen)
        assertThat(agent.sent[0].data).doesNotContainKey("candidates")
        assertThat(agent.sent[1].data).isEmpty()
        assertThat(agent.sent[1].text).contains("받지 못했어요")

        val none = ScriptedAgent()
        val out = tool(none).run(mapOf("customer_words" to "1000원 이하 접시", "categories" to listOf("Dinnerware"), "max_price" to 1000), null, null, ShoppingCriteria.NONE, seen)
        assertThat(none.sent).isEmpty()
        assertThat(out).contains("맞는 상품이 없어요")
    }

    @Test
    fun `말한 상품을 되물으면 이름으로 찾아 보낸다`() {
        val agent = ScriptedAgent(asks(listOf("user_items"), extra = mapOf("mentions" to listOf("Glass Plate"))), done("P1"))

        tool(agent).run(mapOf("customer_words" to "Glass Plate 랑 비슷한 거"), null, null, ShoppingCriteria.NONE, seen)

        assertThat(agent.sent[1].data["user_items"]).isEqualTo(listOf("G1"))
    }

    @Test
    fun `사이트가 답할 수 없는 되묻기는 도우미가 손님에게 묻고, 손님의 답은 같은 작업으로 간다`() {
        val agent = ScriptedAgent(asks(listOf("clarify"), text = "어느 방을 꾸미세요?", task = "t9"), done("R1"))
        val ask = tool(agent)

        val first = ask.run(mapOf("customer_words" to "추천해줘"), "m1", null, ShoppingCriteria.NONE, seen)
        assertThat(first).contains("어느 방을 꾸미세요?").contains("ask_user")

        ask.run(mapOf("customer_words" to "거실이요"), "m1", null, ShoppingCriteria.NONE, seen)
        val answer = agent.sent[1]
        assertThat(answer.taskId).isEqualTo("t9")
        assertThat(answer.contextId).isEqualTo("ctx1")
        assertThat(answer.data).isEmpty()
    }

    @Test
    fun `이어지는 질문은 같은 대화로, 30분이 지나면 새 대화로 보낸다`() {
        val agent = ScriptedAgent(done("P1"), done("P2"), done("P3"))
        val ask = tool(agent)
        var t = Instant.parse("2026-12-13T00:00:00Z")
        ask.now = { t }

        ask.run(mapOf("customer_words" to "내 취향으로"), "m1", null, ShoppingCriteria.NONE, seen)
        ask.run(mapOf("customer_words" to "더 보여줘"), "m1", null, ShoppingCriteria.NONE, seen)
        t = t.plusSeconds(31 * 60)
        ask.run(mapOf("customer_words" to "또"), "m1", null, ShoppingCriteria.NONE, seen)

        assertThat(agent.sent.map { it.contextId }).containsExactly(null, "ctx1", null)

        // 도우미의 새 채팅이면 30분 안이어도 에이전트와 새 대화로, 손님에게 물어 둔 작업도 잊는다
        val again = ScriptedAgent(asks(listOf("clarify"), task = "t5"), done("P1"))
        val ask2 = tool(again)
        ask2.run(mapOf("customer_words" to "추천"), "m1", null, ShoppingCriteria.NONE, seen)
        ask2.run(mapOf("customer_words" to "그릇 추천해줘"), "m1", null, ShoppingCriteria.NONE, seen, newChat = true)
        assertThat(again.sent[1].contextId).isNull()
        assertThat(again.sent[1].taskId).isNull()
        assertThat(again.sent[1].data).containsKey("n")
    }

    @Test
    fun `상품 화면이면 그 상품의 도메인으로, 기준 상품은 viewing_item 으로 보낸다`() {
        val agent = ScriptedAgent(done("P2"), done("P2"))
        val ask = tool(agent)

        ask.run(mapOf("customer_words" to "이 상품 좋아한 사람들이 산 것"), null, "/products/P1", ShoppingCriteria.NONE, seen)
        ask.run(mapOf("customer_words" to "이거랑 비슷한", "item_id" to "R1"), null, null, ShoppingCriteria.NONE, seen)

        assertThat(agent.sent[0].data["domain"]).isEqualTo("interior_dining")
        assertThat(agent.sent[0].data).doesNotContainKey("viewing_item")
        assertThat(agent.sent[1].data["domain"]).isEqualTo("interior_room")
        assertThat(agent.sent[1].data["viewing_item"]).isEqualTo("R1")
    }

    @Test
    fun `결과 중 손님 상황의 피할 것에 걸린 상품은 빼고 알린다`() {
        val agent = ScriptedAgent(done("G1", "P1"))
        val criteria = ShoppingCriteria.of("아이 있음", emptyList(), listOf("glass"))

        val out = tool(agent).run(mapOf("customer_words" to "내 취향으로 그릇"), null, null, criteria, seen)

        assertThat(out).doesNotContain("[[G1]]").contains("1. [[P1]]").contains("1개는 뺐어요")
    }

    /** 도우미의 모델: 받은 도구 목록·안내문을 적어 두고 정해 둔 응답을 차례로 */
    private class ScriptedModel(vararg responses: LlmResponse) : LanguageModelPort {
        private val queue = ArrayDeque(responses.toList())
        val tools = mutableListOf<List<String>>()
        val systems = mutableListOf<String>()
        val results = mutableListOf<String>()
        override fun isEnabled() = true
        override fun respond(system: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
            this.tools += tools.map { it.name }
            systems += system
            messages.last().blocks.filterIsInstance<LlmBlock.ToolResult>().forEach { results += it.content }
            return queue.removeFirstOrNull() ?: throw LanguageModelException("응답이 더 없음")
        }
    }

    @Test
    fun `도우미는 에이전트가 켜져 있을 때만 ask_spike 를 받고, 부르면 결과의 상품을 카드로 보여 줄 수 있다`() {
        val model = ScriptedModel(
            LlmResponse(listOf(
                LlmBlock.ToolCall("t1", "ask_spike", mapOf("customer_words" to "내 취향으로 그릇")),
                LlmBlock.ToolCall("t1b", "product_detail", mapOf("item_id" to "G1")),
            )),
            LlmResponse(listOf(LlmBlock.ToolCall("t2", "show_products", mapOf(
                "summary" to "평소 담으신 상품을 바탕으로 골랐어요.",
                // Claude 가 SPiKE 순서를 바꿔 골라도 (2위, 다른 도구의 상품, 1위) 카드는 SPiKE 상품 자리끼리 순위대로 놓인다
                "picks" to listOf(
                    mapOf("product_id" to "P4", "reason" to "취향"),
                    mapOf("product_id" to "G1", "reason" to "상세"),
                    mapOf("product_id" to "P2", "reason" to "취향"),
                ),
                "next_options" to listOf("더 저렴한 것"),
            )))),
        )
        val agent = ScriptedAgent(done("P2", "P4"))
        val reply = ShoppingAssistantService(model, toolbox, null, tool(agent))
            .chat(AssistantCommand(listOf(ChatMessage(ChatRole.USER, "내 취향으로 그릇 추천해줘"))))

        assertThat(model.tools.first()).contains("ask_spike")
        assertThat(model.systems.first()).contains("ask_spike 로 받는다")
        assertThat(model.results.first()).contains("1. [[P2]]").contains("2. [[P4]]")
        assertThat(reply.products.map { it.id.value }).containsExactly("P2", "G1", "P4")
        assertThat(reply.notes.keys).containsExactlyInAnyOrder("P2", "G1", "P4")
        assertThat(reply.usedTools).contains("ask_spike")

        val off = ScriptedModel(LlmResponse(listOf(LlmBlock.Text("안녕하세요"))))
        ShoppingAssistantService(off, toolbox, null, tool(ScriptedAgent(enabled = false)))
            .chat(AssistantCommand(listOf(ChatMessage(ChatRole.USER, "안녕"))))
        assertThat(off.tools.first()).doesNotContain("ask_spike")
        assertThat(off.systems.first()).doesNotContain("ask_spike")
    }

    @Test
    fun `SPiKE 의 이유는 그 상품 카드의 한 줄 이유와 맨 위 요약이 되고, Claude 에게도 이유를 보여 준다`() {
        val answer = AgentAnswer(
            AgentState.COMPLETED, "추천이에요",
            mapOf(
                "kind" to "list", "basis" to "user_items", "reason_summary" to "담아 두신 「P1」 중심으로 골랐어요",
                "items" to listOf(
                    mapOf("rank" to 1.0, "item_id" to "P2", "reason" to "담아 두신 「P1」처럼 세라믹 소재의 상품이에요. 상품 정보에 따르면 흰색 세라믹 접시예요"),
                    mapOf("rank" to 2.0, "item_id" to "P4", "reason" to null),
                ),
            ),
            "ctx1", "task1",
        )
        val model = ScriptedModel(
            LlmResponse(listOf(LlmBlock.ToolCall("t1", "ask_spike", mapOf("customer_words" to "내가 담은 거랑 어울리는 그릇")))),
            LlmResponse(listOf(LlmBlock.ToolCall("t2", "show_products", mapOf(
                "summary" to "평소 기록을 바탕으로 골랐어요.",
                "picks" to listOf(
                    mapOf("product_id" to "P2", "reason" to "취향"),
                    mapOf("product_id" to "P4", "reason" to "깔끔한 접시"),
                ),
                "next_options" to listOf("더 저렴한 것"),
            )))),
        )
        liked = listOf(plates[0])
        val reply = ShoppingAssistantService(model, toolbox, null, tool(ScriptedAgent(answer)))
            .chat(AssistantCommand(listOf(ChatMessage(ChatRole.USER, "내가 담은 거랑 어울리는 그릇")), memberId = "m1"))

        assertThat(model.results.first()).contains("이유: 담아 두신 「P1」처럼 세라믹 소재의 상품이에요").contains("목록의 이유 요약: 담아 두신 「P1」 중심으로")
        assertThat(model.systems.first()).contains("결과의 이유 안에서만 말하고")
        assertThat(reply.text).isEqualTo("담아 두신 「P1」 중심으로 골랐어요")                  // Claude 의 요약 대신
        assertThat(reply.notes["P2"]).startsWith("담아 두신 「P1」처럼 세라믹 소재의 상품이에요. 상품 정보에 따르면 흰색 세라믹 접시예요")
        assertThat(reply.notes["P4"]).startsWith("깔끔한 접시")                              // SPiKE 이유가 없는 상품은 Claude 의 것
    }

    @Test
    fun `에이전트가 꺼졌거나 닿지 않거나 실패하면 쓸 수 없다고 하고, 추천 없는 답은 글만 전한다`() {
        val off = ScriptedAgent(enabled = false)
        assertThat(tool(off).isEnabled()).isFalse()
        assertThat(tool(off).run(mapOf("customer_words" to "추천"), null, null, ShoppingCriteria.NONE, seen)).isEqualTo(SpikeAskTool.UNAVAILABLE)

        val down = ScriptedAgent(RecommendationAgentException("닿지 않음"))
        assertThat(tool(down).run(mapOf("customer_words" to "추천"), "m1", null, ShoppingCriteria.NONE, seen)).isEqualTo(SpikeAskTool.UNAVAILABLE)

        val failed = ScriptedAgent(AgentAnswer(AgentState.FAILED, "지금은 추천할 수 없어요.", mapOf("error" to "llm_unavailable"), "c", "t"))
        assertThat(tool(failed).run(mapOf("customer_words" to "추천"), null, null, ShoppingCriteria.NONE, seen)).isEqualTo(SpikeAskTool.UNAVAILABLE)

        val talk = ScriptedAgent(AgentAnswer(AgentState.COMPLETED, "안녕하세요!", mapOf("kind" to "none"), "c", "t"))
        assertThat(tool(talk).run(mapOf("customer_words" to "안녕"), null, null, ShoppingCriteria.NONE, seen)).contains("추천 상품 없음").contains("안녕하세요!")
        assertThat(seen).isEmpty()
    }
}
