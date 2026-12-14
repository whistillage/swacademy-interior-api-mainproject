package com.swacademy.interior.recommendation.adapter.out.embedding

import com.swacademy.interior.assistant.application.port.out.AgentAnswer
import com.swacademy.interior.assistant.application.port.out.AgentMessage
import com.swacademy.interior.assistant.application.port.out.AgentState
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentException
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.HttpStatusCodeException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.time.Duration
import java.util.UUID

/**
 * SPiKE 추천 에이전트 (mySPiKE-serving a2a_server.py) 를 부르는 작은 클라이언트. A2A 명세 1.0, JSON-RPC SendMessage
 * (「SPiKE 사이트 호출 안내서」 3장): 글 조각(손님의 말) + 데이터 조각(참고 데이터) 하나를 보내고 작업(task)을 받는다.
 * 키는 Authorization 머리글로만 보내고 로그·예외 메시지에 남기지 않는다
 */
class SpikeAgentClient(
    private val url: String,
    private val key: String,
    connectTimeout: Duration,
    readTimeout: Duration,
) {
    private val json = JsonMapper.builder().addModule(kotlinModule()).build()
    private val http = RestClient.builder()
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(connectTimeout)
            setReadTimeout(readTimeout)
        })
        .build()

    fun send(message: AgentMessage): AgentAnswer {
        val parts = listOf(mapOf("text" to message.text)) +
            (if (message.data.isEmpty()) emptyList() else listOf(mapOf("data" to message.data.filterValues { it != null })))
        val body = mapOf(
            "jsonrpc" to "2.0",
            "id" to UUID.randomUUID().toString(),
            "method" to "SendMessage",
            "params" to mapOf(
                "message" to linkedMapOf<String, Any>(
                    "messageId" to UUID.randomUUID().toString(),
                    "role" to "ROLE_USER",
                    "parts" to parts,
                ).apply {
                    message.contextId?.let { put("contextId", it) }
                    message.taskId?.let { put("taskId", it) }
                },
            ),
        )
        val text = try {
            http.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer $key")
                .header("A2A-Version", A2A_VERSION)
                .body(json.writeValueAsString(body))
                .retrieve()
                .body(String::class.java)
        } catch (e: HttpStatusCodeException) {
            // 401 = 키가 틀림 (에이전트 로그에 키 앞부분이 남는다). 본문에 키는 없다
            throw RecommendationAgentException("SPiKE 추천 에이전트가 거절했습니다 (HTTP ${e.statusCode.value()})", e)
        } catch (e: RestClientException) {
            throw RecommendationAgentException("SPiKE 추천 에이전트에 닿지 않습니다 (${e.javaClass.simpleName})", e)
        } ?: throw RecommendationAgentException("SPiKE 추천 에이전트의 빈 응답")
        return try {
            parse(json.readTree(text))
        } catch (e: JacksonException) {
            // JSON 이 아닌 답, 데이터 조각이 객체가 아닌 답: 닿지 않은 것으로 본다 (도우미가 추천 없이 답한다)
            throw RecommendationAgentException("SPiKE 추천 에이전트의 답을 읽을 수 없습니다 (${e.javaClass.simpleName})", e)
        }
    }

    private fun parse(root: JsonNode): AgentAnswer {
        root.path("error").takeIf { !it.isMissingNode && !it.isNull }?.let {
            throw RecommendationAgentException("SPiKE 추천 에이전트 JSON-RPC 오류 ${it.path("code").asString()}: ${it.path("message").asString()}")
        }
        val task = root.path("result").path("task")
        if (task.isMissingNode || task.isNull) throw RecommendationAgentException("SPiKE 추천 에이전트 응답에 task 가 없습니다")
        val state = STATES[task.path("status").path("state").asString()] ?: AgentState.OTHER
        val artifacts = task.path("artifacts")
        val parts = if (state == AgentState.COMPLETED && artifacts.isArray && artifacts.size() > 0) artifacts.path(0).path("parts")
        else task.path("status").path("message").path("parts")
        val texts = mutableListOf<String>()
        var data: Map<String, Any?> = emptyMap()
        for (part in parts) {
            if (part.has("text")) texts += part.path("text").asString()
            else if (part.has("data") && data.isEmpty()) {
                @Suppress("UNCHECKED_CAST")
                data = json.treeToValue(part.path("data"), Map::class.java) as Map<String, Any?>
            }
        }
        return AgentAnswer(state, texts.joinToString(" ").trim(), data, task.path("contextId").asString(), task.path("id").asString())
    }

    companion object {
        const val A2A_VERSION = "1.0"
        private val STATES = mapOf(
            "TASK_STATE_COMPLETED" to AgentState.COMPLETED,
            "TASK_STATE_INPUT_REQUIRED" to AgentState.INPUT_REQUIRED,
            "TASK_STATE_FAILED" to AgentState.FAILED,
            "TASK_STATE_REJECTED" to AgentState.REJECTED,
        )
    }
}
