package dev.havlicek.studyguide

import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One GRADE call on gpt-6-luna through the gateway. The ledger row must match the token counts on the response
 * (including cached and reasoning tokens), not a recomputation. Skipped unless OPENAI_API_KEY is set, and aborted
 * when the dev/eval budget guard says stop.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
class LlmGradeLiveTest(
    @Autowired private val gateway: LlmGateway,
    @Autowired private val guard: LlmGuard,
    @Autowired private val costs: CostCalculator,
    @Autowired private val users: dev.havlicek.studyguide.auth.AppUserRepository,
    @Autowired private val jdbc: JdbcClient,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    fun `GRADE on luna books the response usage into llm_usage`() {
        val userId = users.upsertByFirebaseUid("live-grade-" + UUID.randomUUID(), null)
        val result = gateway.complete(
            LlmRequest(userId, Plan.FREE, LlmJob.GRADE, userText = "Reply with the single word pong."),
        )
        assertEquals(LlmDefaults.LUNA, result.model)
        assertEquals("none", result.effort)
        assertTrue(result.usage.inputTokens > 0, "input tokens missing")
        assertTrue(result.usage.outputTokens > 0, "output tokens missing")

        val rows = jdbc.sql(
            """
            SELECT model, effort, operation, plan, environment, input_tokens, cached_tokens, output_tokens, reasoning_tokens, cost_usd
            FROM llm_usage WHERE user_id = :userId
            """.trimIndent()
        ).param("userId", userId).query { rs, _ ->
            LedgerRow(
                rs.getString("model"), rs.getString("effort"), rs.getString("operation"), rs.getString("plan"),
                rs.getString("environment"), rs.getInt("input_tokens"), rs.getInt("cached_tokens"),
                rs.getInt("output_tokens"), rs.getInt("reasoning_tokens"), rs.getBigDecimal("cost_usd"),
            )
        }.list()
        assertEquals(1, rows.size, "expected exactly one ledger row for the live call")
        val row = rows.single()
        assertEquals(LlmDefaults.LUNA, row.model)
        assertEquals("none", row.effort)
        assertEquals("GRADE", row.operation)
        assertEquals("FREE", row.plan)
        assertEquals("DEV", row.environment)
        assertEquals(result.usage.inputTokens, row.inputTokens)
        assertEquals(result.usage.cachedTokens, row.cachedTokens)
        assertEquals(result.usage.outputTokens, row.outputTokens)
        assertEquals(result.usage.reasoningTokens, row.reasoningTokens)
        val expectedCost = costs.costUsd(LlmDefaults.LUNA, row.inputTokens, row.cachedTokens, row.outputTokens)
        assertEquals(0, expectedCost.compareTo(row.costUsd))
        assertEquals(0, result.costUsd.compareTo(row.costUsd))
    }

    private data class LedgerRow(
        val model: String,
        val effort: String?,
        val operation: String,
        val plan: String,
        val environment: String,
        val inputTokens: Int,
        val cachedTokens: Int,
        val outputTokens: Int,
        val reasoningTokens: Int,
        val costUsd: BigDecimal,
    )
}
