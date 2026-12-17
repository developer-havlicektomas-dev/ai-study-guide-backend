package dev.havlicek.studyguide.llm

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ApiMessages
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.plans.PlanCatalog
import dev.havlicek.studyguide.plans.PlanProperties
import dev.havlicek.studyguide.usage.LlmUsageStore
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Checked by [LlmGateway] before every model call, in this order:
 * kill switch → global UTC-day cap → the caller's UTC-month cap → dev/eval budget (DEV and EVAL processes only).
 * Caps answer 429. The kill switch and the dev/eval budget answer 503. Each one is its own [ErrorCode].
 * The monthly cap is `studyguide.plans.*.monthly-usd` (month-to-date rows in `llm_usage`).
 * The check looks at spend so far, so one in-flight call can overshoot by at most its own price.
 */
@Component
class LlmGuard(
    private val store: LlmUsageStore,
    private val props: LlmProperties,
    private val clock: Clock,
    private val plans: PlanCatalog = PlanCatalog(PlanProperties()),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun check(userId: UUID, plan: Plan, acceptLanguage: String? = null, preferredLanguage: String? = null) {
        if (!props.enabled) {
            throw refusal(ErrorCode.LLM_DISABLED, "LLM features are switched off by the operator", mapOf(), retryAfterSeconds = 300)
        }
        val day = dayWindow()
        val global = store.globalCostUsd(day.start, day.end)
        if (global.reached(props.caps.globalDailyUsd)) {
            log.warn("Global daily LLM spend cap of {} USD reached (used {})", props.caps.globalDailyUsd, global)
            throw refusal(
                ErrorCode.GLOBAL_DAILY_CAP_REACHED,
                "Today's LLM spend cap is reached",
                mapOf("usedUsd" to global, "limitUsd" to props.caps.globalDailyUsd.money(), "resetsAt" to day.end),
                retryAfter(day.end),
            )
        }
        val month = monthWindow()
        val used = store.userCostUsd(userId, month.start, month.end)
        val monthly = plans.limits(plan).monthlyUsd.money()
        if (used.reached(monthly)) {
            throw refusal(
                ErrorCode.MONTHLY_CAP_REACHED,
                ApiMessages.of(
                    "MONTHLY_CAP_REACHED",
                    acceptLanguage,
                    preferredLanguage,
                    mapOf(
                        "plan" to plan.name,
                        "limit" to monthly.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                        "resetAt" to month.end.toString(),
                    ),
                ),
                mapOf(
                    "plan" to plan.name,
                    "usedUsd" to used,
                    "limitUsd" to monthly,
                    "resetsAt" to month.end,
                    "limit" to monthly,
                    "used" to used,
                    "resetAt" to month.end,
                ),
                retryAfter(month.end),
            )
        }
        if (props.environment == LlmEnvironment.DEV || props.environment == LlmEnvironment.EVAL) {
            val spent = store.devEvalCostUsd()
            if (spent.reached(props.caps.devRefuseAtUsd)) {
                log.warn(devBudgetMessage(spent))
                throw refusal(
                    ErrorCode.DEV_BUDGET_REACHED,
                    "The dev/eval LLM budget is reached; calls are paused until the budget is raised",
                    mapOf(
                        "spentUsd" to spent,
                        "refuseAtUsd" to props.caps.devRefuseAtUsd.money(),
                        "budgetUsd" to props.caps.devBudgetUsd.money(),
                    ),
                )
            }
        }
    }

    /**
     * Null when this process may still call the model. Live and eval tests abort with this text instead of spending.
     * PROD does not consult the dev/eval ceiling.
     */
    fun devBudgetStopMessage(): String? {
        if (props.environment != LlmEnvironment.DEV && props.environment != LlmEnvironment.EVAL) return null
        val spent = store.devEvalCostUsd()
        if (!spent.reached(props.caps.devRefuseAtUsd)) return null
        return devBudgetMessage(spent)
    }

    private fun devBudgetMessage(spent: BigDecimal): String =
        "dev budget guard says stop: DEV+EVAL spend $spent USD has reached the refuse-at threshold " +
            "${props.caps.devRefuseAtUsd.money()} USD (budget ${props.caps.devBudgetUsd.money()} USD)"

    private fun refusal(code: ErrorCode, detail: String, properties: Map<String, Any?>, retryAfterSeconds: Long? = null): ApiException =
        ApiException(
            code, detail, properties,
            headers = retryAfterSeconds?.let { mapOf(HttpHeaders.RETRY_AFTER to it.toString()) } ?: emptyMap(),
        )

    private fun dayWindow(): Window {
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val start = today.atStartOfDay().toInstant(ZoneOffset.UTC)
        return Window(start, today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC))
    }

    private fun monthWindow(): Window {
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val start = today.withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val end = today.withDayOfMonth(1).plusMonths(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        return Window(start, end)
    }

    private fun retryAfter(until: Instant): Long = Duration.between(clock.instant(), until).seconds.coerceAtLeast(1)

    private fun BigDecimal.reached(limit: BigDecimal) = compareTo(limit) >= 0

    private fun BigDecimal.money() = setScale(6, RoundingMode.HALF_UP)

    private data class Window(val start: Instant, val end: Instant)
}
