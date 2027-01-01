package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.llm.Plan
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

enum class EntitlementStatus { ACTIVE, INACTIVE }

enum class EntitlementSource { MANUAL, REVENUECAT }

/** One `entitlement` row. [effectivePlan] is what routing uses: inactive, expired or missing is FREE. */
data class Entitlement(
    val userId: UUID,
    val plan: Plan,
    val source: EntitlementSource,
    val status: EntitlementStatus,
    val store: String?,
    val environment: String?,
    val expiresAt: Instant?,
    val rcCustomerId: String?,
    val updatedAt: Instant,
) {
    fun effectivePlan(now: Instant): Plan {
        if (status != EntitlementStatus.ACTIVE || plan != Plan.PRO) return Plan.FREE
        if (expiresAt != null && !expiresAt.isAfter(now)) return Plan.FREE
        return Plan.PRO
    }
}

data class ManualEntitlement(
    val userId: UUID,
    val plan: Plan,
    val status: EntitlementStatus,
    val expiresAt: Instant?,
)

/**
 * A store-driven write. [store] and [environment] null keep the previous values on update
 * and stay null on insert. A MANUAL row is never replaced; the dev route is the way to clear it.
 */
data class RevenueCatEntitlement(
    val userId: UUID,
    val plan: Plan,
    val status: EntitlementStatus,
    val store: String?,
    val environment: String?,
    val expiresAt: Instant?,
    val rcCustomerId: String,
)

@Repository
class EntitlementRepository(private val jdbc: JdbcClient) {
    /**
     * The plan to route with. Reads the row every time: a downgrade is visible on the next request.
     * No row, INACTIVE, a non-PRO plan, or `expires_at <= now` is FREE.
     */
    fun effectivePlan(userId: UUID, now: Instant): Plan {
        val row = find(userId) ?: return Plan.FREE
        return row.effectivePlan(now)
    }

    fun find(userId: UUID): Entitlement? = jdbc.sql(
        """
        SELECT user_id, plan, source, status, store, environment, expires_at, rc_customer_id, updated_at
        FROM entitlement WHERE user_id = :userId
        """.trimIndent()
    ).param("userId", userId).query { rs, _ -> rs.toEntitlement() }.optional().orElse(null)

    /** Local testing only. Source is always MANUAL; store, environment and the RevenueCat id are cleared. */
    fun upsertManual(write: ManualEntitlement): Entitlement {
        val expires = write.expiresAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) }
        jdbc.sql(
            """
            INSERT INTO entitlement (user_id, plan, source, status, expires_at, updated_at)
            VALUES (:userId, :plan, 'MANUAL', :status, :expiresAt, now())
            ON CONFLICT (user_id) DO UPDATE SET
                plan = EXCLUDED.plan,
                source = 'MANUAL',
                status = EXCLUDED.status,
                store = NULL,
                environment = NULL,
                expires_at = EXCLUDED.expires_at,
                rc_customer_id = NULL,
                updated_at = now()
            """.trimIndent()
        )
            .param("userId", write.userId)
            .param("plan", write.plan.name)
            .param("status", write.status.name)
            .param("expiresAt", expires, Types.TIMESTAMP_WITH_TIMEZONE)
            .update()
        return find(write.userId) ?: error("entitlement row was not stored")
    }

    /**
     * Inserts or updates a REVENUECAT row. Returns null when the existing row is MANUAL:
     * the UPDATE's WHERE skips it, so a dev grant stays until someone writes MANUAL again
     * (the dev route) or deletes the row. Store and environment null do not wipe a previous value.
     */
    fun upsertRevenueCat(write: RevenueCatEntitlement): Entitlement? {
        val expires = write.expiresAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) }
        val written = jdbc.sql(
            """
            INSERT INTO entitlement (
                user_id, plan, source, status, store, environment, expires_at, rc_customer_id, updated_at
            ) VALUES (
                :userId, :plan, 'REVENUECAT', :status, :store, :environment, :expiresAt, :rcCustomerId, now()
            )
            ON CONFLICT (user_id) DO UPDATE SET
                plan = EXCLUDED.plan,
                source = 'REVENUECAT',
                status = EXCLUDED.status,
                store = COALESCE(EXCLUDED.store, entitlement.store),
                environment = COALESCE(EXCLUDED.environment, entitlement.environment),
                expires_at = EXCLUDED.expires_at,
                rc_customer_id = EXCLUDED.rc_customer_id,
                updated_at = now()
            WHERE entitlement.source IS DISTINCT FROM 'MANUAL'
            RETURNING user_id
            """.trimIndent()
        )
            .param("userId", write.userId)
            .param("plan", write.plan.name)
            .param("status", write.status.name)
            .param("store", write.store, Types.VARCHAR)
            .param("environment", write.environment, Types.VARCHAR)
            .param("expiresAt", expires, Types.TIMESTAMP_WITH_TIMEZONE)
            .param("rcCustomerId", write.rcCustomerId)
            .query(UUID::class.java)
            .optional()
            .orElse(null) ?: return null
        return find(written)
    }

    private fun ResultSet.toEntitlement() = Entitlement(
        userId = getObject("user_id", UUID::class.java),
        plan = Plan.valueOf(getString("plan")),
        source = EntitlementSource.valueOf(getString("source")),
        status = EntitlementStatus.valueOf(getString("status")),
        store = getString("store"),
        environment = getString("environment"),
        expiresAt = getObject("expires_at", OffsetDateTime::class.java)?.toInstant(),
        rcCustomerId = getString("rc_customer_id"),
        updatedAt = getObject("updated_at", OffsetDateTime::class.java).toInstant(),
    )
}

