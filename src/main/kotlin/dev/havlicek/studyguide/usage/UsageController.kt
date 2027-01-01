package dev.havlicek.studyguide.usage

import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.PlanCatalog
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaView
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class UsageWindow(
    val calls: Int,
    val inputTokens: Long,
    val cachedTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val costUsd: BigDecimal,
)

data class UsageResponse(
    val plan: Plan,
    val monthlyCapUsd: BigDecimal,
    val monthlyUsedUsd: BigDecimal,
    val monthlyResetsAt: Instant,
    val dailyResetsAt: Instant,
    val quotas: List<QuotaView>,
    val month: UsageWindow,
    val today: UsageWindow,
)

@RestController
@RequestMapping("/api/v1")
class UsageController(
    private val store: LlmUsageStore,
    private val catalog: PlanCatalog,
    private val guard: PlanGuard,
    private val clock: Clock,
) {
    /** Plan, daily slots, pages today, and month-to-date USD against the plan cap. Resets are UTC. */
    @GetMapping("/usage")
    fun usage(caller: CurrentCaller, request: HttpServletRequest): UsageResponse {
        val plan = guard.resolve(caller.userId, request)
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val dayStart = today.atStartOfDay().toInstant(ZoneOffset.UTC)
        val dayEnd = today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val monthStart = today.withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val monthEnd = today.withDayOfMonth(1).plusMonths(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val month = store.summary(caller.userId, monthStart, monthEnd).toWindow()
        return UsageResponse(
            plan = plan,
            monthlyCapUsd = catalog.limits(plan).monthlyUsd.setScale(2, RoundingMode.HALF_UP),
            monthlyUsedUsd = month.costUsd,
            monthlyResetsAt = monthEnd,
            dailyResetsAt = dayEnd,
            quotas = guard.quotaView(caller.userId, plan, today),
            month = month,
            today = store.summary(caller.userId, dayStart, dayEnd).toWindow(),
        )
    }

    private fun UsageSummary.toWindow() = UsageWindow(calls, inputTokens, cachedTokens, outputTokens, reasoningTokens, costUsd)
}
