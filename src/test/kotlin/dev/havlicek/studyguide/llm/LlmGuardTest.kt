package dev.havlicek.studyguide.llm

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.usage.JobUsage
import dev.havlicek.studyguide.usage.LlmUsageStore
import dev.havlicek.studyguide.usage.NewLlmUsage
import dev.havlicek.studyguide.usage.UsageSummary
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.fail

class LlmGuardTest {
    private val user = UUID.randomUUID()
    private val clock = Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `checks run kill switch, then daily, then monthly, then dev budget`() {
        val store = ProbingStore(global = BigDecimal("9"), user = BigDecimal("9"), dev = BigDecimal("9"))
        val killed = guard(store, LlmProperties(enabled = false))
        assertEquals(ErrorCode.LLM_DISABLED, assertFailsWith<ApiException> { killed.check(user, Plan.FREE) }.code)
        assertEquals(emptyList(), store.calls)

        store.calls.clear()
        val daily = guard(store, LlmProperties())
        assertEquals(ErrorCode.GLOBAL_DAILY_CAP_REACHED, assertFailsWith<ApiException> { daily.check(user, Plan.FREE) }.code)
        assertEquals(listOf("global"), store.calls)

        store.calls.clear()
        store.global = BigDecimal.ZERO
        val monthly = guard(store, LlmProperties())
        val monthlyError = assertFailsWith<ApiException> { monthly.check(user, Plan.FREE) }
        assertEquals(ErrorCode.MONTHLY_CAP_REACHED, monthlyError.code)
        assertEquals(429, monthlyError.code.status.value())
        assertEquals(listOf("global", "user"), store.calls)

        store.calls.clear()
        store.user = BigDecimal.ZERO
        val dev = guard(store, LlmProperties())
        val devError = assertFailsWith<ApiException> { dev.check(user, Plan.FREE) }
        assertEquals(ErrorCode.DEV_BUDGET_REACHED, devError.code)
        assertEquals(503, devError.code.status.value())
        assertEquals(listOf("global", "user", "dev"), store.calls)
    }

    @Test
    fun `prod does not consult the dev budget`() {
        val store = ProbingStore(dev = BigDecimal("100"))
        guard(store, LlmProperties(environment = LlmEnvironment.PROD)).check(user, Plan.FREE)
        assertEquals(listOf("global", "user"), store.calls)
        assertNull(guard(store, LlmProperties(environment = LlmEnvironment.PROD)).devBudgetStopMessage())
    }

    @Test
    fun `dev budget refuses at 8 and still allows 7_999999`() {
        val store = ProbingStore()
        val guard = guard(store, LlmProperties())
        store.dev = BigDecimal("7.999999")
        guard.check(user, Plan.FREE)
        store.dev = BigDecimal("8.000000")
        val error = assertFailsWith<ApiException> { guard.check(user, Plan.FREE) }
        assertEquals(ErrorCode.DEV_BUDGET_REACHED, error.code)
        assertEquals(0, BigDecimal("8.000000").compareTo(error.properties.getValue("refuseAtUsd") as BigDecimal))
        assertEquals(0, BigDecimal("10.000000").compareTo(error.properties.getValue("budgetUsd") as BigDecimal))
        val message = guard.devBudgetStopMessage() ?: fail("expected a stop message")
        assertEquals(true, message.startsWith("dev budget guard says stop:"))
    }

    @Test
    fun `monthly caps differ by plan and the global cap is a 429`() {
        val store = ProbingStore(user = BigDecimal("0.50"))
        val guard = guard(store, LlmProperties())
        assertEquals(ErrorCode.MONTHLY_CAP_REACHED, assertFailsWith<ApiException> { guard.check(user, Plan.FREE) }.code)
        guard.check(user, Plan.PRO)
        store.user = BigDecimal("15")
        assertEquals(ErrorCode.MONTHLY_CAP_REACHED, assertFailsWith<ApiException> { guard.check(user, Plan.PRO) }.code)

        store.user = BigDecimal.ZERO
        store.global = BigDecimal("5")
        val daily = assertFailsWith<ApiException> { guard.check(user, Plan.PRO) }
        assertEquals(ErrorCode.GLOBAL_DAILY_CAP_REACHED, daily.code)
        assertEquals(429, daily.code.status.value())
    }

    private fun guard(store: ProbingStore, props: LlmProperties) = LlmGuard(store, props, clock)
}

/** Returns fixed totals and records which check ran, so the guard's order is visible. */
class ProbingStore(
    var global: BigDecimal = BigDecimal.ZERO,
    var user: BigDecimal = BigDecimal.ZERO,
    var dev: BigDecimal = BigDecimal.ZERO,
) : LlmUsageStore {
    val calls = mutableListOf<String>()
    override fun record(row: NewLlmUsage) { calls += "record" }
    override fun globalCostUsd(from: Instant, to: Instant) = global.also { calls += "global" }
    override fun userCostUsd(userId: UUID, from: Instant, to: Instant) = user.also { calls += "user" }
    override fun devEvalCostUsd() = dev.also { calls += "dev" }
    override fun summary(userId: UUID, from: Instant, to: Instant) = UsageSummary()
    override fun forJob(jobId: UUID) = JobUsage()
}
