package dev.havlicek.studyguide.grading

import com.fasterxml.jackson.annotation.JsonInclude
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

enum class AttemptStatus { IN_PROGRESS, GRADING, GRADED, FAILED }

enum class Verdict { CORRECT, PARTIALLY_CORRECT, INCORRECT }

enum class GradedBy { DETERMINISTIC, LLM }

object QuestionTypes {
    const val MCQ = "MCQ"
    const val TRUE_FALSE = "TRUE_FALSE"
    const val SHORT_ANSWER = "SHORT_ANSWER"
}

/**
 * One question frozen when the attempt starts. The answer key lives here and is not returned
 * until the attempt is GRADED. [toString] is the id and the type: the stem and the quote stay out of logs.
 */
data class StoredQuestion(
    val id: UUID,
    val number: Int,
    val type: String,
    val question: String,
    val options: List<String> = emptyList(),
    val correctIndex: Int = -1,
    val correct: Boolean = false,
    val explanation: String = "",
    val modelAnswer: String = "",
    val rubric: List<String> = emptyList(),
    val quote: String = "",
) {
    override fun toString(): String = "StoredQuestion(id=$id, number=$number, type=$type)"
}

/** Wrapper so the `questions` column is one JSON object the mapper can read back. */
data class QuestionSnapshot(val questions: List<StoredQuestion>)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AnswerBody(
    val selectedOptionIndex: Int? = null,
    val value: Boolean? = null,
    val text: String? = null,
)

/** `feedback` column: the sentence plus the rubric points the student missed. */
data class FeedbackDoc(
    val text: String = "",
    val missingPoints: List<String> = emptyList(),
)

data class StoredAnswer(
    val questionId: UUID,
    val response: AnswerBody?,
    val score: BigDecimal?,
    val verdict: Verdict?,
    val feedback: String?,
    val missingPoints: List<String>,
    val gradedBy: GradedBy?,
)

data class AttemptRecord(
    val id: UUID,
    val userId: UUID,
    val studySetId: UUID,
    val status: AttemptStatus,
    val score: BigDecimal?,
    val maxScore: BigDecimal,
    val questions: List<StoredQuestion>,
    val answers: List<StoredAnswer>,
    val jobId: UUID?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val gradedAt: Instant?,
    val idempotencyKey: String?,
) {
    override fun toString(): String = "AttemptRecord(id=$id, status=$status, questions=${questions.size})"
}

/**
 * Strict JSON the GRADE call must return. No default parameters and no nullable fields, so OpenAI
 * strict mode lists every property in `required`. [toString] keeps feedback out of logs.
 */
data class GradeDraft(
    val answers: List<GradeDraftAnswer>,
) {
    override fun toString(): String = "GradeDraft(answers=${answers.size})"
}

data class GradeDraftAnswer(
    val questionId: String,
    val score: Double,
    val feedback: String,
    val missingPoints: List<String>,
) {
    override fun toString(): String = "GradeDraftAnswer(questionId=$questionId, score=$score, missing=${missingPoints.size})"
}

data class AnswerRequest(
    val selectedOptionIndex: Int? = null,
    val value: Boolean? = null,
    val text: String? = null,
) {
    override fun toString(): String =
        "AnswerRequest(selectedOptionIndex=$selectedOptionIndex, value=$value, textChars=${text?.length ?: 0})"
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class QuestionPrompt(
    val id: UUID,
    val number: Int,
    val type: String,
    val question: String,
    val options: List<String>? = null,
)

data class StartedAttempt(
    val attemptId: UUID,
    val questions: List<QuestionPrompt>,
)

data class SavedAnswer(
    val questionId: UUID,
    val response: AnswerBody,
)

data class QueuedGrade(
    val attemptId: UUID,
    val jobId: UUID,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AttemptQuestionView(
    val id: UUID,
    val number: Int,
    val type: String,
    val question: String,
    val options: List<String>? = null,
    val response: AnswerBody? = null,
    val correctIndex: Int? = null,
    val correct: Boolean? = null,
    val explanation: String? = null,
    val modelAnswer: String? = null,
    val rubric: List<String>? = null,
    val score: Double? = null,
    val verdict: String? = null,
    val feedback: String? = null,
    val missingPoints: List<String>? = null,
    val gradedBy: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AttemptView(
    val id: UUID,
    val studySetId: UUID,
    val status: String,
    val score: Double? = null,
    val maxScore: Double,
    val questions: List<AttemptQuestionView>,
    val startedAt: Instant,
    val finishedAt: Instant? = null,
    val gradedAt: Instant? = null,
    val jobId: UUID? = null,
)
