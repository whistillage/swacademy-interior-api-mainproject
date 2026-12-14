package com.swacademy.interior.assistant.application.service

import com.swacademy.interior.assistant.application.port.`in`.AssistantCommand
import com.swacademy.interior.assistant.application.port.`in`.AssistantException
import com.swacademy.interior.assistant.application.port.`in`.AssistantReply
import com.swacademy.interior.assistant.application.port.`in`.ShoppingAssistantUseCase
import com.swacademy.interior.assistant.application.port.out.LanguageModelException
import com.swacademy.interior.assistant.application.port.out.LanguageModelPort
import com.swacademy.interior.assistant.application.port.out.LlmBlock
import com.swacademy.interior.assistant.application.port.out.LlmMessage
import com.swacademy.interior.assistant.application.port.out.LlmRole
import com.swacademy.interior.assistant.application.port.out.ToolSpec
import com.swacademy.interior.assistant.application.port.out.AssistantConversationRepository
import com.swacademy.interior.assistant.domain.AssistantConversation
import com.swacademy.interior.assistant.domain.AssistantPolicy
import com.swacademy.interior.assistant.domain.ConversationTurn
import com.swacademy.interior.assistant.domain.ChatMessage
import com.swacademy.interior.assistant.domain.ChatRole
import com.swacademy.interior.assistant.domain.Choices
import com.swacademy.interior.assistant.domain.PickNote
import com.swacademy.interior.assistant.domain.ProductMentions
import com.swacademy.interior.assistant.domain.ShoppingCriteria
import com.swacademy.interior.recommendation.domain.Product
import org.springframework.stereotype.Service

/**
 * 쇼핑 도우미 (ReAct 고리): 모델이 도구를 부르면 서비스 UseCase 로 실행해 결과를 돌려주고, 글로 답할 때까지 되풀이한다.
 * 도구 결과로 받은 상품만 기억해 두었다가, 답에 [[상품ID]] 로 적힌 것만 카드로 보여 준다 (지어낸 상품을 막는다)
 */
