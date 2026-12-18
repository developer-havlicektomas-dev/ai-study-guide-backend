package dev.havlicek.studyguide.usage

import dev.havlicek.studyguide.llm.LlmEnvironment
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.Plan
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Calls, tokens and USD over a window. Empty windows are zeros, not null. */
data class UsageSummary(
    val calls: Int = 0,
    val inputTokens: Long = 0,
    val cachedTokens: Long = 0,
    val outputTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val costUsd: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
)

/** One model call, about to be inserted. Failures are a row of zeros, not the absence of a row. */
data class NewLlmUsage(
    val userId: UUID,
    val jobId: UUID?,
    val operation: LlmJob,
    val plan: Plan,
    val model: String,
    val effort: String?,
    val inputTokens: Int,
    val cachedTokens: Int,
    val outputTokens: Int,
    val reasoningTokens: Int,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val environment: LlmEnvironment,
)

/** Tokens, cost and latency for every ledger row of one job, including failed calls stored as zeros. */
data class JobUsage(
    val calls: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val costUsd: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
    val latencyMs: Long = 0,
)

interface LlmUsageStore {
    fun record(row: NewLlmUsage)
    fun globalCostUsd(from: Instant, to: Instant): BigDecimal
    fun userCostUsd(userId: UUID, from: Instant, to: Instant): BigDecimal
    fun devEvalCostUsd(): BigDecimal
    fun summary(userId: UUID, from: Instant, to: Instant): UsageSummary
    fun forJob(jobId: UUID): JobUsage
}

@Repository
class JdbcLlmUsageStore(private val jdbc: JdbcClient) : LlmUsageStore {

    override fun record(row: NewLlmUsage) {
        jdbc.sql(
            """
            INSERT INTO llm_usage (
                user_id, job_id, operation, plan, model, effort,
                input_tokens, cached_tokens, output_tokens, reasoning_tokens,
                cost_usd, latency_ms, environment
            ) VALUES (
                :userId, :jobId, :operation, :plan, :model, :effort,
                :inputTokens, :cachedTokens, :outputTokens, :reasoningTokens,
                :costUsd, :latencyMs, :environment
            )
            """.trimIndent()
        )
            .param("userId", row.userId)
            .param("jobId", row.jobId)
            .param("operation", row.operation.name)
            .param("plan", row.plan.name)
            .param("model", row.model)
            .param("effort", row.effort)
            .param("inputTokens", row.inputTokens)
            .param("cachedTokens", row.cachedTokens)
            .param("outputTokens", row.outputTokens)
            .param("reasoningTokens", row.reasoningTokens)
            .param("costUsd", row.costUsd)
            .param("latencyMs", row.latencyMs)
            .param("environment", row.environment.name)
            .update()
    }

    override fun globalCostUsd(from: Instant, to: Instant): BigDecimal = jdbc.sql(
        "SELECT COALESCE(SUM(cost_usd), 0) FROM llm_usage WHERE created_at >= :from AND created_at < :to"
    ).param("from", from.atOffset()).param("to", to.atOffset()).query(BigDecimal::class.java).single().money()

    override fun userCostUsd(userId: UUID, from: Instant, to: Instant): BigDecimal = jdbc.sql(
        """
        SELECT COALESCE(SUM(cost_usd), 0) FROM llm_usage
        WHERE user_id = :userId AND created_at >= :from AND created_at < :to
        """.trimIndent()
    ).param("userId", userId).param("from", from.atOffset()).param("to", to.atOffset()).query(BigDecimal::class.java).single().money()

    /** Shared by the dev/eval guard and the `devSpend` task: every DEV and EVAL row, all time. */
    override fun devEvalCostUsd(): BigDecimal = jdbc.sql(
        "SELECT COALESCE(SUM(cost_usd), 0) FROM llm_usage WHERE environment IN ('DEV', 'EVAL')"
    ).query(BigDecimal::class.java).single().money()

    override fun summary(userId: UUID, from: Instant, to: Instant): UsageSummary = jdbc.sql(
        """
        SELECT COUNT(*)::int,
               COALESCE(SUM(input_tokens), 0),
               COALESCE(SUM(cached_tokens), 0),
               COALESCE(SUM(output_tokens), 0),
               COALESCE(SUM(reasoning_tokens), 0),
               COALESCE(SUM(cost_usd), 0)
        FROM llm_usage
        WHERE user_id = :userId AND created_at >= :from AND created_at < :to
        """.trimIndent()
    ).param("userId", userId).param("from", from.atOffset()).param("to", to.atOffset()).query { rs, _ ->
        UsageSummary(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getBigDecimal(6).money())
    }.single()

    override fun forJob(jobId: UUID): JobUsage = jdbc.sql(
        """
        SELECT COUNT(*)::int,
               COALESCE(SUM(input_tokens), 0),
               COALESCE(SUM(output_tokens), 0),
               COALESCE(SUM(cost_usd), 0),
               COALESCE(SUM(latency_ms), 0)
        FROM llm_usage
        WHERE job_id = :jobId
        """.trimIndent()
    ).param("jobId", jobId).query { rs, _ ->
        JobUsage(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getBigDecimal(4).money(), rs.getLong(5))
    }.single()

    private fun Instant.atOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private fun BigDecimal.money(): BigDecimal = setScale(6, RoundingMode.HALF_UP)
}
