package com.swacademy.interior.assistant.adapter.out.llm

import com.swacademy.interior.assistant.application.port.out.LanguageModelException
import com.swacademy.interior.assistant.application.port.out.LanguageModelPort
import com.swacademy.interior.assistant.application.port.out.LlmBlock
import com.swacademy.interior.assistant.application.port.out.LlmMessage
import com.swacademy.interior.assistant.application.port.out.LlmResponse
import com.swacademy.interior.assistant.application.port.out.LlmRole
import com.swacademy.interior.assistant.application.port.out.ToolSpec
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.time.Duration

/**
 * 쇼핑 도우미 모델 설정 (interior.assistant).
 * 키는 .env 의 ANTHROPIC_API_KEY 에서 읽고 로그·응답에 남기지 않는다
 */
@ConfigurationProperties(prefix = "interior.assistant")
data class AssistantProperties(
    val apiKey: String = "",
    /** 조직 키가 작업 공간 지정을 요구하면 (.env 의 ANTHROPIC_WORKSPACE_ID, interior-data 스크립트와 같은 방식) */
    val workspaceId: String = "",
    val model: String = "claude-haiku-5-5",
    val maxTokens: Int = 1_024,
    val baseUrl: String = "https://api.anthropic.com",
    val timeout: Duration = Duration.ofSeconds(60),
    /** 시작 화면에서 사진으로 공간 종류를 알아볼 때 쓰는 작은 모델 (빠르고 싸게) */
    val spaceModel: String = "claude-haiku-5-5",
) {
    override fun toString(): String = "AssistantProperties(model=$model, spaceModel=$spaceModel, maxTokens=$maxTokens, baseUrl=$baseUrl, apiKey=${if (apiKey.isBlank()) "없음" else "있음"}, workspace=${if (workspaceId.isBlank()) "없음" else "있음"})"
}

@Configuration
@EnableConfigurationProperties(AssistantProperties::class)
class AssistantConfig

/** Claude Messages API (tool use). 대화·도구를 Anthropic 형식으로 바꿔 보내고, 응답 블록(text·tool_use)을 되돌린다 */
@Component
class AnthropicLanguageModel(
    private val properties: AssistantProperties,
) : LanguageModelPort {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().addModule(kotlinModule()).build()
    private val http = RestClient.builder()
        .baseUrl(properties.baseUrl)
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(10))
            setReadTimeout(properties.timeout)
        })
        .build()

    init {
        log.info("쇼핑 도우미 모델: {}", properties)
    }

    override fun isEnabled(): Boolean = properties.apiKey.isNotBlank()

    override fun respond(system: String, messages: List<LlmMessage>, tools: List<ToolSpec>): LlmResponse {
        if (!isEnabled()) throw LanguageModelException("API 키가 없습니다")
        val body = buildMap<String, Any?> {
            put("model", properties.model)
            put("max_tokens", properties.maxTokens)
            put("system", system)
            put("messages", messages.map(::toWire))
            if (tools.isNotEmpty()) put("tools", tools.map { mapOf("name" to it.name, "description" to it.description, "input_schema" to it.inputSchema) })
        }
        val raw = try {
            http.post()
                .uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .header("x-api-key", properties.apiKey)
                .header("anthropic-version", API_VERSION)
                .headers { if (properties.workspaceId.isNotBlank()) it.set("anthropic-workspace-id", properties.workspaceId) }
                .body(json.writeValueAsString(body))
                .retrieve()
                .body(String::class.java) ?: throw LanguageModelException("빈 응답")
        } catch (e: RestClientResponseException) {
            // Anthropic 오류 본문은 {"error": {"type", "message"}} (키는 들어 있지 않다). 원인을 알 수 있게 종류·메시지를 남긴다
            val error = runCatching { json.readTree(e.responseBodyAsString).path("error") }.getOrNull()
            log.warn(
                "Claude 호출 실패: HTTP {} {} - {}",
                e.statusCode.value(),
                error?.path("type")?.asString() ?: "",
                error?.path("message")?.asString()?.take(300) ?: "",
            )
            throw LanguageModelException("언어 모델 호출 실패 (HTTP ${e.statusCode.value()})", e)
        } catch (e: RestClientException) {
            log.warn("Claude 호출 실패: {}", e.javaClass.simpleName)
            throw LanguageModelException("언어 모델 호출 실패", e)
        }
        return fromWire(json.readTree(raw))
    }

    private fun toWire(message: LlmMessage): Map<String, Any?> = mapOf(
        "role" to if (message.role == LlmRole.USER) "user" else "assistant",
        "content" to message.blocks.map { block ->
            when (block) {
                is LlmBlock.Text -> mapOf("type" to "text", "text" to block.text)
                is LlmBlock.ToolCall -> mapOf("type" to "tool_use", "id" to block.id, "name" to block.name, "input" to block.input)
                is LlmBlock.ToolResult -> mapOf("type" to "tool_result", "tool_use_id" to block.callId, "content" to block.content, "is_error" to block.isError)
            }
        },
    )

    @Suppress("UNCHECKED_CAST")
    private fun fromWire(root: JsonNode): LlmResponse {
        val blocks = root.path("content").mapNotNull { node ->
            when (node.path("type").asString()) {
                "text" -> LlmBlock.Text(node.path("text").asString())
                "tool_use" -> LlmBlock.ToolCall(
                    id = node.path("id").asString(),
                    name = node.path("name").asString(),
                    input = json.convertValue(node.path("input"), Map::class.java) as Map<String, Any?>,
                )
                else -> null // thinking 등 다른 블록은 쓰지 않는다
            }
        }
        // 도구 결과를 받은 뒤 아무 말 없이 끝내는 경우가 있다: 실패로 끝내지 않고 빈 응답으로 돌려 도우미가 다시 재촉한다
        if (blocks.isEmpty()) log.warn("Claude 응답에 내용이 없어요 (stop_reason={})", root.path("stop_reason").asString())
        else if (root.path("stop_reason").asString() == "max_tokens") log.warn("Claude 응답이 max_tokens 에서 잘렸어요")
        return LlmResponse(blocks)
    }

    companion object {
        const val API_VERSION = "2023-06-01"
    }
}