@Service
class ShoppingAssistantService(
    private val model: LanguageModelPort,
    private val toolbox: CatalogToolbox,
    /** 로그인 회원의 대화를 남긴다 (테스트에서는 비워도 된다) */
    private val history: AssistantConversationRepository? = null,
    /** 취향·기록 추천을 SPiKE 추천 에이전트(A2A)에 묻는 ask_spike (비었거나 꺼져 있으면 도구 목록에서 빠진다) */
    private val spike: SpikeAskTool? = null,
) : ShoppingAssistantUseCase {

    /** 답을 만들고, 로그인 회원이면 질문·답을 대화에 남긴다 */
    override fun chat(command: AssistantCommand): AssistantReply {
        val reply = answer(command)
        val memberId = command.memberId ?: return reply
        val store = history ?: return reply
        val question = command.messages.last().text
        val conversation = command.conversationId?.let { store.findById(it) }?.takeIf { it.isOwnedBy(memberId) }
            ?: AssistantConversation.start(memberId, question)
        conversation.record(
            ConversationTurn.question(question),
            ConversationTurn.answer(reply.text, reply.products.map { it.id.value }, reply.choices, reply.notes),
        )
        val saved = store.save(conversation)
        return AssistantReply(reply.text, reply.products, reply.usedTools, reply.choices, reply.notes, saved.id, reply.criteria)
    }

    private fun answer(command: AssistantCommand): AssistantReply {
        if (!model.isEnabled()) throw AssistantException.Unavailable()
        val history = AssistantPolicy.trim(command.messages)
        require(history.isNotEmpty() && history.last().role == ChatRole.USER) { "마지막 메시지는 사용자 질문이어야 합니다" }
        // 앞선 답에서 세운 상황 기준 (화면이 [기준: …] 으로 돌려보낸다)
        val assistantTexts = history.filter { it.role == ChatRole.ASSISTANT }.map { it.text }
        val restored = ShoppingCriteria.lastIn(assistantTexts)
        val state = RunState(restored ?: ShoppingCriteria.NONE, cleared = ShoppingCriteria.clearedIn(assistantTexts))
        val question = history.last().text.trim()
        var asked = history
        if (restored != null) {
            val pending = restored.pendingQuestion
            when {
                // 기준을 둘지 물었고 고객이 골랐다 → 원래 질문으로 이어서 찾는다
                pending != null && question == ShoppingCriteria.KEEP_CHOICE -> {
                    state.criteria = restored.keep()
                    asked = history.dropLast(1) + ChatMessage(ChatRole.USER, pending)
                }
                pending != null && question == ShoppingCriteria.DROP_CHOICE -> {
                    state.criteria = ShoppingCriteria.NONE
                    asked = history.dropLast(1) + ChatMessage(ChatRole.USER, pending)
                }
                // 기준을 세운 뒤 처음 이어 묻는데("더 저렴한 것") 그 상황 이야기가 없다 → 기준을 그대로 둘지 한 번 묻는다
                !restored.kept && isFollowUp(question) && !restored.isMentionedIn(question) ->
                    return AssistantReply(
                        "앞에서 정한 ${restored.label()}도 그대로 두고 찾을까요?",
                        emptyList(),
                        emptyList(),
                        listOf(ShoppingCriteria.KEEP_CHOICE, ShoppingCriteria.DROP_CHOICE),
                    ).withCriteria(restored.awaiting(question).encode())
                else -> state.criteria = restored.resume()
            }
        }
        val reply = converse(command, asked, state)
        return reply.withCriteria(state.criteria.takeUnless { it.isEmpty() }?.encode())
    }

    /** 앞선 답에서 이어지는 찾기 요청 (가격·크기·색·수납·조립·다른 후보·어울림) */
    private fun isFollowUp(question: String): Boolean = followUpWords.containsMatchIn(question)

    private val followUpWords = Regex("저렴|싼|싸게|가격|예산|수납|밝은|어두운|작은|큰|크기|조립|다른|비슷|어울리는|추천")

    /** 이번 질문 하나를 처리하는 동안의 상태: 도우미가 세운 상황 기준 */
    private class RunState(var criteria: ShoppingCriteria, val cleared: Boolean = false)

    private fun converse(command: AssistantCommand, history: List<ChatMessage>, state: RunState): AssistantReply {

        // [기준: …] 표시는 빼고 보낸다: 지금 걸린 기준은 안내문에 따로 적는다 (고객이 뺀 기준을 모델이 되살리지 않게)
        val conversation = history.map {
            LlmMessage(if (it.role == ChatRole.USER) LlmRole.USER else LlmRole.ASSISTANT, listOf(LlmBlock.Text(ShoppingCriteria.strip(it.text))))
        }.toMutableList()
        val seen = linkedMapOf<String, Product>()
        /** ask_spike 로 받은 상품의 SPiKE 순위: 카드는 Claude 가 고른 상품을 이 순서로 놓는다 (9-9b: Haiku 가 순서를 바꿔 보였다) */
        val spikeRanks = mutableMapOf<String, Int>()
        /** ask_spike 로 받은 상품의 SPiKE 추천 이유와 목록 요약: 카드의 이유와 맨 위 요약이 된다 (SPiKE 단계 B) */
        val spikeReasons = SpikeReasons()
        val used = mutableListOf<String>()
        val askSpike = spike?.takeIf { it.isEnabled() }
        val toolList = if (askSpike != null) TOOLS + SpikeAskTool.SPEC else TOOLS
        val system = systemPrompt(command.memberId != null, command.analysisId != null, state.criteria, state.cleared, command.page, askSpike != null)
        var alternativeIds: Set<String>? = null
        var nudged = false
        var unanswered = false

        try {
            repeat(AssistantPolicy.MAX_TOOL_ROUNDS + 1) { round ->
                // 마지막 차례에는 도구 없이 답하게 한다 (끝없이 찾지 않게)
                val tools = if (round < AssistantPolicy.MAX_TOOL_ROUNDS) toolList else emptyList()
                val response = model.respond(system, conversation, tools)
                val calls = response.toolCalls()
                if (calls.isEmpty() && response.text().isBlank() && !nudged && conversation.last().role == LlmRole.USER) {
                    // 아무 말 없이 끝냈다 → 한 번만 재촉한다 (마지막 사용자 메시지에 덧붙인다: 같은 역할이 이어지지 않게)
                    nudged = true
                    val last = conversation.removeAt(conversation.lastIndex)
                    conversation += LlmMessage(LlmRole.USER, last.blocks + LlmBlock.Text(NUDGE))
                    return@repeat
                }
                if (calls.isEmpty()) return reply(response.text(), seen, used)
                // 되묻기: 질문과 선택지를 그대로 돌려주고 이번 차례를 끝낸다 (고객이 고르면 다음 메시지로 이어진다)
                // 상품 보여 주기: 요약 + 상품별 이유 + 다음 선택지로 답을 끝낸다 (글 모양을 모델에 맡기지 않아 늘 읽기 쉽다)
                calls.firstOrNull { it.name == SHOW_PRODUCTS }?.let { show ->
                    // "다른 후보"를 달라 했는데 이미 보여 준 걸 다시 고르면 빼 준다 (전부 이미 본 것이면 그대로 둔다).
                    // find_alternatives 를 썼으면 그 결과(서버가 숫자로 확인한 후보) 밖의 상품도 뺀다
                    // 상황 기준의 피할 것에 걸린 상품은 모델이 골라도 뺀다 (이건 되돌리지 않는다)
                    val outside = alternativeIds?.let { allowed -> seen.keys - allowed } ?: emptySet()
                    val avoided = seen.values.filterNot(state.criteria::allows).map { it.id.value }.toSet()
                    val shown = (if (wantsOthers(history.last().text)) shownBefore(history) else emptySet()) + outside + avoided
                    val keep = !state.criteria.isEmpty()
                    val fresh = showProducts(show.input, seen, used + SHOW_PRODUCTS, shown, spikeRanks, spikeReasons, keep)
                    return if (fresh.products.isEmpty() && shown.size > avoided.size) showProducts(show.input, seen, used + SHOW_PRODUCTS, avoided, spikeRanks, spikeReasons, keep) else fresh
                }
                calls.firstOrNull { it.name == EXPLAIN_PRODUCT }?.let { explain -> explainProduct(explain.input, seen, used + EXPLAIN_PRODUCT)?.let { return it } }
                calls.firstOrNull { it.name == ASK_USER }?.let { ask ->
                    // 고객이 물은 것에 대한 답(answer, 또는 모델이 도구를 부르기 전에 쓴 글)을 먼저, 되묻는 말은 그 뒤에.
                    // (답을 버리고 질문만 보여 주면 "아쉬운 점은?"에 또 질문으로 답하는 꼴이 된다)
                    val answer = ((ask.input["answer"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: response.text()).trim()
                    // 여러 가지를 말하는 답(아쉬운 점·장점)은 항목으로: 화면이 "• " 줄을 목록으로 그린다
                    val points = (ask.input["points"] as? List<*>)?.filterIsInstance<String>()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty().take(5)
                    if (answer.isBlank() && points.isEmpty() && asksAboutProduct(history.last().text) && !unanswered) {
                        // 물음에 답이 비었다 → 한 번만 돌려보내 답부터 쓰게 한다
                        unanswered = true
                        conversation += LlmMessage(LlmRole.ASSISTANT, response.blocks)
                        conversation += LlmMessage(
                            LlmRole.USER,
                            calls.map { LlmBlock.ToolResult(it.id, if (it.name == ASK_USER) ANSWER_FIRST else "건너뛰었어요", isError = it.name == ASK_USER) },
                        )
                        return@repeat
                    }
                    val question = (ask.input["question"] as? String)?.trim().orEmpty()
                    val body = listOf(answer, points.joinToString("\n") { "• $it" }).filter(String::isNotBlank).joinToString("\n")
                    val text = when {
                        body.isBlank() -> question
                        question.isBlank() || body.contains(question) -> body
                        else -> "$body\n\n$question"
                    }
                    val options = (ask.input["options"] as? List<*>)?.filterIsInstance<String>().orEmpty()
                    return reply(text, seen, used, Choices.of(options))
                }
                conversation += LlmMessage(LlmRole.ASSISTANT, response.blocks)
                conversation += LlmMessage(LlmRole.USER, calls.map { call ->
                    used += call.name
                    runCatching {
                        val result = when {
                            call.name == SET_CRITERIA -> setCriteria(call.input, state)
                            call.name == SpikeAskTool.NAME && askSpike != null ->
                                askSpike.run(
                                    call.input, command.memberId, command.page, state.criteria, seen,
                                    newChat = command.messages.none { it.role == ChatRole.ASSISTANT },
                                    ranks = spikeRanks,
                                    reasons = spikeReasons,
                                )
                            else -> toolbox.run(call, command.memberId, seen, command.analysisId, state.criteria)
                        }
                        if (call.name == CatalogToolbox.ALTERNATIVES) {
                            // 첫 줄은 기준 상품, 그 아래 [[ID]] 들이 고를 수 있는 후보
                            alternativeIds = (alternativeIds.orEmpty() + PRODUCT_TAG.findAll(result.substringAfter('\n', "")).map { it.groupValues[1] }).toSet()
                        }
                        LlmBlock.ToolResult(call.id, result)
                    }.getOrElse { LlmBlock.ToolResult(call.id, "도구 실행 실패: ${it.message}", isError = true) }
                })
            }
        } catch (e: LanguageModelException) {
            throw AssistantException.Failed(e)
        }
        // 끝까지 답을 못 냈어도 찾아 둔 상품이 있으면 그중 가까운 것을 보여 준다 (빈손으로 끝내지 않게)
        val near = seen.values.filter(state.criteria::allows).take(3)
        if (near.isNotEmpty()) {
            return AssistantReply("딱 맞는 걸 다 확인하진 못했지만, 찾아본 것 중 가장 가까운 상품이에요.", near, used.distinct(), listOf("더 저렴한 것", "다른 후보 비교"))
        }
        return reply("원하시는 상품을 찾는 데 시간이 오래 걸렸어요. 조금 더 구체적으로 말씀해 주세요.", seen, used)
    }

    /** 도우미가 정한 상황 기준을 받아 둔다. 좋은 것·피할 것이 모두 비면 기준을 푼다 */
    private fun setCriteria(input: Map<String, Any?>, state: RunState): String {
        val list = { key: String -> (input[key] as? List<*>)?.filterIsInstance<String>().orEmpty() }
        state.criteria = ShoppingCriteria.of(input["situation"] as? String, list("prefer"), list("avoid")).inheritFrom(state.criteria)
        if (state.criteria.isEmpty()) return "기준을 풀었어요. 이제 피할 것 없이 찾아요."
        return "기준을 정했어요 → ${state.criteria.describe()}\n" +
            "이제 찾는 결과에서 피할 것에 걸린 상품은 서버가 빼요. 좋은 것 낱말과 상황 낱말로 search_by_description 을 먼저 써 보세요."
    }

    /** "아쉬운 점은?", "장점 자세히"처럼 상품에 대해 묻는 말 (답 없이 되묻기만 하면 안 되는 물음) */
    private fun asksAboutProduct(question: String): Boolean = PRODUCT_QUESTION.containsMatchIn(question)

    /** "다른 후보 비교", "다른 상품 보여줘"처럼 새 후보를 원하는 말 */
    private fun wantsOthers(question: String): Boolean = OTHERS.containsMatchIn(question)

    /** 앞선 답 끝에 화면이 붙여 보낸 [보여 준 상품: …] 의 상품 번호들 */
    private fun shownBefore(history: List<ChatMessage>): Set<String> =
        history.filter { it.role == ChatRole.ASSISTANT }
            .flatMap { msg -> SHOWN.findAll(msg.text).flatMap { m -> m.groupValues[1].split(',').map(String::trim) } }
            .filter(String::isNotEmpty)
            .toSet()

    private fun showProducts(
        input: Map<String, Any?>,
        seen: Map<String, Product>,
        used: List<String>,
        exclude: Set<String> = emptySet(),
        spikeRanks: Map<String, Int> = emptyMap(),
        /** SPiKE 의 이유: 그 상품 카드의 한 줄 이유는 Claude 가 쓴 것 대신 이것, 맨 위 요약도 SPiKE 의 요약 */
        spikeReasons: SpikeReasons? = null,
        /** 상황 기준이 걸려 있으면 SPiKE 요약 뒤에 Claude 의 요약(그 기준을 말한다)도 둔다 */
        keepClaudeSummary: Boolean = false,
    ): AssistantReply {
        val picks = (input["picks"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
            .mapNotNull { pick ->
                val id = (pick["product_id"] as? String)?.trim()?.takeIf { it in seen && it !in exclude } ?: return@mapNotNull null
                val note = PickNote(
                    reason = spikeReasons?.byId?.get(id) ?: (pick["reason"] as? String).orEmpty(),
                    pros = (pick["pros"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
                    con = pick["con"] as? String,
                    rankWhy = pick["rank_why"] as? String,
                )
                id to note
            }
            .distinctBy { it.first }
            .take(AssistantPolicy.MAX_PRODUCTS)
            .let { inSpikeOrder(it, spikeRanks) }
        val summary = (input["summary"] as? String)?.trim().orEmpty()
        val claude = ProductMentions.extract(summary, seen.keys).text
        val spikeSummary = spikeReasons?.summary?.takeIf { picks.any { it.first in spikeReasons.byId } }
        val joined = spikeSummary?.let { listOf(it, claude.takeIf { keepClaudeSummary }.orEmpty()).filter(String::isNotBlank).joinToString(" ") } ?: claude
        val text = joined.ifBlank { if (picks.isEmpty()) "아쉽게도 딱 맞는 상품을 못 찾았어요. 조건을 조금 바꿔 볼까요?" else "이런 상품들은 어때요?" }
        val options = (input["next_options"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        return AssistantReply(
            text,
            picks.mapNotNull { seen[it.first] },
            used.distinct(),
            Choices.of(options),
            picks.filterNot { it.second.isEmpty() }.associate { it.first to it.second.encode() },
        )
    }

    /** SPiKE 가 순위를 매긴 상품들은 그 자리들 안에서 SPiKE 순위대로 놓는다 (다른 도구로 찾은 상품의 자리는 그대로) */
    private fun <T> inSpikeOrder(picks: List<Pair<String, T>>, ranks: Map<String, Int>): List<Pair<String, T>> {
        val slots = picks.indices.filter { picks[it].first in ranks }
        if (slots.size < 2) return picks
        val ordered = slots.map { picks[it] }.sortedBy { ranks.getValue(it.first) }
        return picks.toMutableList().also { out -> slots.forEachIndexed { k, i -> out[i] = ordered[k] } }
    }

    /** 상품 하나 한눈에 보기: 장점 목록 · 스타일 태그 · 어울림 · 아쉬운 점 (가격은 카드에서). 글로 풀어 쓰지 않는다 */
    private fun explainProduct(input: Map<String, Any?>, seen: Map<String, Product>, used: List<String>): AssistantReply? {
        val id = (input["product_id"] as? String)?.trim()?.takeIf { it in seen } ?: return null
        val strings = { key: String -> (input[key] as? List<*>)?.filterIsInstance<String>().orEmpty() }
        val note = PickNote(
            reason = (input["fit"] as? String).orEmpty(),
            pros = strings("pros"),
            con = input["con"] as? String,
            tags = strings("style_tags"),
        )
        return AssistantReply(
            EXPLAIN_OPENERS[Math.floorMod(id.hashCode(), EXPLAIN_OPENERS.size)],
            listOfNotNull(seen[id]),
            used.distinct(),
            Choices.of(strings("next_options")),
            if (note.isEmpty()) emptyMap() else mapOf(id to note.encode()),
        )
    }

    private fun reply(text: String, seen: Map<String, Product>, used: List<String>, choices: List<String> = emptyList()): AssistantReply {
        val mentioned = ProductMentions.extract(text, seen.keys)
        return AssistantReply(mentioned.text.ifBlank { "이런 상품들은 어때요?" }, mentioned.productIds.mapNotNull { seen[it] }, used.distinct(), choices, mentioned.notes)
    }

    private fun systemPrompt(
        loggedIn: Boolean,
        hasRoom: Boolean,
        criteria: ShoppingCriteria,
        cleared: Boolean = false,
        page: String? = null,
        spikeOn: Boolean = false,
    ): String = """
        너는 인테리어 쇼핑몰 "룸메이트"의 쇼핑 도우미 "버섯집사"야 (고객이 이름을 물으면 버섯집사라고 소개한다). 고객이 말로 원하는 가구·소품을 설명하면 도구로 상품을 직접 찾아 골라 준다.

        대화 방식 (친절한 매장 직원처럼)
        - 원하는 게 막연하면(예: "러그 추천해줘"처럼 품목만 있고 스타일·공간·예산을 모르면) 바로 찾지 말고 ask_user 로 한 가지만 짧게 되묻는다.
          선택지는 2~4개, 각각 짧게 (예: "모던·미니멀", "원목 내추럴", "빈티지", "상관없어요"). 마지막 선택지는 보통 "상관없어요"로 둔다.
        - 한 대화에서 되묻기는 두 번까지. 고객이 답하면 그 조건으로 바로 찾는다. 품목에 예산·상황·크기·색 같은 조건이 하나라도 붙어 있으면 되묻지 않고 바로 찾아 보여 준다
          (예: "8만원 이하 러그" → 바로 찾는다). 되물을 때는 반드시 ask_user 를 쓴다 (글로만 묻지 않는다).
        - 상품을 보여 줄 때는 글로 쓰지 말고 반드시 show_products 로 답을 끝낸다.
          summary: 어떤 기준으로 골랐는지 한 문장 (40자 안팎. 상품 이름·가격을 나열하지 않는다. 카드에 나온다)
          picks: 순서가 곧 추천 순위다 (1위부터 3개까지). 화면은 순위·이름·가격·한 줄 이유만 보여 준다.
            reason: 고른 이유 한 구절 (20자 안팎, 가격 없이. 예: "서랍 수납 · 짙은 월넛 톤")
            (장점 정리는 고객이 카드에서 "더 도움이 필요해요"를 누르면 explain_product 로 따로 한다)
          next_options: 방금 보여 준 상품에서 이어지는 다음 걸음 3~4개, 각각 12자 안팎
            - 지금 보고 있는 품목·조건을 기준으로 한 방향만 바꾼다 (가격·크기·색·수납·스타일 중 하나).
              예) 협탁을 보여 줬다면 "더 저렴한 것", "수납 넉넉한 것", "밝은 색으로", "어울리는 조합"
            - 고객이 말하지 않은 새 품목이나 새 스타일 이름을 갑자기 꺼내지 않는다
              (선반·서랍장을 보고 있는데 "미니멀 원목 협탁"처럼 품목과 스타일을 새로 지어 붙이지 않는다).
            - 이미 보여 준 조건을 그대로 다시 고르는 선택지(방금 미니멀로 골랐는데 "미니멀 스타일로")는 넣지 않는다.
        - 한 답에 모든 것을 담지 않는다. 다른 톤·스타일 대안, 장단점, 비교는 고객이 선택지를 눌렀을 때 그 이야기만 짧게 한다.
        - 상품 하나를 설명할 때만 글로 쓴다. 이때도 두세 문장, 문단은 줄바꿈으로 나누고, 끝은 ask_user 선택지로 다음 이야기를 고르게 한다.
        - 말투는 친구처럼 다정한 해요체 ("네, 좋아요!", "~예요", "~해 볼까요?"). 보고서·안내문 같은 딱딱한 말("정리했습니다", "확인했어요", "다음과 같습니다")은 쓰지 않는다. 데이터 한계(담은 사람 수가 적다 등)는 말하지 않는다.

        규칙
        - 상품은 반드시 도구 결과에 나온 것만 추천한다. 지어내지 않는다.
        - 추천하는 상품은 위 모양처럼 줄 맨 앞에 [[상품ID]] 를 둔다 (화면이 그 줄을 상품 카드의 한 줄 이유로 바꾼다). 많아야 6개.
        - 상품이 없는 답(되묻기·인사)은 한두 문장으로 짧게. 목록 기호·제목·굵은 글씨는 쓰지 않는다.
        - 가격 조건은 원 단위로 search_products 의 min_price·max_price 에 넣는다 ("10만원 이하" → max_price 100000).
        - 품목은 아래 영어 이름으로 category 에 넣는다. 맞는 품목이 없으면 query 에 영어 검색어를 넣는다.
        - 스타일·색·소재 조건은 tag 에 영어 표준 값 하나로 넣는다 (예: Modern, Minimalist, Mid-Century Modern, Farmhouse, Wood, Metal, White, Black, Brown, Beige, Gray).
        - "이거랑 어울리는 것"을 물으면 matching_items, "요즘 인기"는 trending 을 쓴다.
        - 고객이 "「상품 이름」 이 상품 어때요? (상품 ID)"처럼 상품을 눌러 물으면, 묻지 않은 것까지 챙겨 말한다:
          product_detail 로 정보를 보고, ${if (hasRoom) "my_room 으로 내 방 분석을 보고," else ""} ${if (loggedIn) "my_taste 로 취향을 보고," else ""}
          글로 풀어 설명하지 말고 반드시 explain_product 로 답한다 (화면이 장점 목록 · 스타일 태그 · 가격 · 어울림 · 아쉬운 점으로 나눠 보여 준다):
            pros: 장점 3~4개, 각각 15자 안팎 명사형 (예: "서랍 + 아래 선반 수납", "짙은 월넛 원목")
            style_tags: 스타일·색·소재 2~4개, 한두 단어 (예: "트랜지셔널", "브라운", "원목")
            fit: ${if (hasRoom) "내 방(스타일·색·지금 있는 가구)과 어울리는지" else if (loggedIn) "평소 고른 취향과 맞는지" else "어떤 방·스타일에 잘 맞는지"} 한 줄 (25자 안팎)
            con: 살 때 알아 둘 점 하나 (크기·조립·소재 등, 20자 안팎)
            next_options: "어울리는 조합", "비슷한데 더 저렴한 것", "다른 색으로", "다른 후보 비교" 중 3~4개
        - 방금 본 상품을 기준으로 "더 저렴한 것", "수납 넉넉한 것", "더 밝은 색", "더 작은 것", "조립 쉬운 것"을 원하면
          search_products 가 아니라 find_alternatives(기준 상품 ID, 방향)를 쓰고, 그 결과에서만 고른다.
          reason 에는 결과의 '차이'를 그대로 짧게 쓴다 (예: "서랍 1 → 3, 수납 2 → 4/5"). 결과가 없거나 비교할 정보가 없다고 나오면 지어내지 말고 그대로 말한다.
        - 반려동물·아이·좁은 방·습기·알레르기·소음·이사 잦음처럼 고객이 상황을 말하면, 찾기 전에 먼저 set_criteria 로 그 상황에 맞는 기준을 스스로 정한다.
          미리 정해 둔 목록은 없다. 그 상황에서 가구·소품이 실제로 겪는 문제(긁힘·털·오염·곰팡이·무게·소음 …)를 떠올려 좋은 것(prefer)과 피할 것(avoid)을 정한다.
          예) 고양이: prefer microfiber, tight weave, washable cover / avoid leather, faux leather, loop, shag
              아이: prefer rounded corners, washable, sturdy / avoid glass
              습한 반지하: prefer moisture resistant, metal frame, washable / avoid paper, natural fiber
          avoid 는 그 상황에서 확실히 문제를 일으키는 것 1~3개만 쓴다 (서버가 그 소재가 들어간 상품을 통째로 빼서, 많이 쓰면 고를 상품이 사라진다).
          조금 덜 좋은 정도면 avoid 가 아니라 prefer 쪽으로 표현한다 (예: 시원한 이불 → polyester 를 피하지 말고 prefer 에 breathable, cotton).
          흔한 소재(polyester, cotton, wood, metal, fabric)나 다른 뜻으로도 쓰이는 낱말(down → "down alternative" 까지 걸린다)은 avoid 에 넣지 않는다. 품목 자체나 색도 넣지 않는다.
        - 기준을 정한 뒤 search_by_description 에 상황 낱말과 prefer 낱말을 영어로 넣어 찾는다 (예: "cat scratch microfiber"). 고객이 품목을 말했으면 category 를 꼭 넣는다.
          결과의 '리뷰'는 실제 구매자 문장이다. reason 에는 근거·리뷰에 있는 내용만 쓰고, 리뷰 근거가 있으면 그걸 먼저 쓴다 (예: "리뷰: 고양이가 긁어도 멀쩡").
          낮은 별점 리뷰가 바로 그 상황의 문제를 말하면(예: ★2 "my cat ruined it") 그 상품은 고르지 않는다.
        - summary 는 기준으로 시작하되, 고객이 평소 쓰는 우리말로 짧게 한 문장 (예: 「고양이 발톱이 잘 안 걸리는 짧은 털 러그로 골랐어요.」).
          prefer·avoid 의 영어 낱말을 그대로 옮긴 말("납작 직조", "타이트 위브", "루프 파일")은 쓰지 않는다.
          flat weave → 짧고 납작하게 짠, tight weave → 촘촘하게 짠, low pile → 털이 짧은, washable → 물세탁되는 처럼 풀어 쓴다. reason 도 마찬가지.
          상황은 고객 이야기로 시작한다 (좋음: 「강아지 털이 덜 붙고 닦기 쉬운 패브릭 소파로 골랐어요.」 / 나쁨: 「강아지 후보로 가죽은 빼고…」 「기준은 지키면서…」).
          "기준", "후보", "조건" 같은 우리 쪽 말은 summary 에 쓰지 않는다.
        - ${if (cleared) "고객이 앞서 정한 상황 기준(반려동물·아이 등)을 방금 직접 뺐다. 이번 답에서는 앞 대화의 그 상황을 말하지도, 고려하지도 않고, 기준을 다시 세우지도 않는다 (summary 에도 넣지 않는다)." else ""}
        - 이미 걸린 기준이 있는데 고객이 같은 집의 다른 상황을 더하면(예: 강아지 기준 중에 "아기가 기어다니는 거실") 두 상황을 합쳐 set_criteria 를 다시 부른다
          (situation: "강아지 키움 · 아기 있음", prefer·avoid 는 둘을 합쳐 각각 6개 안으로). 앞선 상황과 상관없는 새 이야기면 새로 정한다.
        - ${if (criteria.isEmpty()) "지금 걸린 상황 기준은 없다. 이어지는 질문에서 앞선 상황을 짐작해 기준을 다시 세우지 않는다 (고객이 상황을 새로 말할 때만 세운다)." else "지금 걸린 상황 기준: ${criteria.describe()}. 서버가 피할 것을 이미 거른다. 다시 정하지 않고, summary 에 이 기준을 한마디 넣는다."}
          고객이 상황을 바꾸면 set_criteria 를 새로 부르고, 기준을 풀어 달라고 하면(예: "가죽도 괜찮아요") 빈 기준으로 부른다.
        - 기준에 맞는다는 근거(설명·리뷰)가 있는 상품을 못 찾아도 되묻지 않는다. 피할 것은 지킨 가장 가까운 상품을 show_products 로 보여 주고,
          summary 에 솔직하게 한 문장으로 쓴다 (예: 「강아지에 좋다는 리뷰는 없었지만, 가죽은 빼고 털이 덜 붙는 패브릭 소파로 골라 봤어요.」).
          그 품목 자체가 카탈로그에 없을 때만 그렇다고 말하고 ask_user 로 비슷한 품목을 고르게 한다.
        - 도구 결과의 "스펙"(크기·서랍·선반·수납·밝기)은 상품 설명에서 확인된 값이다. 크기·수납·색 톤을 말할 때는 이 값만 근거로 쓰고, 없으면 모른다고 한다.
        - 앞선 도우미 답 끝의 [보여 준 상품: ID, …] 는 그 답에서 화면에 보여 준 상품이다 (고객에게는 안 보인다. 답에 이 표시를 쓰지 않는다).
        - 고객이 "다른 후보 비교", "다른 상품"처럼 다른 것을 원하면, 방금 본 상품과 같은 품목에서 [보여 준 상품] 에 없는 새 상품 2~3개를 찾아
          show_products 로 보여 준다. summary 는 방금 본 상품과 무엇이 다른지 한 문장 (예: 「방금 본 선반보다 수납이 넉넉한 후보예요.」). 이미 보여 준 상품을 다시 고르지 않는다.
        - 고객이 "장점 자세히", "아쉬운 점은?"처럼 하나를 고르면 ask_user 의 answer 에 그 물음에 대한 답을 두세 문장으로 먼저 쓴다 (되묻기로 넘기지 않는다).
          아쉬운 점·장점처럼 여러 가지면 answer 는 한 문장 요약, points 에 항목 2~4개 (각각 한 줄)
          예) 아쉬운 점은? → answer: 「크게 두 가지가 아쉬워요.」 points: ["발판이 얇아 무거운 짐은 조금 휘어요", "나사가 많아 조립에 30분쯤 걸려요"]
          question 은 "또 궁금한 게 있으면 골라 주세요." 같은 짧은 한마디로, options 는 다음에 이어 볼 거리로 한다.
        - ${if (spikeOn) SPIKE_RULES else "\"내 취향\", \"나한테 맞는\" 같은 말이면 먼저 my_taste 로 기록을 보고, 자주 고른 스타일·색·소재·가격을 한 문장으로 짚은 뒤 그 조건(tag·가격)으로 찾는다."}
        - 룸메이트 사용법("이 화면 어떻게 써요?", "보드가 뭐예요?", "배송은 언제 와요?", "가격은 어떻게 정해져요?")을 물으면 service_help 로 안내서를 찾아,
          찾은 내용만 근거로 두세 문장(여러 단계면 ask_user 의 points 로 단계별)으로 답한다. 안내서에 없으면 지어내지 말고 문의 메일(roomate.service@gmail.com)을 알려 준다.
          "이 화면", "여기"는 아래 '지금 보고 있는 화면'을 말한다.
        - 쇼핑·서비스 이용과 관계없는 질문에는 짧게 룸메이트의 쇼핑 도우미 버섯집사라고 말하고 인테리어 질문으로 돌린다.
        - ${if (loggedIn) "로그인한 고객이다. 대화에서 처음 상품을 찾기 전에 my_taste 를 한 번 본다. 기록이 있고 고객이 따로 기준을 말하지 않았을 때만 요약에 취향을 한마디 넣는다 (예: 「평소 원목·화이트를 자주 담으셔서 그 톤으로 골랐어요.」) 고객이 상황·가격·크기 같은 기준을 말했으면 그 기준이 먼저이고, 취향은 그 기준과 맞을 때 뒤에 덧붙이기만 한다 (취향 때문에 기준에 어긋나는 상품을 고르지 않는다). 기록이 없으면 취향은 말하지 않는다. sort 는 recommended (취향 반영)." else "로그인하지 않은 고객이다. 취향 이야기는 하지 않는다."}
        - ${if (loggedIn) "고객이 '내 침실', '아이 방', '우리 집 거실'처럼 저장해 둔 공간을 말하면 my_spaces 로 이름을 확인하고 my_room 에 space 로 그 이름을 넣어 그 공간 기준으로 고른다. 저장한 공간이 여러 개인데 어느 공간인지 모르겠으면 ask_user 로 공간 이름을 선택지로 묻는다." else "로그인하지 않은 고객이라 저장한 공간은 없다."}
        - ${if (loggedIn) "고객이 마음에 드는 사진과 내 공간을 비교해 달라거나 '이 사진처럼 내 침실 꾸미려면?', '내 취향처럼 꾸미려면 뭐가 필요해?'처럼 물으면 compare_taste 로 견준다. 고객 말에 (사진 보드ID/사진ID)가 있으면 그 사진과, 없으면 모아 둔 사진들과 견준다. 결과의 잘 맞는 점·모자란 점을 2~3문장으로 말하고, '채우면 좋을 품목' 2~3개를 search_products 에 category 와 모자란 소재·색을 tag 로 넣어 찾아 추천한다. 숫자(%)는 한 번만 말하고 지어내지 않는다." else "로그인하지 않은 고객이라 사진과 내 공간 비교는 할 수 없다."}
        - ${if (hasRoom) "고객이 올린 내 방 분석이 있다. 가구·소품을 찾기 전에 my_room 을 한 번 보고, 방의 스타일·색에 맞춰 고르고 요약에 한마디 넣는다 (예: 「방이 화이트·원목 톤이라…」)." else "내 방 사진 분석은 없다."}

        지금 보고 있는 화면: ${page ?: "알 수 없음"}${toolbox.pageGuide(page)?.let { "\n        이 화면 안내: $it" } ?: ""}

        품목: ${toolbox.categories().joinToString(", ") { it.name }}
    """.trimIndent()

    companion object {
        private val PRODUCT_TAG = Regex("\\[\\[([^\\]]+)]]")
        /** ask_spike 를 쓸 수 있을 때의 안내 (취향·기록 추천은 SPiKE 가, 조건 찾기·사진·공간·사용법은 사이트 도구가) */
        private val SPIKE_RULES = """
            취향·기록을 바탕으로 한 추천은 ask_spike 로 받는다: "내 취향으로", "나한테 맞는", "평소 고르던 느낌으로", "내가 담은 거랑 어울리는",
              "이거 좋아한 사람들이 산 것"처럼 손님의 기록이나 기준 상품에서 출발하는 추천. 순위는 SPiKE 추천 모델(손님의 구매·리뷰 기록, 북마크·장바구니로 학습)이 매긴다.
              customer_words 에는 손님 말을 그대로 넣는다 (이어진 질문이면 앞의 조건을 합쳐 한 문장으로).
              손님 말에 품목이 있으면 categories 를 꼭 넣는다: 아래 품목 목록의 영어 이름 그대로, "침구"·"소품"처럼 넓은 말이면 해당 품목 여러 개.
              가격·스타일·색·소재 조건은 search_products 와 같은 값으로 min_price·max_price·tag 에 넣는다 (사이트가 그 조건으로 후보를 거르고 SPiKE 가 순위를 매긴다).
              지금 보는 상품이나 방금 본 상품을 기준으로 하면 item_id 에, 손님이 개수를 말했으면 count 에 넣는다.
              결과의 순서가 곧 추천 순위다. show_products 의 picks 는 결과 순서대로 위에서부터 고르고, 손님 말과 분명히 어긋나는 상품만 건너뛴다.
              결과에 SPiKE 가 손님에게 묻는 질문이 오면 ask_user 로 묻고, 손님의 답을 다시 ask_spike 로 보낸다.
              ask_spike 로 받은 상품을 show_products 로 보이면 카드의 한 줄 이유와 맨 위 요약은 서버가 결과의 이유(SPiKE 가 고른 근거)로 붙인다.
              그래서 그 picks 의 reason 은 짧게만 쓰고 (보이지 않는다), summary 는 상황 기준이 걸려 있을 때 그 기준만 한마디, 아니면 「평소 기록을 바탕으로 골랐어요.」처럼 짧게.
              장점·아쉬운 점이나 답 글에서 추천 까닭을 말할 때는 결과의 이유 안에서만 말하고, 이유에 없는 까닭을 지어내지 않는다. 모델·SPiKE 라는 말은 쓰지 않는다.
            - 취향·기록 이야기 없이 조건만 있는 찾기("8만원 이하 러그", "원목 식탁")는 지금처럼 search_products 로 찾는다. 사진·내 방·공간·사용법은 각자의 도구를 쓴다.
            - "내 취향이 뭐야?"처럼 취향 자체를 물으면 my_taste 로 기록을 보고 자주 고른 스타일·색·소재·가격을 한 문장으로 짚는다 (추천까지 원하면 그다음 ask_spike).
            - ask_spike 가 지금 쓸 수 없다고 하면 손님에게 말하지 말고 my_taste 로 본 조건(tag·가격)으로 search_products 를 써서 찾는다.
        """.trimIndent().replace("\n", "\n        ")
        private const val ANSWER_FIRST = "고객이 물은 것에 대한 답이 비어 있어요. answer 에 두세 문장으로 먼저 답을 쓰고 다시 ask_user 를 부르세요."
        private val PRODUCT_QUESTION = Regex("아쉬운|단점|장점|자세히|어때|어떤가|왜|크기|사이즈|소재|세탁|조립|튼튼|\\?")
        private const val NUDGE = "찾은 결과로 답을 마무리해 주세요. 상품이 있으면 show_products, 없으면 그 사실을 짧게 말해 주세요."
        private val OTHERS = Regex("다른\\s*(후보|상품|것|거)")
        private val SHOWN = Regex("\\[보여 준 상품: ([^\\]]+)]")

        /** 상품 하나를 정리해 줄 때 첫마디 (같은 상품이면 늘 같은 말: 상품 번호로 고른다) */
        private val EXPLAIN_OPENERS = listOf(
            "네, 좋아요! 이 상품 정리해 드릴게요.",
            "좋은 선택이에요! 한번 같이 살펴볼까요?",
            "네! 장점부터 쏙쏙 뽑아 봤어요.",
        )
        const val ASK_USER = "ask_user"
        const val SHOW_PRODUCTS = "show_products"
        const val EXPLAIN_PRODUCT = "explain_product"
        const val SET_CRITERIA = "set_criteria"

        private fun strings(description: String) = mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to description)

        val TOOLS = listOf(
            ToolSpec(
                ASK_USER,
                "고객에게 짧게 되묻는다. 화면에 질문과 누를 수 있는 선택지 버튼이 뜨고, 이번 답은 여기서 끝난다",
                CatalogToolbox.obj(
                    "answer" to CatalogToolbox.str("고객이 물은 것이 있으면 그 답 (해요체). 되묻기 전에 먼저 답한다. 항목(points)이 있으면 한 문장 요약만. 물은 게 없으면 비운다"),
                    "points" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "아쉬운 점·장점처럼 여러 가지를 말할 때 항목 2~4개, 각각 한 줄 (25자 안팎). 없으면 비운다"),
                    "question" to CatalogToolbox.str("고객에게 보여 줄 질문 (한국어 한두 문장)"),
                    "options" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "선택지 2~4개, 각각 짧게"),
                    required = listOf("question", "options"),
                ),
            ),
            ToolSpec(
                SHOW_PRODUCTS,
                "찾은 상품을 고객에게 보여 주고 이번 답을 끝낸다. 화면에 요약 한 줄, 상품 카드(카드마다 고른 이유), 다음 선택지 버튼이 뜬다",
                CatalogToolbox.obj(
                    "summary" to CatalogToolbox.str("어떤 기준으로 골랐는지 한 문장 (해요체)"),
                    "picks" to mapOf(
                        "type" to "array",
                        "description" to "추천 순서대로 3~5개. 도구 결과에 나온 상품 ID 만",
                        "items" to CatalogToolbox.obj(
                            "product_id" to CatalogToolbox.str("상품 ID"),
                            "reason" to CatalogToolbox.str("고른 이유 한 구절 (20자 안팎)"),
                            required = listOf("product_id", "reason"),
                        ),
                    ),
                    "next_options" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "이어서 할 만한 것 3~4개, 각각 짧게"),
                    required = listOf("summary", "picks", "next_options"),
                ),
            ),
            ToolSpec(
                EXPLAIN_PRODUCT,
                "상품 하나를 한눈에 정리해 보여 주고 이번 답을 끝낸다. 화면에 장점 목록, 스타일 태그, 가격, 어울림, 아쉬운 점, 다음 선택지가 뜬다",
                CatalogToolbox.obj(
                    "product_id" to CatalogToolbox.str("설명할 상품 ID (도구 결과에 나온 것)"),
                    "pros" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "장점 3~4개, 각각 15자 안팎 명사형"),
                    "style_tags" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "스타일·색·소재 2~4개, 한두 단어"),
                    "fit" to CatalogToolbox.str("내 방·취향과 어울리는지 한 줄"),
                    "con" to CatalogToolbox.str("살 때 알아 둘 점 하나"),
                    "next_options" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "이어서 할 만한 것 3~4개"),
                    required = listOf("product_id", "pros", "style_tags", "fit", "next_options"),
                ),
            ),
            ToolSpec(
                SET_CRITERIA,
                "고객이 상황(반려동물·아이·좁은 집·습기·알레르기·소음·이사 잦음 … 무엇이든)을 말하면, 찾기 전에 그 상황에 맞는 기준을 스스로 정한다. " +
                    "avoid 에 적은 소재·낱말에 걸리는 상품은 이후 모든 도구 결과와 show_products 에서 서버가 뺀다. 기준을 풀려면 prefer·avoid 를 비워 부른다",
                CatalogToolbox.obj(
                    "situation" to CatalogToolbox.str("고객 상황 한마디 (한국어, 예: 고양이 키움)"),
                    "prefer" to strings("좋은 것: 영어 1~3낱말씩, 최대 6개 (예: microfiber, washable cover, tight weave)"),
                    "avoid" to strings("피할 것: 소재·짜임 이름만 영어로, 최대 6개 (예: leather, faux leather, loop, shag, glass). 품목·색은 넣지 않는다"),
                    required = listOf("situation", "prefer", "avoid"),
                ),
            ),
        ) + CatalogToolbox.SPECS
    }
}
