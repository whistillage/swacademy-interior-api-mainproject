package com.swacademy.interior.assistant.application.port.out

/**
 * SPiKE 추천 에이전트 (A2A). 쇼핑 도우미의 ask_spike 가 손님의 말과 참고 데이터를 보내고 답을 받는다.
 * 어댑터가 구현한다. 주소나 키가 없으면 isEnabled() = false 이고 도우미는 ask_spike 를 쓰지 않는다
 */
interface RecommendationAgentPort {
    fun isEnabled(): Boolean

    /** 메시지 하나를 보내고 작업(task)의 상태를 받는다. 에이전트에 닿지 못하면 RecommendationAgentException */
    fun send(message: AgentMessage): AgentAnswer
}

/**
 * 에이전트에 보내는 메시지 (「SPiKE 사이트 호출 안내서」 3장).
 * @param text 손님의 말, 또는 되묻기에 답하는 사이트의 짧은 설명 (비면 안 된다)
 * @param data 참고 데이터 (domain, user_id, user_items, viewing_item, candidates, n …). 비면 보내지 않는다
 * @param contextId 같은 손님의 대화 (처음이면 null)
 * @param taskId 에이전트가 되물은 작업에 답할 때만
 */
class AgentMessage(
    val text: String,
    val data: Map<String, Any?> = emptyMap(),
    val contextId: String? = null,
    val taskId: String? = null,
)

enum class AgentState { COMPLETED, INPUT_REQUIRED, FAILED, REJECTED, OTHER }

/**
 * 에이전트의 답. 완료면 text = 손님에게 보일 말, data = {kind, domain, items: [{rank, item_id, name}], warnings …};
 * 되묻기면 text = 질문, data = {needs, conditions, mentions}; 실패·거절이면 data = {error}
 */
class AgentAnswer(
    val state: AgentState,
    val text: String,
    val data: Map<String, Any?>,
    val contextId: String,
    val taskId: String,
)

class RecommendationAgentException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
