package dev.havlicek.studyguide.usage

import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.LlmProperties
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.PlanResolver
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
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
    val month: UsageWindow,
    val today: UsageWindow,
)

@RestController
@RequestMapping("/api/v1")
class UsageController(
    private val store: LlmUsageStore,
    private val props: LlmProperties,
    private val plans: PlanResolver,
    private val clock: Clock,
) {
    /** The caller's UTC month-to-date and UTC today, plus the plan cap those calls are checked against. */
    @GetMapping("/usage")
    fun usage(caller: CurrentCaller, request: HttpServletRequest): UsageResponse {
        val plan = plans.resolve(request)
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val dayStart = today.atStartOfDay().toInstant(ZoneOffset.UTC)
        val dayEnd = today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val monthStart = today.withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        val monthEnd = today.withDayOfMonth(1).plusMonths(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        return UsageResponse(
            plan = plan,
            monthlyCapUsd = props.caps.monthly(plan).setScale(2, RoundingMode.HALF_UP),
            month = store.summary(caller.userId, monthStart, monthEnd).toWindow(),
            today = store.summary(caller.userId, dayStart, dayEnd).toWindow(),
        )
    }

    private fun UsageSummary.toWindow() = UsageWindow(calls, inputTokens, cachedTokens, outputTokens, reasoningTokens, costUsd)
}
