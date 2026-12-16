package dev.havlicek.studyguide.eval

import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.study.QuoteLocator
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Advisory only. The app's routing defaults are not changed.
 *
 * FREE stays on gpt-6-luna for a job unless luna is worse than terra by more than:
 * 2 percentage points of OCR CER, 10 percentage points of mustCover or grounding,
 * 0.5 judge points, or 0.15 of grading absolute difference.
 * PRO stays on gpt-6.1-terra unless luna is inside that tolerance on every measured metric
 * and its answer cost per case is lower. Judge cost is the same model for both, so it is not
 * part of "cheaper".
 */
object RoutingAdvice {
    const val CER_GAP = 0.02
    const val COVER_GAP = 0.10
    const val GROUNDING_GAP = 0.10
    const val JUDGE_GAP = 0.5
    const val GRADE_GAP = 0.15

    fun recommend(cases: List<CaseRow>, models: List<String> = listOf(LlmDefaults.LUNA, LlmDefaults.TERRA)): List<RoutingRow> {
        val luna = LlmDefaults.LUNA
        val terra = LlmDefaults.TERRA
        return EvalJob.entries.map { job ->
            if (luna !in models || terra !in models) {
                return@map RoutingRow(
                    job,
                    luna,
                    terra,
                    0,
                    "Needs both $luna and $terra in EVAL_MODELS. Keep the defaults.",
                )
            }
            val left = Aggregates.comparison(cases, luna, job, models)
            val right = Aggregates.comparison(cases, terra, job, models)
            val pairedN = left.n
            if (pairedN == 0 || right.n == 0) {
                return@map RoutingRow(job, luna, terra, pairedN, "No paired cases for both models. Keep the defaults.")
            }
            val gaps = gaps(job, left, right)
            if (gaps.isEmpty()) {
                return@map RoutingRow(job, luna, terra, pairedN, "No comparable metric for this job. Keep the defaults.")
            }
            val worse = gaps.filter { it.worse }
            val free = if (worse.isEmpty()) luna else terra
            val freeWhy = if (worse.isEmpty()) {
                "$luna is inside the tolerance"
            } else {
                "$luna is worse on ${worse.joinToString(", ") { it.name }}"
            }
            val within = gaps.none { it.worse }
            val cheaper = left.costPerCase != null && right.costPerCase != null && left.costPerCase < right.costPerCase
            val pro = if (within && cheaper) luna else terra
            val proWhy = when {
                !within -> "$terra stays: $luna is outside the tolerance"
                !cheaper -> "$terra stays: $luna is not cheaper per case"
                else -> "$luna is inside the tolerance and cheaper per case"
            }
            RoutingRow(job, free, pro, pairedN, "FREE: $freeWhy. PRO: $proWhy. N paired=$pairedN.")
        }
    }

    private fun gaps(job: EvalJob, luna: JobAggregate, terra: JobAggregate): List<Gap> = when (job) {
        EvalJob.OCR -> listOf(Gap("CER", lowerIsWorse(luna.cer, terra.cer, CER_GAP)))
        EvalJob.GENERATE -> listOf(
            Gap("mustCover", higherIsWorse(luna.mustCover, terra.mustCover, COVER_GAP)),
            Gap("grounding", higherIsWorse(luna.grounding, terra.grounding, GROUNDING_GAP)),
            Gap("judge", higherIsWorse(luna.judgeMean, terra.judgeMean, JUDGE_GAP)),
        )
        EvalJob.GRADE -> listOf(Gap("grade |diff|", lowerIsWorse(luna.gradeAbsDiff, terra.gradeAbsDiff, GRADE_GAP)))
        EvalJob.ASK -> listOf(
            Gap("Ask grounded", higherIsWorse(luna.askGrounded, terra.askGrounded, GROUNDING_GAP)),
            Gap("supported", higherIsWorse(luna.askSupported, terra.askSupported, COVER_GAP)),
        )
    }.filter { it.applicable }

    /** True when luna is worse. Null metrics are not applicable. */
    private fun lowerIsWorse(luna: Double?, terra: Double?, gap: Double): Boolean? {
        if (luna == null || terra == null) return null
        return luna - terra > gap
    }

    private fun higherIsWorse(luna: Double?, terra: Double?, gap: Double): Boolean? {
        if (luna == null || terra == null) return null
        return terra - luna > gap
    }

    private data class Gap(val name: String, val worse: Boolean, val applicable: Boolean) {
        constructor(name: String, worse: Boolean?) : this(name, worse == true, worse != null)
    }
}

