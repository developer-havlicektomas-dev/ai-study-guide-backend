package dev.havlicek.studyguide.billing

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

enum class BillingEventStatus { PENDING, PROCESSING, PROCESSED, FAILED, IGNORED }

data class BillingEventRow(
    val id: String,
    val type: String,
    val appUserId: String?,
    val environment: String?,
    val payload: String,
    val status: BillingEventStatus,
    val attempts: Int,
    val detail: String?,
    val lastError: String?,
    val receivedAt: Instant,
    val processedAt: Instant?,
    val nextAttemptAt: Instant?,
)

data class NewBillingEvent(
    val id: String,
    val type: String,
    val appUserId: String?,
    val environment: String?,
    val payload: String,
    val receivedAt: Instant,
)

@Repository
class BillingEventStore(private val jdbc: JdbcClient) {
    /** True when this delivery was stored. False when the event id was already present (no-op). */
    fun insertPending(event: NewBillingEvent): Boolean {
        val inserted = jdbc.sql(
            """
            INSERT INTO billing_event (id, type, app_user_id, environment, payload, status, received_at)
            VALUES (:id, :type, :appUserId, :environment, CAST(:payload AS jsonb), 'PENDING', :receivedAt)
            ON CONFLICT (id) DO NOTHING
            """.trimIndent()
        )
            .param("id", event.id)
            .param("type", event.type)
            .param("appUserId", event.appUserId, Types.VARCHAR)
            .param("environment", event.environment, Types.VARCHAR)
            .param("payload", event.payload)
            .param("receivedAt", event.receivedAt.toOffset())
            .update()
        return inserted == 1
    }

    fun find(id: String): BillingEventRow? = jdbc.sql("$SELECT WHERE id = :id")
        .param("id", id)
        .query { rs, _ -> rs.toRow() }
        .optional()
        .orElse(null)

    /**
     * Claims this id when it is due, or when a previous worker left it PROCESSING past the stale lock.
     * Null means another worker owns it, it is finished, or it is not due yet.
     */
    fun claim(id: String, now: Instant, maxAttempts: Int, staleBefore: Instant): BillingEventRow? = jdbc.sql(
        """
        $CLAIM_UPDATE
        WHERE id = :id
          AND attempts < :maxAttempts
          AND (
                (status IN ('PENDING', 'FAILED') AND (next_attempt_at IS NULL OR next_attempt_at <= :now))
             OR (status = 'PROCESSING' AND locked_at <= :staleBefore)
          )
        RETURNING $RETURNING
        """.trimIndent()
    )
        .param("id", id)
        .param("now", now.toOffset())
        .param("maxAttempts", maxAttempts)
        .param("staleBefore", staleBefore.toOffset())
        .query { rs, _ -> rs.toRow() }
        .optional()
        .orElse(null)

    /** Claims the oldest due event, skipping rows another worker already locked. */
    fun claimDue(now: Instant, maxAttempts: Int, staleBefore: Instant): BillingEventRow? = jdbc.sql(
        """
        $CLAIM_UPDATE
        WHERE id = (
            SELECT id FROM billing_event
            WHERE attempts < :maxAttempts
              AND (
                    (status IN ('PENDING', 'FAILED') AND (next_attempt_at IS NULL OR next_attempt_at <= :now))
                 OR (status = 'PROCESSING' AND locked_at <= :staleBefore)
              )
            ORDER BY received_at
            FOR UPDATE SKIP LOCKED
            LIMIT 1
        )
        RETURNING $RETURNING
        """.trimIndent()
    )
        .param("now", now.toOffset())
        .param("maxAttempts", maxAttempts)
        .param("staleBefore", staleBefore.toOffset())
        .query { rs, _ -> rs.toRow() }
        .optional()
        .orElse(null)

    fun markFinished(id: String, status: BillingEventStatus, detail: String?) {
        jdbc.sql(
            """
            UPDATE billing_event
            SET status = :status,
                detail = :detail,
                last_error = NULL,
                processed_at = now(),
                next_attempt_at = NULL,
                locked_at = NULL
            WHERE id = :id AND status = 'PROCESSING'
            """.trimIndent()
        )
            .param("id", id)
            .param("status", status.name)
            .param("detail", detail, Types.VARCHAR)
            .update()
    }

    /** Puts the event back to PENDING, or FAILED once [maxAttempts] is reached. */
    fun markAttemptFailed(id: String, error: String, maxAttempts: Int, nextAttemptAt: Instant) {
        jdbc.sql(
            """
            UPDATE billing_event
            SET status = CASE WHEN attempts >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
                last_error = :error,
                next_attempt_at = CASE WHEN attempts >= :maxAttempts THEN NULL ELSE :next END,
                processed_at = CASE WHEN attempts >= :maxAttempts THEN now() ELSE NULL END,
                locked_at = NULL
            WHERE id = :id AND status = 'PROCESSING'
            """.trimIndent()
        )
            .param("id", id)
            .param("maxAttempts", maxAttempts)
            .param("error", error.take(500))
            .param("next", nextAttemptAt.toOffset())
            .update()
    }

    private fun ResultSet.toRow() = BillingEventRow(
        id = getString("id"),
        type = getString("type"),
        appUserId = getString("app_user_id"),
        environment = getString("environment"),
        payload = getString("payload"),
        status = BillingEventStatus.valueOf(getString("status")),
        attempts = getInt("attempts"),
        detail = getString("detail"),
        lastError = getString("last_error"),
        receivedAt = getObject("received_at", OffsetDateTime::class.java).toInstant(),
        processedAt = getObject("processed_at", OffsetDateTime::class.java)?.toInstant(),
        nextAttemptAt = getObject("next_attempt_at", OffsetDateTime::class.java)?.toInstant(),
    )

    private fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    companion object {
        private const val RETURNING =
            "id, type, app_user_id, environment, payload::text AS payload, status, attempts, detail, last_error, " +
                "received_at, processed_at, next_attempt_at"
        private const val SELECT =
            "SELECT $RETURNING FROM billing_event"
        private const val CLAIM_UPDATE = """
            UPDATE billing_event
            SET status = 'PROCESSING',
                attempts = attempts + 1,
                locked_at = :now
        """
    }
}
