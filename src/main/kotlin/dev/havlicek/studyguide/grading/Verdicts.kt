package dev.havlicek.studyguide.grading

import java.math.BigDecimal
import java.math.RoundingMode

/** Score in, verdict out. The model never names the verdict. */
object Verdicts {
    val ZERO: BigDecimal = BigDecimal("0.0000")
    val ONE: BigDecimal = BigDecimal("1.0000")

    fun clamp(raw: Double): BigDecimal {
        if (raw.isNaN() || raw.isInfinite()) return ZERO
        val bounded = raw.coerceIn(0.0, 1.0)
        return BigDecimal(bounded.toString()).setScale(4, RoundingMode.HALF_UP)
    }

    fun of(score: BigDecimal, correctAt: BigDecimal, partialAt: BigDecimal): Verdict = when {
        score >= correctAt -> Verdict.CORRECT
        score >= partialAt -> Verdict.PARTIALLY_CORRECT
        else -> Verdict.INCORRECT
    }

    /** JSON numbers without a trail of zeros. 1.0000 becomes 1.0, 0.5000 becomes 0.5. */
    fun wire(score: BigDecimal): Double = score.stripTrailingZeros().toDouble()
}

/** Closed-form scores. An unanswered question is 0 and is not a model call. */
object Scores {
    fun mcq(selected: Int?, correctIndex: Int): BigDecimal =
        if (selected != null && correctIndex >= 0 && selected == correctIndex) Verdicts.ONE else Verdicts.ZERO

    fun trueFalse(selected: Boolean?, correct: Boolean): BigDecimal =
        if (selected != null && selected == correct) Verdicts.ONE else Verdicts.ZERO
}
