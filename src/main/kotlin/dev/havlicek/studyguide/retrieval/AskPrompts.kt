package dev.havlicek.studyguide.retrieval

import org.springframework.ai.chat.prompt.PromptTemplate
import org.springframework.core.io.ClassPathResource

/** English templates. Excerpts and the question are substituted as data, inside fences. */
object AskPrompts {
    private val system = read("prompts/ask/system.st")
    private val ask = read("prompts/ask/ask.st")
    private val fallbackSystem = read("prompts/ask/fallback-system.st")
    private val fallback = read("prompts/ask/fallback.st")

    fun system(outputLanguage: String): String = render(system, mapOf("outputLanguage" to outputLanguage))

    fun ask(question: String, outputLanguage: String, excerpts: String): String = render(
        ask,
        mapOf(
            "question" to question,
            "outputLanguage" to outputLanguage,
            "excerpts" to excerpts,
        ),
    )

    fun fallbackSystem(): String = fallbackSystem

    fun fallback(question: String, outputLanguage: String): String = render(
        fallback,
        mapOf("question" to question, "outputLanguage" to outputLanguage),
    )

    /** Numbered fences. The number is the citation order. The text inside the fence is data. */
    fun excerpts(chunks: List<RetrievedChunk>): String =
        chunks.mapIndexed { index, chunk ->
            "[${index + 1}]\n```note\n${chunk.quote}\n```"
        }.joinToString("\n\n")

    private fun render(template: String, params: Map<String, Any>): String = PromptTemplate(template).render(params)

    private fun read(path: String): String =
        ClassPathResource(path).inputStream.bufferedReader().use { it.readText() }.trim()
}
