package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode

/** The body must match the question type. A finished attempt is rejected by the service, not here. */
object AnswerChecks {
    const val MAX_TEXT = 4_000

    fun parse(question: StoredQuestion, body: AnswerRequest): AnswerBody {
        val index = body.selectedOptionIndex
        val value = body.value
        val text = body.text?.trim()?.takeIf { it.isNotEmpty() }
        return when (question.type) {
            QuestionTypes.MCQ -> {
                if (value != null || text != null || index == null) fail("MCQ answers use selectedOptionIndex only")
                if (question.options.isEmpty() || index !in question.options.indices) {
                    fail("selectedOptionIndex must be from 0 to ${question.options.lastIndex.coerceAtLeast(0)}")
                }
                AnswerBody(selectedOptionIndex = index)
            }
            QuestionTypes.TRUE_FALSE -> {
                if (index != null || text != null || value == null) fail("True/false answers use value only")
                AnswerBody(value = value)
            }
            QuestionTypes.SHORT_ANSWER -> {
                if (index != null || value != null || text == null) fail("Short answers use text only")
                if (text.length > MAX_TEXT) fail("Answer text must be at most $MAX_TEXT characters")
                AnswerBody(text = text)
            }
            else -> fail("This question cannot be answered")
        }
    }

    private fun fail(detail: String): Nothing = throw ApiException(ErrorCode.UNPROCESSABLE, detail)
}