object Aggregates {
    /**
     * Case ids where every model in [models] has an OK row for [job].
     * Routing and the metric columns use this set. A model that stopped early does not pull the other model's extra cases into the comparison.
     */
    fun pairedIds(cases: List<CaseRow>, models: List<String>, job: EvalJob): Set<String> {
        if (models.isEmpty()) return emptySet()
        return models.map { model -> okCaseIds(cases, model, job) }.reduce { left, right -> left.intersect(right) }
    }

    /** Metric columns are the paired rows. [JobAggregate.nAll] and [JobAggregate.costAll] keep every finished row. */
    fun comparison(cases: List<CaseRow>, model: String, job: EvalJob, models: List<String>): JobAggregate {
        val ids = pairedIds(cases, models, job)
        return aggregate(model, job, okRows(cases, model, job, ids), okRows(cases, model, job, null))
    }

    fun table(cases: List<CaseRow>, models: List<String>, jobs: List<EvalJob>): List<JobAggregate> =
        models.flatMap { model -> jobs.map { job -> comparison(cases, model, job, models) } }

    private fun okCaseIds(cases: List<CaseRow>, model: String, job: EvalJob): Set<String> =
        cases.filter { it.model == model }
            .filter { row -> row.jobs.any { it.job == job && it.status == EvalStatus.OK } }
            .map { it.caseId }
            .toSet()

    private fun okRows(cases: List<CaseRow>, model: String, job: EvalJob, ids: Set<String>?): List<JobRow> =
        cases.filter { it.model == model && (ids == null || it.caseId in ids) }
            .mapNotNull { row -> row.jobs.find { it.job == job && it.status == EvalStatus.OK } }

    private fun aggregate(model: String, job: EvalJob, paired: List<JobRow>, all: List<JobRow>): JobAggregate {
        val cost = paired.map { it.costUsd }.moneySum()
        val n = paired.size
        return JobAggregate(
            model = model,
            job = job,
            n = n,
            nAll = all.size,
            cer = TextMetrics.mean(paired.mapNotNull { it.cer }),
            wer = TextMetrics.mean(paired.mapNotNull { it.wer }),
            mustCover = TextMetrics.mean(paired.mapNotNull { it.mustCover }),
            grounding = TextMetrics.mean(paired.mapNotNull { it.grounding }),
            judgeMean = TextMetrics.mean(paired.mapNotNull { it.judgeMean }),
            judgeCorrect = TextMetrics.mean(paired.mapNotNull { it.judgeCorrect }),
            judgeUnambiguous = TextMetrics.mean(paired.mapNotNull { it.judgeUnambiguous }),
            judgeGrounded = TextMetrics.mean(paired.mapNotNull { it.judgeGrounded }),
            judgeDistractors = TextMetrics.mean(paired.mapNotNull { it.judgeDistractors }),
            judgeLanguage = TextMetrics.mean(paired.mapNotNull { it.judgeLanguage }),
            gradeAbsDiff = TextMetrics.mean(paired.mapNotNull { it.gradeAbsDiff }),
            verdictMatch = TextMetrics.mean(paired.mapNotNull { it.verdictMatch }),
            askGrounded = TextMetrics.mean(paired.mapNotNull { it.askGrounded }),
            askLanguageOk = TextMetrics.mean(paired.mapNotNull { it.askLanguageOk }),
            askSupported = TextMetrics.mean(paired.mapNotNull { it.askSupported }),
            latencyP50 = TextMetrics.percentile(paired.flatMap { it.latencyMs }, 0.50),
            latencyP95 = TextMetrics.percentile(paired.flatMap { it.latencyMs }, 0.95),
            inputTokens = paired.sumOf { it.inputTokens.toLong() },
            outputTokens = paired.sumOf { it.outputTokens.toLong() },
            costUsd = cost,
            costAll = all.map { it.costUsd }.moneySum(),
            judgeCostUsd = paired.map { it.judgeCostUsd }.moneySum(),
            costPerCase = if (n == 0) null else cost.divide(BigDecimal(n), 6, RoundingMode.HALF_UP),
        )
    }
}

/** Share of quotes [QuoteLocator] still finds. Dropped quotes count in the denominator and not the numerator. */
object GroundingRate {
    fun of(quotes: List<String>, dropped: Int, reference: String): Double? {
        if (quotes.isEmpty() && dropped == 0) return null
        val hits = quotes.count { quote -> QuoteLocator.locate(reference, quote) != null }
        val total = quotes.size + dropped
        if (total == 0) return null
        return hits.toDouble() / total
    }
}
