package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.study.StoredContent
import java.util.UUID

/** Quiz items, then test items. Flashcards are not questions. Each attempt gets its own question ids. */
object QuestionBank {
    fun from(content: StoredContent): List<StoredQuestion> {
        val out = ArrayList<StoredQuestion>()
        var number = 1
        for (item in content.quiz) {
            mcq(number, item.question, item.options, item.correctIndex, item.explanation, item.citation.quote)?.let {
                out += it
                number++
            }
        }
        for (item in content.test) {
            val built = when (item.type) {
                QuestionTypes.MCQ -> mcq(
                    number,
                    item.question,
                    item.options.orEmpty(),
                    item.correctIndex ?: -1,
                    item.explanation.orEmpty(),
                    item.citation.quote,
                )
                QuestionTypes.TRUE_FALSE -> {
                    val correct = item.correct
                    if (item.question.isBlank() || correct == null) null
                    else StoredQuestion(
                        id = UUID.randomUUID(),
                        number = number,
                        type = QuestionTypes.TRUE_FALSE,
                        question = item.question.trim(),
                        correct = correct,
                        explanation = item.explanation.orEmpty(),
                        quote = item.citation.quote,
                    )
                }
                QuestionTypes.SHORT_ANSWER -> {
                    val model = item.modelAnswer?.trim().orEmpty()
                    if (item.question.isBlank() || model.isEmpty()) null
                    else StoredQuestion(
                        id = UUID.randomUUID(),
                        number = number,
                        type = QuestionTypes.SHORT_ANSWER,
                        question = item.question.trim(),
                        modelAnswer = model,
                        rubric = item.rubric.orEmpty().map { it.trim() }.filter { it.isNotEmpty() },
                        quote = item.citation.quote,
                    )
                }
                else -> null
            }
            if (built != null) {
                out += built
                number++
            }
        }
        return out
    }

    private fun mcq(
        number: Int,
        question: String,
        options: List<String>,
        correctIndex: Int,
        explanation: String,
        quote: String,
    ): StoredQuestion? {
        val cleaned = options.map { it.trim() }
        if (question.isBlank() || cleaned.size < 2 || correctIndex !in cleaned.indices) return null
        return StoredQuestion(
            id = UUID.randomUUID(),
            number = number,
            type = QuestionTypes.MCQ,
            question = question.trim(),
            options = cleaned,
            correctIndex = correctIndex,
            explanation = explanation.trim(),
            quote = quote,
        )
    }
}
