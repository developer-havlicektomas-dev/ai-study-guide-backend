package dev.havlicek.studyguide.grading

import org.springframework.boot.context.properties.ConfigurationProperties
import java.math.BigDecimal

/** `studyguide.grading.*`. Verdicts are derived from the score in code, never from the model. */
@ConfigurationProperties("studyguide.grading")
data class GradingProperties(
    /** Score at or above this is CORRECT. */
    val correctAt: BigDecimal = BigDecimal("0.8"),
    /** Score at or above this, and below [correctAt], is PARTIALLY_CORRECT. */
    val partialAt: BigDecimal = BigDecimal("0.4"),
) {
    init {
        require(correctAt in BigDecimal.ZERO..BigDecimal.ONE) { "studyguide.grading.correct-at must be from 0 to 1" }
        require(partialAt in BigDecimal.ZERO..BigDecimal.ONE) { "studyguide.grading.partial-at must be from 0 to 1" }
        require(partialAt <= correctAt) { "studyguide.grading.partial-at must be <= correct-at" }
    }
}
