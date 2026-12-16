package dev.havlicek.studyguide.eval

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Path

enum class EvalJob { OCR, GENERATE, GRADE, ASK }

enum class EvalStatus { OK, ERROR, SKIPPED_BUDGET, NA }

/** One free-text item from case.yaml. The score is what the grader should agree with. */
data class FreeTextCase(
    val question: String,
    val answer: String,
    val expectedScore: Double?,
)

sealed interface CaseInput {
    data class Images(val files: List<Path>) : CaseInput
    data class Pdf(val file: Path) : CaseInput
    data class Pasted(val text: String) : CaseInput
}

/**
 * One folder under EVAL_SAMPLES_DIR. [error] is set when the folder could not be read.
 * The run records that as an error row and continues. Note text stays on this object and is
 * never copied into [summary][EvalReports.write].
 */
data class LoadedCase(
    val id: String,
    val language: String? = null,
    val kind: String? = null,
    val subject: String? = null,
    val level: String? = null,
    val notes: String? = null,
    val expectedText: String? = null,
    val mustCover: List<String> = emptyList(),
    val freeText: List<FreeTextCase> = emptyList(),
    val askQuestions: List<String> = emptyList(),
    val input: CaseInput? = null,
    val error: String? = null,
) {
    /** Ask questions from the file, or the free-text questions when the file does not list its own. */
    fun questionsForAsk(): List<String> =
        askQuestions.ifEmpty { freeText.map { it.question }.filter { it.isNotBlank() } }
}

data class JobRow(
    val job: EvalJob,
    val status: EvalStatus,
    val cer: Double? = null,
    val wer: Double? = null,
    val mustCover: Double? = null,
    val mustCoverMethod: String? = null,
    val grounding: Double? = null,
    val judgeMean: Double? = null,
    val judgeCorrect: Double? = null,
    val judgeUnambiguous: Double? = null,
    val judgeGrounded: Double? = null,
    val judgeDistractors: Double? = null,
    val judgeLanguage: Double? = null,
    val gradeAbsDiff: Double? = null,
    val verdictMatch: Double? = null,
    /** Numbers only. Question and answer text are never stored here. */
    val grades: List<GradeAnswer> = emptyList(),
    val askGrounded: Double? = null,
    val askLanguageOk: Double? = null,
    val askSupported: Double? = null,
    val latencyMs: List<Int> = emptyList(),
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val costUsd: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
    val judgeCostUsd: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
    /** Detailed report only. Summary rendering never reads this. */
    val error: String? = null,
    /** Detailed report only. May be a short model snippet. Summary rendering never reads this. */
    val snippet: String? = null,
)

data class CaseRow(
    val caseId: String,
    val language: String?,
    val kind: String?,
    val model: String?,
    val status: EvalStatus,
    val jobs: List<JobRow> = emptyList(),
    /** Detailed report only. */
    val error: String? = null,
)

/** One free-text grade. Scores and verdict names only, so a summary can print it. */
data class GradeAnswer(
    val index: Int,
    val expectedScore: BigDecimal?,
    val score: BigDecimal?,
    val expectedVerdict: String?,
    val verdict: String?,
)

data class RoutingRow(
    val job: EvalJob,
    val freeModel: String,
    val proModel: String,
    val pairedN: Int,
    val reason: String,
)

data class EvalRun(
    val startedAt: String,
    val gitSha: String,
    val models: List<String>,
    val judgeModel: String,
    val capUsd: BigDecimal,
    val spentUsd: BigDecimal,
    val stopped: Boolean,
    val jobs: List<EvalJob>,
    val cases: List<CaseRow>,
    val routing: List<RoutingRow>,
)

data class JobAggregate(
    val model: String,
    val job: EvalJob,
    /** Cases where every configured model has an OK row for this job. */
    val n: Int,
    /** Every OK row for this model and job, including cases another model did not finish. */
    val nAll: Int,
    val cer: Double?,
    val wer: Double?,
    val mustCover: Double?,
    val grounding: Double?,
    val judgeMean: Double?,
    val judgeCorrect: Double?,
    val judgeUnambiguous: Double?,
    val judgeGrounded: Double?,
    val judgeDistractors: Double?,
    val judgeLanguage: Double?,
    val gradeAbsDiff: Double?,
    val verdictMatch: Double?,
    val askGrounded: Double?,
    val askLanguageOk: Double?,
    val askSupported: Double?,
    val latencyP50: Int?,
    val latencyP95: Int?,
    val inputTokens: Long,
    val outputTokens: Long,
    /** Answer cost of the paired rows. */
    val costUsd: BigDecimal,
    /** Answer cost of every OK row, including unpaired cases. */
    val costAll: BigDecimal,
    val judgeCostUsd: BigDecimal,
    val costPerCase: BigDecimal?,
)

fun BigDecimal.money(): String = setScale(6, RoundingMode.HALF_UP).toPlainString()

/** Grading scores are on a 0–1 scale with four decimal places, matching [dev.havlicek.studyguide.grading.Verdicts]. */
fun BigDecimal.points(): String = setScale(4, RoundingMode.HALF_UP).toPlainString()

fun List<BigDecimal>.moneySum(): BigDecimal =
    fold(BigDecimal.ZERO) { acc, value -> acc.add(value) }.setScale(6, RoundingMode.HALF_UP)
