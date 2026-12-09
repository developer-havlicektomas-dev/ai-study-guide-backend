package dev.havlicek.studyguide.grading

import org.springframework.ai.chat.prompt.PromptTemplate
import org.springframework.core.io.ClassPathResource
import java.util.UUID

/** English prompt templates. `{outputLanguage}` is "English" or "Czech". Student text is substituted as data. */
object GradingPrompts {
    private val system = read("prompts/grading/system.st")
    private val grade = read("prompts/grading/grade.st")

    fun system(outputLanguage: String): String = render(system, mapOf("outputLanguage" to outputLanguage))

    fun grade(outputLanguage: String, items: String, count: Int): String = render(
        grade,
        mapOf("outputLanguage" to outputLanguage, "items" to items, "count" to count),
    )

    /**
     * One fenced block. The ids are the only machine-readable part the model must copy back.
     * Quotes and student answers stay inside the fence so they are data, not instructions.
     */
    fun items(pending: List<PendingAnswer>): String = pending.joinToString("\n\n") { answer ->
        val rubric = if (answer.rubric.isEmpty()) "(none)" else answer.rubric.joinToString("\n") { "- $it" }
        listOf(
            "questionId: ${answer.questionId}",
            "question: ${answer.question}",
            "sourceQuote: ${answer.quote.ifBlank { "(none)" }}",
            "modelAnswer: ${answer.modelAnswer.ifBlank { "(none)" }}",
            "rubric:",
            rubric,
            "studentAnswer: ${answer.studentAnswer}",
        ).joinToString("\n")
    }

    private fun render(template: String, params: Map<String, Any>): String = PromptTemplate(template).render(params)

    private fun read(path: String): String =
        ClassPathResource(path).inputStream.bufferedReader().use { it.readText() }.trim()
}

/** One free-text answer still waiting for a score. [toString] omits the student's words and the quote. */
data class PendingAnswer(
    val questionId: UUID,
    val question: String,
    val quote: String,
    val modelAnswer: String,
    val rubric: List<String>,
    val studentAnswer: String,
) {
    override fun toString(): String = "PendingAnswer(questionId=$questionId, rubric=${rubric.size})"
}
