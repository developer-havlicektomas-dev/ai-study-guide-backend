package dev.havlicek.studyguide.llm

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/**
 * Stand-in for the OpenAI vision call. Integration tests import [FakeOcrConfig] and set
 * `studyguide.ocr.transport=fake` so the real client bean is not created. The gateway still
 * writes the `llm_usage` row from the token counts returned here.
 */
class FakeOcrTransport : OcrTransport {
    data class Seen(
        val model: String,
        val effort: String?,
        val detail: String,
        val mimeType: String,
        val byteCount: Int,
        val systemText: String,
        val userText: String,
        val safetyIdentifier: String,
        val maxOutputTokens: Int?,
    )

    private val lock = Any()
    private val seen = mutableListOf<Seen>()
    private var inFlight = 0
    var maxInFlight: Int = 0
        private set

    @Volatile var delayMillis: Long = 0
    @Volatile var failure: RuntimeException? = null

    /** Raw JSON, when set, is returned instead of [script]. Used to simulate a bad model body. */
    @Volatile var rawJson: String? = null

    /** Index is 1-based in call order. */
    @Volatile var script: (Int) -> OcrPageReading = { DEFAULT_READING }

    fun reset() {
        synchronized(lock) {
            seen.clear()
            inFlight = 0
            maxInFlight = 0
        }
        delayMillis = 0
        failure = null
        rawJson = null
        script = { DEFAULT_READING }
    }

    fun calls(): List<Seen> = synchronized(lock) { seen.toList() }

    override fun complete(spec: OcrCallSpec): OcrRaw {
        val index = synchronized(lock) {
            inFlight++
            if (inFlight > maxInFlight) maxInFlight = inFlight
            seen.size + 1
        }
        try {
            if (delayMillis > 0) Thread.sleep(delayMillis)
            synchronized(lock) {
                seen += Seen(
                    model = spec.model,
                    effort = spec.effort,
                    detail = spec.detail,
                    mimeType = spec.mimeType,
                    byteCount = spec.image.size,
                    systemText = spec.systemText,
                    userText = spec.userText,
                    safetyIdentifier = spec.safetyIdentifier,
                    maxOutputTokens = spec.maxOutputTokens,
                )
            }
            failure?.let { throw it }
            val body = rawJson ?: json(script(index))
            return OcrRaw(body, DEFAULT_USAGE)
        } finally {
            synchronized(lock) { inFlight-- }
        }
    }

    companion object {
        const val DEFAULT_TEXT = "transcribed page"
        val DEFAULT_READING = OcrPageReading(
            text = DEFAULT_TEXT,
            language = "en",
            legibility = "good",
            unreadable = emptyList(),
            subject = "notes",
        )
        val DEFAULT_USAGE = TokenUsage(inputTokens = 100, cachedTokens = 0, outputTokens = 40, reasoningTokens = 0)

        fun json(reading: OcrPageReading): String {
            val notes = reading.unreadable.joinToString(",") { "\"${escape(it)}\"" }
            return buildString {
                append("{\"text\":\"").append(escape(reading.text))
                append("\",\"language\":\"").append(escape(reading.language))
                append("\",\"legibility\":\"").append(escape(reading.legibility))
                append("\",\"unreadable\":[").append(notes)
                append("],\"subject\":\"").append(escape(reading.subject)).append("\"}")
            }
        }

        private fun escape(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}

@TestConfiguration
class FakeOcrConfig {
    @Bean
    fun ocrTransport(): FakeOcrTransport = FakeOcrTransport()
}
