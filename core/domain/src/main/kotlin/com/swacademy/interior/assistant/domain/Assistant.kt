package com.swacademy.interior.assistant.domain

/** 쇼핑 도우미 대화의 한 마디 (화면 ↔ 서버) */
enum class ChatRole { USER, ASSISTANT }

class ChatMessage(val role: ChatRole, text: String) {
    val text: String = text.trim()

    init {
        require(this.text.isNotEmpty()) { "빈 메시지는 보낼 수 없습니다" }
        require(this.text.length <= AssistantPolicy.MAX_MESSAGE_CHARS) { "메시지는 ${AssistantPolicy.MAX_MESSAGE_CHARS}자까지 보낼 수 있습니다" }
    }
}

/** 도우미 규칙: 대화 길이·도구 호출 횟수·보여 줄 상품 수 */
object AssistantPolicy {
    const val MAX_MESSAGE_CHARS = 1_000
    /** 서버에 보내는 최근 대화 (오래된 것은 버린다) */
    const val MAX_HISTORY = 12
    /** 한 번 답할 때 도구를 부르는 최대 횟수 (끝없이 찾지 않게) */
    const val MAX_TOOL_ROUNDS = 6
    const val MAX_PRODUCTS = 8

    /** 최근 대화만 남기고, 맨 앞이 도우미 말이면 뺀다 (모델은 사용자 말로 시작해야 한다) */
    fun trim(history: List<ChatMessage>): List<ChatMessage> =
        history.takeLast(MAX_HISTORY).dropWhile { it.role == ChatRole.ASSISTANT }
}

/**
 * 답에 적힌 상품 표시 [[상품ID]] 를 찾아 화면에 카드로 보여 줄 상품을 고른다.
 * 도구 결과로 실제로 받은 상품만 인정한다 (모델이 지어낸 ID 는 버린다). 표시는 글에서 지운다
 */
object ProductMentions {
    private val MARK = Regex("""\[\[([A-Za-z0-9_-]{1,32})]]""")
    /** 상품 줄: "[[ID]] 한 줄 이유" (앞에 -·• 가 있어도 된다) */
    private val ITEM_LINE = Regex("""^\s*[-•*]?\s*\[\[([A-Za-z0-9_-]{1,32})]]\s*[-:·]?\s*(.*)$""")

    /**
     * 답을 요약 글과 상품별 한 줄 이유로 나눈다. "[[ID]] 이유" 줄은 카드의 이유가 되고, 나머지 줄이 요약 글이 된다.
     * 문장 안에 섞인 [[ID]] 도 상품으로 인정하고 표시만 지운다
     */
    fun extract(text: String, known: Set<String>): Mentioned {
        val notes = linkedMapOf<String, String>()
        val rest = mutableListOf<String>()
        for (line in text.lines()) {
            val m = ITEM_LINE.matchEntire(line)
            if (m != null && m.groupValues[1] in known) notes.putIfAbsent(m.groupValues[1], clean(m.groupValues[2]))
            else rest += line
        }
        val body = rest.joinToString("\n")
        val inline = MARK.findAll(body).map { it.groupValues[1] }.filter { it in known }
        val ids = (notes.keys.asSequence() + inline).distinct().take(AssistantPolicy.MAX_PRODUCTS).toList()
        val cleaned = clean(body).replace(Regex("""\n{3,}"""), "\n\n").trim()
        return Mentioned(cleaned, ids, notes.filterKeys { it in ids }.filterValues { it.isNotBlank() })
    }

    private fun clean(text: String) =
        text.replace(MARK, "").replace(Regex("""[ \t]{2,}"""), " ").replace(Regex(""" +([.,!?)])"""), "$1").trim()
}

/** @param notes 상품 ID → 카드에 붙일 한 줄 이유 */
class Mentioned(val text: String, val productIds: List<String>, val notes: Map<String, String> = emptyMap())

/**
 * 추천 상품 하나의 설명: 카드에 늘 보이는 한 줄 이유 + 카드를 펼치면 보이는 장점(최대 3) · 아쉬운 점 · 이 순위인 까닭.
 * 상품 하나를 자세히 볼 때는 스타일 태그도 붙는다.
 * 대화 기록의 notes 에 한 줄 문자열로 담는다 ("이유 ¦ +장점 ¦ +장점 ¦ -아쉬운 점 ¦ #순위 까닭 ¦ @스타일")
 */
data class PickNote(
    val reason: String,
    val pros: List<String> = emptyList(),
    val con: String? = null,
    val rankWhy: String? = null,
    val tags: List<String> = emptyList(),
) {
    fun encode(): String =
        buildList {
            add(clean(reason, MAX_REASON_CHARS))
            pros.map(::clean).filter { it.isNotEmpty() }.take(MAX_PROS).forEach { add("+$it") }
            con?.let(::clean)?.takeIf { it.isNotEmpty() }?.let { add("-$it") }
            rankWhy?.let(::clean)?.takeIf { it.isNotEmpty() }?.let { add("#$it") }
            tags.map(::clean).filter { it.isNotEmpty() }.distinct().take(MAX_TAGS).forEach { add("@$it") }
        }.joinToString(SEP)

    fun isEmpty(): Boolean = encode().replace(SEP, "").isBlank()

    companion object {
        const val SEP = " ¦ "
        const val MAX_PROS = 4
        const val MAX_TAGS = 4
        private const val MAX_CHARS = 80
        /** 한 줄 이유: SPiKE 의 추천 이유(규칙 문장 + 근거 + 상품 구절)가 들어가므로 더 길게 */
        private const val MAX_REASON_CHARS = 240

        private fun clean(text: String, max: Int = MAX_CHARS) = text.replace("¦", " ").replace(Regex("""\s+"""), " ").trim().take(max)
    }
}

/** 되묻기 선택지: 빈 것·긴 것은 빼고 최대 4개 */
object Choices {
    const val MAX = 4
    const val MAX_CHARS = 24

    fun of(raw: List<String>): List<String> =
        raw.map { it.trim() }.filter { it.isNotEmpty() && it.length <= MAX_CHARS }.distinct().take(MAX)
}
