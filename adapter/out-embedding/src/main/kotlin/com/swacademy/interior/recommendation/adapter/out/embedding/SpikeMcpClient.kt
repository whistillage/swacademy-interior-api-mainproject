package com.swacademy.interior.recommendation.adapter.out.embedding

import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/** SPiKE 서버가 도구 호출을 거절했다 (모르는 회원, 기준 없음 등). 메시지는 서버가 보낸 한국어 이유 */
class SpikeToolException(message: String) : RuntimeException(message)

/** SPiKE 서버에 닿지 못했다 (꺼짐, 시간 초과, 키 거절 등) */
class SpikeUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * SPiKE MCP 서버 (mySPiKE-serving mcp_server.py --transport http) 를 부르는 작은 클라이언트.
 * 「SPiKE 사이트 호출 안내서」 2장 그대로: initialize → notifications/initialized 로 세션을 열고, tools/call 을 보낸다.
 * 세션은 이어서 쓰고, 서버를 다시 켜서 세션을 모르면(HTTP 404) 새로 열어 한 번 더 보낸다.
 * 키는 Authorization 머리글로만 보내고 로그·예외 메시지에 남기지 않는다
 */
class SpikeMcpClient(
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
    private val ids = AtomicLong(1)

    @Volatile
    private var session: String? = null

    /** 도구 하나를 불러 structuredContent 를 돌려준다 */
    fun call(tool: String, arguments: Map<String, Any?>): JsonNode {
        val body = mapOf(
            "jsonrpc" to "2.0", "id" to ids.getAndIncrement(), "method" to "tools/call",
            "params" to mapOf("name" to tool, "arguments" to arguments.filterValues { it != null }),
        )
        val root = try {
            post(body, open())
        } catch (e: HttpClientErrorException.NotFound) {
            session = null // 서버를 다시 켜서 모르는 세션: 새로 열고 한 번 더
            try {
                post(body, open())
            } catch (again: HttpClientErrorException.NotFound) {
                session = null
                throw SpikeUnavailableException("새 세션도 받지 않습니다 (HTTP 404)", again)
            }
        }
        root.path("error").takeIf { !it.isMissingNode && !it.isNull }?.let {
            throw SpikeToolException(it.path("message").asString().ifBlank { "MCP 오류" })
        }
        val result = root.path("result")
        if (result.path("isError").asBoolean(false)) {
            throw SpikeToolException(result.path("content").path(0).path("text").asString().ifBlank { "도구 오류" })
        }
        val content = result.path("structuredContent")
        if (content.isMissingNode || content.isNull) throw SpikeUnavailableException("$tool 응답에 structuredContent 가 없습니다")
        return content
    }

    private fun open(): String = session ?: synchronized(this) {
        session ?: start().also { session = it }
    }

    private fun start(): String {
        val init = mapOf(
            "jsonrpc" to "2.0", "id" to ids.getAndIncrement(), "method" to "initialize",
            "params" to mapOf(
                "protocolVersion" to PROTOCOL_VERSION, "capabilities" to emptyMap<String, Any>(),
                "clientInfo" to mapOf("name" to "interior-api", "version" to "1"),
            ),
        )
        try {
            val response = send(init, null)
            val id = response.headers.getFirst(SESSION_HEADER) ?: throw SpikeUnavailableException("initialize 응답에 세션 번호가 없습니다")
            send(mapOf("jsonrpc" to "2.0", "method" to "notifications/initialized"), id)
            return id
        } catch (e: HttpClientErrorException.NotFound) {
            throw SpikeUnavailableException("MCP 주소가 아닙니다 (HTTP 404): 주소 끝이 /mcp 인지 보세요", e)
        }
    }

    private fun post(body: Map<String, Any?>, sessionId: String): JsonNode {
        val text = send(body, sessionId).body ?: throw SpikeUnavailableException("빈 응답")
        return try {
            json.readTree(text)
        } catch (e: JacksonException) {
            // JSON 이 아닌 답 (중간 프록시의 HTML 등): 닿지 않은 것으로 본다 (어댑터가 취향 없이 추천)
            throw SpikeUnavailableException("SPiKE 서버의 답이 JSON 이 아닙니다", e)
        }
    }

    private fun send(body: Map<String, Any?>, sessionId: String?) = try {
        http.post()
            .uri(url)
            .contentType(MediaType.APPLICATION_JSON)
            .header("Accept", "application/json, text/event-stream")
            .header("Authorization", "Bearer $key")
            .headers {
                if (sessionId != null) {
                    it.set(SESSION_HEADER, sessionId)
                    it.set("MCP-Protocol-Version", PROTOCOL_VERSION)
                }
            }
            .body(json.writeValueAsString(body))
            .retrieve()
            .toEntity(String::class.java)
    } catch (e: HttpClientErrorException.NotFound) {
        throw e // 모르는 세션: call 이 새로 열고 다시 보낸다
    } catch (e: HttpClientErrorException) {
        // 401 = 키가 틀림 (서버 로그에 키 앞부분이 남는다). 본문에 키는 없다
        throw SpikeUnavailableException("SPiKE 서버가 거절했습니다 (HTTP ${e.statusCode.value()})", e)
    } catch (e: RestClientException) {
        throw SpikeUnavailableException("SPiKE 서버에 닿지 않습니다 (${e.javaClass.simpleName})", e)
    }

    companion object {
        const val PROTOCOL_VERSION = "2025-11-25"
        const val SESSION_HEADER = "mcp-session-id"
    }
}
