package dev.havlicek.studyguide.study

import org.springframework.ai.chat.prompt.PromptTemplate
import org.springframework.core.io.ClassPathResource

/** English prompt templates. `{outputLanguage}` is "English" or "Czech". Note text is substituted as data. */
object StudyPrompts {
    private val system = read("prompts/study/system.st")
    private val generate = read("prompts/study/generate.st")
    private val fallback = read("prompts/study/fallback.st")
    private val fallbackSystem = read("prompts/study/fallback-system.st")

    fun system(outputLanguage: String): String = render(system, mapOf("outputLanguage" to outputLanguage))

    fun generate(
        title: String,
        outputLanguage: String,
        part: String,
        tasks: String,
        difficulty: String,
        chunks: String,
    ): String = render(
        generate,
        mapOf(
            "title" to title,
            "outputLanguage" to outputLanguage,
            "part" to part,
            "tasks" to tasks,
            "difficulty" to difficulty,
            "chunks" to chunks,
        ),
    )

    fun fallback(reason: String, title: String, outputLanguage: String, note: String): String = render(
        fallback,
        mapOf(
            "reason" to reason,
            "title" to title,
            "outputLanguage" to outputLanguage,
            "note" to note,
        ),
    )

    fun fallbackSystem(): String = fallbackSystem

    fun tasks(wantExplanation: Boolean, quizCount: Int, difficulty: String, partOfMany: Boolean): String {
        val lines = mutableListOf<String>()
        if (wantExplanation) {
            val scope = if (partOfMany) ", only this part" else ""
            lines += "- overview: a clear explanation of this material for a student (max 180 words$scope)."
            lines += "- keyConcepts: the 5 most important terms with definitions, each with chunkId and a verbatim quote. Return fewer when the note has fewer than 5."
        } else {
            lines += "- overview: empty string. keyConcepts: empty list."
        }
        if (quizCount > 0) lines += "- quiz: exactly $quizCount multiple-choice questions at difficulty $difficulty."
        else lines += "- quiz: empty list."
        return lines.joinToString("\n")
    }

    private fun render(template: String, params: Map<String, Any>): String = PromptTemplate(template).render(params)

    private fun read(path: String): String =
        ClassPathResource(path).inputStream.bufferedReader().use { it.readText() }.trim()
}
