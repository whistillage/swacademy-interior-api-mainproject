package com.swacademy.interior.recommendation.adapter.out.embedding

import com.swacademy.interior.assistant.application.port.out.AgentAnswer
import com.swacademy.interior.assistant.application.port.out.AgentMessage
import com.swacademy.interior.assistant.application.port.out.AgentState
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentException
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentPort
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * 쇼핑 도우미의 ask_spike 가 부르는 SPiKE 추천 에이전트 (A2A). 주소(interior.spike.agent-url)와 키가 있어야 켜진다.
 * 키는 MCP 와 같은 interior 사이트 키다. 기록에는 상태와 보낸 칸 이름만 남긴다 (손님의 말·값·키는 남기지 않는다)
 */
@Component
class SpikeAgentAdapter(
    properties: SpikeProperties,
) : RecommendationAgentPort {
    private val log = LoggerFactory.getLogger(javaClass)
    private val client = if (properties.isAgentConfigured()) {
        SpikeAgentClient(properties.agentUrl, properties.key, properties.connectTimeout, properties.agentTimeout)
    } else null

    init {
        if (client == null) log.info("interior.spike.agent-url 이나 key 가 없어 쇼핑 도우미가 ask_spike 를 쓰지 않습니다")
        else log.info("쇼핑 도우미 ask_spike: SPiKE 추천 에이전트 {}", properties.agentUrl)
    }

    override fun isEnabled(): Boolean = client != null

    override fun send(message: AgentMessage): AgentAnswer {
        val c = client ?: throw RecommendationAgentException("SPiKE 추천 에이전트 주소나 키가 없습니다")
        val started = System.nanoTime()
        val answer = try {
            c.send(message)
        } catch (e: RecommendationAgentException) {
            log.warn("SPiKE 추천 에이전트를 쓸 수 없습니다: {}", e.message)
            throw e
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        when (answer.state) {
            AgentState.COMPLETED, AgentState.INPUT_REQUIRED ->
                log.info("SPiKE 추천 에이전트 {} ({} ms, 보낸 칸 {}, 받은 칸 {})", answer.state, ms, message.data.keys, answer.data.keys)
            else -> log.warn("SPiKE 추천 에이전트 {} ({} ms): {}", answer.state, ms, answer.data["error"])
        }
        return answer
    }
}
