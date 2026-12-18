package dev.havlicek.studyguide.eval

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Hard ceiling for one eval run. Answer calls and judge calls both count.
 *
 * Before a call, [approve] refuses when `spent + estimate` is strictly above the cap.
 * A call whose estimate lands exactly on the cap is allowed. After a refusal the cap is stopped
 * and every later call is [EvalStatus.SKIPPED_BUDGET]. Actual cost is added only for calls that ran.
 */
class SpendCap(
    val capUsd: BigDecimal,
) {
    var spent: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP)
        private set

    var stopped: Boolean = false
        private set

    fun approve(estimate: BigDecimal): Boolean {
        if (stopped) return false
        val next = spent.add(estimate)
        if (next.compareTo(capUsd) > 0) {
            stopped = true
            return false
        }
        return true
    }

    fun commit(actual: BigDecimal) {
        spent = spent.add(actual).setScale(6, RoundingMode.HALF_UP)
    }
}

/** One priced step in a scripted run. Tests use fixed estimates and fixed actuals. */
data class BudgetCall(
    val name: String,
    val estimate: BigDecimal,
    val actual: BigDecimal,
    val judge: Boolean = false,
)

data class BudgetCallResult(
    val name: String,
    val status: EvalStatus,
    val costUsd: BigDecimal,
    val judge: Boolean,
)

/**
 * Runs [calls] in order. The first call that does not fit, and every call after it, is skipped.
 * [invoke] is not called for a skipped step, so a refused call cannot spend.
 */
fun SpendCap.play(
    calls: List<BudgetCall>,
    invoke: (BudgetCall) -> BigDecimal = { it.actual },
): List<BudgetCallResult> {
    val results = ArrayList<BudgetCallResult>(calls.size)
    var skipping = false
    for (call in calls) {
        if (skipping || !approve(call.estimate)) {
            skipping = true
            results += BudgetCallResult(call.name, EvalStatus.SKIPPED_BUDGET, BigDecimal.ZERO.setScale(6), call.judge)
            continue
        }
        val actual = invoke(call)
        commit(actual)
        results += BudgetCallResult(call.name, EvalStatus.OK, actual.setScale(6, RoundingMode.HALF_UP), call.judge)
    }
    return results
}
