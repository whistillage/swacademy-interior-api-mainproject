package com.swacademy.interior.recommendation.adapter.out.embedding

import com.sun.net.httpserver.HttpServer
import com.swacademy.interior.assistant.application.port.out.AgentMessage
import com.swacademy.interior.assistant.application.port.out.AgentState
import com.swacademy.interior.assistant.application.port.out.RecommendationAgentException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.net.InetSocketAddress

/**
 * 가짜 SPiKE 추천 에이전트 (A2A 1.0 JSON-RPC SendMessage, 「SPiKE 사이트 호출 안내서」 3장의 모양) 에 어댑터를 붙여 본다
 */
class SpikeAgentAdapterTest {

    private val json = JsonMapper.builder().addModule(kotlinModule()).build()

    private val bodies = mutableListOf<Map<String, Any?>>()
    private val headers = mutableListOf<Map<String, String?>>()
    private var status = 200

    /** 있으면 JSON-RPC 답 대신 이 본문을 그대로 돌려준다 (모양이 틀린 답) */
    private var raw: String? = null

    /** 받은 메시지 → 돌려줄 result (또는 error) */
    private var reply: (Map<String, Any?>) -> Map<String, Any?> = { emptyMap() }

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            headers += listOf("Authorization", "A2A-Version", "Content-Type").associateWith { ex.requestHeaders.getFirst(it) }
            @Suppress("UNCHECKED_CAST")
            val body = json.readValue(ex.requestBody.readAllBytes(), Map::class.java) as Map<String, Any?>
            bodies += body
            @Suppress("UNCHECKED_CAST")
            val message = (body["params"] as Map<String, Any?>)["message"] as Map<String, Any?>
            val out = raw ?: if (status == 200) json.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to body["id"]) + reply(message)) else ""
            val bytes = out.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        start()
    }

    private val url = "http://127.0.0.1:${server.address.port}/"

    @AfterEach
    fun stop() = server.stop(0)

    private fun adapter(agentUrl: String = url) = SpikeAgentAdapter(SpikeProperties(key = "spk_interior_test", agentUrl = agentUrl))

    private fun task(state: String, parts: List<Map<String, Any?>>, artifact: Boolean) = mapOf(
        "result" to mapOf(
            "task" to mapOf(
                "id" to "task-1", "contextId" to "ctx-1",
                "status" to (mapOf("state" to state) + if (artifact) emptyMap() else mapOf("message" to mapOf("role" to "ROLE_AGENT", "parts" to parts))),
            ) + if (artifact) mapOf("artifacts" to listOf(mapOf("artifactId" to "a", "parts" to parts))) else emptyMap(),
        ),
    )

    @Test
    fun `손님의 말과 참고 데이터를 SendMessage 로 보내고, 완료 답의 글과 데이터를 읽는다`() {
        reply = {
            task(
                "TASK_STATE_COMPLETED",
                listOf(mapOf("text" to "「Plate」를 골랐어요."), mapOf("data" to mapOf("kind" to "list", "items" to listOf(mapOf("rank" to 1.0, "item_id" to "P1"))))),
                artifact = true,
            )
        }

        val answer = adapter().send(AgentMessage("내 취향으로", mapOf("domain" to "interior_dining", "n" to 10, "user_id" to null)))

        assertThat(answer.state).isEqualTo(AgentState.COMPLETED)
        assertThat(answer.text).isEqualTo("「Plate」를 골랐어요.")
        assertThat((answer.data["items"] as List<*>).single()).isEqualTo(mapOf("rank" to 1.0, "item_id" to "P1"))
        assertThat(answer.contextId).isEqualTo("ctx-1")
        assertThat(answer.taskId).isEqualTo("task-1")

        val body = bodies.single()
        assertThat(body["method"]).isEqualTo("SendMessage")
        @Suppress("UNCHECKED_CAST")
        val message = (body["params"] as Map<String, Any?>)["message"] as Map<String, Any?>
        assertThat(message["role"]).isEqualTo("ROLE_USER")
        assertThat(message).doesNotContainKeys("contextId", "taskId")
        assertThat(message["parts"]).isEqualTo(listOf(mapOf("text" to "내 취향으로"), mapOf("data" to mapOf("domain" to "interior_dining", "n" to 10))))
        assertThat(headers.single()["Authorization"]).isEqualTo("Bearer spk_interior_test")
        assertThat(headers.single()["A2A-Version"]).isEqualTo("1.0")
    }

    @Test
    fun `되묻기는 상태 메시지에서 읽고, 답은 같은 작업·대화로 데이터 없이도 보낼 수 있다`() {
        reply = {
            task(
                "TASK_STATE_INPUT_REQUIRED",
                listOf(mapOf("text" to "어떤 조건인가요?"), mapOf("data" to mapOf("needs" to listOf("candidates"), "conditions" to "3만원 이하"))),
                artifact = false,
            )
        }

        val answer = adapter().send(AgentMessage("조건에 맞는 후보 0개", emptyMap(), "ctx-1", "task-1"))

        assertThat(answer.state).isEqualTo(AgentState.INPUT_REQUIRED)
        assertThat(answer.text).isEqualTo("어떤 조건인가요?")
        assertThat(answer.data["needs"]).isEqualTo(listOf("candidates"))
        @Suppress("UNCHECKED_CAST")
        val message = (bodies.single()["params"] as Map<String, Any?>)["message"] as Map<String, Any?>
        assertThat(message["contextId"]).isEqualTo("ctx-1")
        assertThat(message["taskId"]).isEqualTo("task-1")
        assertThat(message["parts"]).isEqualTo(listOf(mapOf("text" to "조건에 맞는 후보 0개")))
    }

    @Test
    fun `실패 답은 상태로, JSON-RPC 오류·HTTP 거절·꺼진 서버는 예외로`() {
        reply = { task("TASK_STATE_FAILED", listOf(mapOf("text" to "지금은 추천할 수 없어요."), mapOf("data" to mapOf("error" to "llm_unavailable"))), artifact = false) }
        val failed = adapter().send(AgentMessage("추천"))
        assertThat(failed.state).isEqualTo(AgentState.FAILED)
        assertThat(failed.data["error"]).isEqualTo("llm_unavailable")

        reply = { mapOf("error" to mapOf("code" to -32009, "message" to "version")) }
        assertThatThrownBy { adapter().send(AgentMessage("추천")) }.isInstanceOf(RecommendationAgentException::class.java).hasMessageContaining("-32009")

        status = 401
        assertThatThrownBy { adapter().send(AgentMessage("추천")) }
            .isInstanceOf(RecommendationAgentException::class.java).hasMessageContaining("401").hasMessageNotContaining("spk_interior_test")

        assertThatThrownBy { adapter("http://127.0.0.1:1/").send(AgentMessage("추천")) }.isInstanceOf(RecommendationAgentException::class.java)
    }

    @Test
    fun `JSON 이 아닌 답과 데이터 조각이 객체가 아닌 답은 닿지 않은 것과 같은 예외로`() {
        raw = "<html>proxy error</html>"
        assertThatThrownBy { adapter().send(AgentMessage("추천")) }.isInstanceOf(RecommendationAgentException::class.java)

        raw = null
        reply = { task("TASK_STATE_COMPLETED", listOf(mapOf("text" to "답"), mapOf("data" to listOf(1, 2))), artifact = true) }
        assertThatThrownBy { adapter().send(AgentMessage("추천")) }.isInstanceOf(RecommendationAgentException::class.java)
    }

    @Test
    fun `주소나 키가 없으면 꺼져 있다`() {
        assertThat(SpikeAgentAdapter(SpikeProperties(key = "k")).isEnabled()).isFalse()
        assertThat(SpikeAgentAdapter(SpikeProperties(agentUrl = url)).isEnabled()).isFalse()
        assertThat(adapter().isEnabled()).isTrue()
    }
}