@Repository
class QuotaStore(private val jdbc: JdbcClient) {
    /**
     * Takes [amount] slots when the resulting total is still within [limit].
     * One statement, so two transactions cannot both take the last slot.
     * Returns the new total, or null when the row was not changed.
     */
    fun tryConsume(userId: UUID, day: LocalDate, counter: QuotaCounter, amount: Int, limit: Int): Int? {
        require(amount > 0) { "quota amount must be positive" }
        if (limit <= 0 || amount > limit) return null
        return jdbc.sql(
            """
            INSERT INTO usage_daily (user_id, usage_day, counter, used)
            SELECT :userId, :day, :counter, :amount
            WHERE :amount <= :limit
            ON CONFLICT (user_id, usage_day, counter) DO UPDATE
            SET used = usage_daily.used + EXCLUDED.used
            WHERE usage_daily.used + EXCLUDED.used <= :limit
            RETURNING used
            """.trimIndent()
        )
            .param("userId", userId)
            .param("day", day)
            .param("counter", counter.name)
            .param("amount", amount)
            .param("limit", limit)
            .query(Int::class.java)
            .optional()
            .orElse(null)
    }

    /** Gives slots back. Does nothing when the row is already below [amount], so a second call is a no-op at zero. */
    fun refund(userId: UUID, day: LocalDate, counter: QuotaCounter, amount: Int) {
        if (amount <= 0) return
        jdbc.sql(
            """
            UPDATE usage_daily
            SET used = used - :amount
            WHERE user_id = :userId AND usage_day = :day AND counter = :counter AND used >= :amount
            """.trimIndent()
        )
            .param("userId", userId)
            .param("day", day)
            .param("counter", counter.name)
            .param("amount", amount)
            .update()
    }

    fun used(userId: UUID, day: LocalDate, counter: QuotaCounter): Int =
        jdbc.sql(
            """
            SELECT used FROM usage_daily
            WHERE user_id = :userId AND usage_day = :day AND counter = :counter
            """.trimIndent()
        )
            .param("userId", userId)
            .param("day", day)
            .param("counter", counter.name)
            .query(Int::class.java)
            .optional()
            .orElse(0)

    fun usedToday(userId: UUID, day: LocalDate): Map<QuotaCounter, Int> =
        jdbc.sql("SELECT counter, used FROM usage_daily WHERE user_id = :userId AND usage_day = :day")
            .param("userId", userId)
            .param("day", day)
            .query { rs, _ ->
                val counter = runCatching { QuotaCounter.valueOf(rs.getString("counter")) }.getOrNull()
                counter to rs.getInt("used")
            }
            .list()
            .mapNotNull { (counter, used) -> counter?.let { it to used } }
            .toMap()
}
