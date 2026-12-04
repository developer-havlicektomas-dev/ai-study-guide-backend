package dev.havlicek.studyguide.jobs

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * All job writes. Each public method is its own short transaction (the class is transactional and callers
 * are not), so a claim lock is never held while a handler runs.
 *
 * The claim is one statement: `UPDATE … WHERE id = (SELECT … FOR UPDATE SKIP LOCKED LIMIT 1)`. Two workers
 * either lock different rows or skip a row the other has not committed yet, then the status flip to RUNNING
 * hides it from the next claim.
 */
@Repository
@Transactional
class JobStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val clock: java.time.Clock,
) {
    fun insert(
        userId: UUID,
        type: JobType,
        payload: JsonNode,
        maxAttempts: Int,
        runAfter: Instant,
        idempotencyKey: String?,
    ): UUID? {
        val now = clock.instant()
        val id = if (idempotencyKey == null) {
            jdbc.sql(
                """
                INSERT INTO job (user_id, type, status, payload, max_attempts, run_after, created_at)
                VALUES (:userId, :type, 'QUEUED', CAST(:payload AS jsonb), :maxAttempts, :runAfter, :now)
                RETURNING id
                """.trimIndent()
            )
        } else {
            jdbc.sql(
                """
                INSERT INTO job (user_id, type, status, payload, max_attempts, run_after, idempotency_key, created_at)
                VALUES (:userId, :type, 'QUEUED', CAST(:payload AS jsonb), :maxAttempts, :runAfter, :idempotencyKey, :now)
                ON CONFLICT ON CONSTRAINT job_user_idempotency_uq DO NOTHING
                RETURNING id
                """.trimIndent()
            ).param("idempotencyKey", idempotencyKey)
        }
            .param("userId", userId)
            .param("type", type.name)
            .param("payload", payload.jsonb())
            .param("maxAttempts", maxAttempts)
            .param("runAfter", runAfter.toOffset())
            .param("now", now.toOffset())
            .query(UUID::class.java)
            .optional()
            .orElse(null) ?: return null
        appendEvent(id, JobEventType.QUEUED, 0, "queued", now)
        return id
    }

    fun findIdByIdempotency(userId: UUID, key: String): UUID? = jdbc.sql(
        "SELECT id FROM job WHERE user_id = :userId AND idempotency_key = :key"
    ).param("userId", userId).param("key", key).query(UUID::class.java).optional().orElse(null)

    fun findForUser(userId: UUID, id: UUID): JobRecord? = jdbc.sql("$SELECT_JOB WHERE id = :id AND user_id = :userId")
        .param("id", id).param("userId", userId).query { rs, _ -> rs.toJob() }.optional().orElse(null)

    fun find(id: UUID): JobRecord? = jdbc.sql("$SELECT_JOB WHERE id = :id")
        .param("id", id).query { rs, _ -> rs.toJob() }.optional().orElse(null)

    /**
     * Claim one due QUEUED job, or null when there is nothing to do (or every candidate is locked by someone else).
     * [now] is a parameter so tests can claim rows the live workers, using the clock, will not touch yet.
     */
    fun claim(worker: String, now: Instant): ClaimedJob? {
        val claimed = jdbc.sql(
            """
            UPDATE job AS j
            SET status = 'RUNNING',
                locked_by = :worker,
                locked_at = :now,
                started_at = COALESCE(j.started_at, :now),
                attempts = j.attempts + 1
            WHERE j.id = (
                SELECT id FROM job
                WHERE status = 'QUEUED' AND run_after <= :now
                ORDER BY run_after, created_at
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            RETURNING id, user_id, type, payload::text, attempts, max_attempts, progress
            """.trimIndent()
        ).param("worker", worker).param("now", now.toOffset()).query { rs, _ ->
            ClaimedJob(
                id = rs.getObject("id", UUID::class.java),
                userId = rs.getObject("user_id", UUID::class.java),
                type = JobType.valueOf(rs.getString("type")),
                payload = json.readTree(rs.getString("payload")),
                attempt = rs.getInt("attempts"),
                maxAttempts = rs.getInt("max_attempts"),
                worker = worker,
            ) to rs.getInt("progress")
        }.optional().orElse(null) ?: return null
        appendEvent(claimed.first.id, JobEventType.STARTED, claimed.second, "started", now)
        return claimed.first
    }

    /**
     * Refreshes the lock when this worker still owns a running, not-cancelled job.
     * True means the handler should stop. [JobLockLostException] means someone else owns the row now.
     */
    fun isCancelRequested(id: UUID, worker: String): Boolean {
        val kept = jdbc.sql(
            """
            UPDATE job SET locked_at = :now
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", id).param("worker", worker).param("now", clock.instant().toOffset()).update()
        if (kept == 1) return false
        val state = lockState(id) ?: throw JobLockLostException()
        if (state.status == JobStatus.RUNNING && state.lockedBy == worker && state.cancelRequested) return true
        throw JobLockLostException()
    }

    fun saveProgress(id: UUID, worker: String, progress: Int, message: String) {
        val now = clock.instant()
        val updated = jdbc.sql(
            """
            UPDATE job
            SET progress = :progress, progress_message = :message, locked_at = :now
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", id).param("worker", worker).param("progress", progress).param("message", message).param("now", now.toOffset()).update()
        if (updated != 1) {
            val state = lockState(id)
            if (state != null && state.status == JobStatus.RUNNING && state.lockedBy == worker && state.cancelRequested) {
                throw JobCancelledException()
            }
            throw JobLockLostException()
        }
        appendEvent(id, JobEventType.PROGRESS, progress, message, now)
    }

    /** Refreshes the lock and appends a `warning` event. The progress percent is left as it is. */
    fun saveWarning(id: UUID, worker: String, message: String) {
        val now = clock.instant()
        val updated = jdbc.sql(
            """
            UPDATE job SET locked_at = :now
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", id).param("worker", worker).param("now", now.toOffset()).update()
        if (updated != 1) {
            val state = lockState(id)
            if (state != null && state.status == JobStatus.RUNNING && state.lockedBy == worker && state.cancelRequested) {
                throw JobCancelledException()
            }
            throw JobLockLostException()
        }
        appendEvent(id, JobEventType.WARNING, null, message, now)
    }

    fun markSucceeded(job: ClaimedJob, result: JsonNode?): WriteOutcome {
        val now = clock.instant()
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'SUCCEEDED',
                result = CAST(:result AS jsonb),
                error = NULL,
                progress = 100,
                progress_message = 'succeeded',
                finished_at = :now,
                locked_by = NULL,
                locked_at = NULL
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", job.id).param("worker", job.worker).param("result", result?.jsonb()).param("now", now.toOffset()).update()
        if (updated == 1) {
            appendEvent(job.id, JobEventType.SUCCEEDED, 100, "succeeded", now)
            return WriteOutcome.APPLIED
        }
        return if (cancelledByUs(job)) WriteOutcome.CANCELLED else WriteOutcome.LOST
    }

    fun markFailed(job: ClaimedJob, code: String, message: String): WriteOutcome {
        val now = clock.instant()
        val text = message.take(500)
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'FAILED',
                error = CAST(:error AS jsonb),
                progress_message = :message,
                finished_at = :now,
                locked_by = NULL,
                locked_at = NULL
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", job.id).param("worker", job.worker).param("error", errorJson(code, text).jsonb())
            .param("message", text).param("now", now.toOffset()).update()
        if (updated == 1) {
            appendEvent(job.id, JobEventType.FAILED, null, text, now)
            return WriteOutcome.APPLIED
        }
        return if (cancelledByUs(job)) WriteOutcome.CANCELLED else WriteOutcome.LOST
    }

    fun markCancelled(job: ClaimedJob): Boolean {
        val now = clock.instant()
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'CANCELLED',
                progress_message = 'cancelled',
                finished_at = :now,
                locked_by = NULL,
                locked_at = NULL
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker
            """.trimIndent()
        ).param("id", job.id).param("worker", job.worker).param("now", now.toOffset()).update()
        if (updated != 1) return false
        appendEvent(job.id, JobEventType.CANCELLED, null, "cancelled", now)
        return true
    }

    /** Back to QUEUED with a future [runAfter]. The attempt counter stays (this failure counted). */
    fun requeue(job: ClaimedJob, runAfter: Instant, message: String): WriteOutcome {
        val now = clock.instant()
        val text = message.take(500)
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'QUEUED',
                locked_by = NULL,
                locked_at = NULL,
                run_after = :runAfter,
                progress_message = :message
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker AND cancel_requested_at IS NULL
            """.trimIndent()
        ).param("id", job.id).param("worker", job.worker).param("runAfter", runAfter.toOffset())
            .param("message", text).update()
        if (updated == 1) {
            appendEvent(job.id, JobEventType.RETRY, null, text, now)
            return WriteOutcome.APPLIED
        }
        return if (cancelledByUs(job)) WriteOutcome.CANCELLED else WriteOutcome.LOST
    }

    /**
     * Gives the attempt back and re-queues. Used when the process is stopping mid-handler, so a deploy
     * does not burn [JobRecord.maxAttempts].
     */
    fun releaseForShutdown(job: ClaimedJob) {
        val now = clock.instant()
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'QUEUED',
                attempts = GREATEST(attempts - 1, 0),
                locked_by = NULL,
                locked_at = NULL,
                run_after = :now,
                progress_message = 'worker shutting down'
            WHERE id = :id AND status = 'RUNNING' AND locked_by = :worker
            """.trimIndent()
        ).param("id", job.id).param("worker", job.worker).param("now", now.toOffset()).update()
        if (updated == 1) appendEvent(job.id, JobEventType.RETRY, null, "worker shutting down", now)
    }

    fun requestCancel(userId: UUID, id: UUID): CancelOutcome {
        val state = jdbc.sql(
            """
            SELECT status, cancel_requested_at IS NOT NULL AS cancel_requested
            FROM job WHERE id = :id AND user_id = :userId
            FOR UPDATE
            """.trimIndent()
        ).param("id", id).param("userId", userId).query { rs, _ ->
            JobStatus.valueOf(rs.getString("status")) to rs.getBoolean("cancel_requested")
        }.optional().orElse(null) ?: return CancelOutcome.NOT_FOUND
        val now = clock.instant()
        return when (state.first) {
            JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED -> CancelOutcome.CONFLICT
            JobStatus.QUEUED -> {
                jdbc.sql(
                    """
                    UPDATE job
                    SET status = 'CANCELLED',
                        cancel_requested_at = :now,
                        progress_message = 'cancelled',
                        finished_at = :now
                    WHERE id = :id AND status = 'QUEUED'
                    """.trimIndent()
                ).param("id", id).param("now", now.toOffset()).update()
                appendEvent(id, JobEventType.CANCELLED, null, "cancelled", now)
                CancelOutcome.CANCELLED
            }
            JobStatus.RUNNING -> {
                if (!state.second) {
                    jdbc.sql("UPDATE job SET cancel_requested_at = :now WHERE id = :id AND status = 'RUNNING'")
                        .param("id", id).param("now", now.toOffset()).update()
                }
                CancelOutcome.REQUESTED
            }
        }
    }

    /** @return ids that became FAILED and still need onFinally */
    fun recoverStuck(lockTimeout: Duration, now: Instant): List<UUID> {
        val deadline = now.minus(lockTimeout)
        val rows = jdbc.sql(
            """
            SELECT id, attempts, max_attempts, progress
            FROM job
            WHERE status = 'RUNNING' AND locked_at IS NOT NULL AND locked_at < :deadline
            ORDER BY locked_at
            FOR UPDATE SKIP LOCKED
            LIMIT 20
            """.trimIndent()
        ).param("deadline", deadline.toOffset()).query { rs, _ ->
            StuckRow(rs.getObject("id", UUID::class.java), rs.getInt("attempts"), rs.getInt("max_attempts"), rs.getInt("progress"))
        }.list()
        val failed = mutableListOf<UUID>()
        for (row in rows) {
            if (row.attempts >= row.maxAttempts) {
                val message = "Worker lock expired"
                jdbc.sql(
                    """
                    UPDATE job
                    SET status = 'FAILED',
                        error = CAST(:error AS jsonb),
                        progress_message = :message,
                        finished_at = :now,
                        locked_by = NULL,
                        locked_at = NULL
                    WHERE id = :id AND status = 'RUNNING'
                    """.trimIndent()
                ).param("id", row.id).param("error", errorJson("LOCK_TIMEOUT", message).jsonb())
                    .param("message", message).param("now", now.toOffset()).update()
                appendEvent(row.id, JobEventType.FAILED, row.progress, message, now)
                failed += row.id
            } else {
                val message = "lock timed out, retrying"
                jdbc.sql(
                    """
                    UPDATE job
                    SET status = 'QUEUED',
                        locked_by = NULL,
                        locked_at = NULL,
                        run_after = :now,
                        progress_message = :message
                    WHERE id = :id AND status = 'RUNNING'
                    """.trimIndent()
                ).param("id", row.id).param("now", now.toOffset()).param("message", message).update()
                appendEvent(row.id, JobEventType.RETRY, row.progress, message, now)
            }
        }
        return failed
    }

    /**
     * Wins the right to run onFinally, or null if it already ran or the job is not terminal.
     * The timestamp is set in this transaction, before the hooks, so two callers cannot both win.
     */
    fun claimFinally(id: UUID): JobRecord? {
        val won = jdbc.sql(
            """
            UPDATE job SET finally_ran_at = :now
            WHERE id = :id
              AND finally_ran_at IS NULL
              AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
            """.trimIndent()
        ).param("id", id).param("now", clock.instant().toOffset()).update()
        if (won != 1) return null
        return find(id)
    }

    fun pendingFinally(limit: Int): List<UUID> = jdbc.sql(
        """
        SELECT id FROM job
        WHERE finally_ran_at IS NULL AND status IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
        ORDER BY finished_at
        LIMIT :limit
        """.trimIndent()
    ).param("limit", limit).query(UUID::class.java).list().filterNotNull()

    fun eventsAfter(jobId: UUID, seq: Long): List<StoredEvent> = jdbc.sql(
        """
        SELECT seq, type, progress, message
        FROM job_event
        WHERE job_id = :jobId AND seq > :seq
        ORDER BY seq
        """.trimIndent()
    ).param("jobId", jobId).param("seq", seq).query { rs, _ ->
        StoredEvent(
            seq = rs.getLong("seq"),
            type = JobEventType.fromWire(rs.getString("type")),
            progress = rs.getObject("progress")?.let { (it as Number).toInt() },
            message = rs.getString("message"),
        )
    }.list()

    fun statusOf(id: UUID): JobStatus? = jdbc.sql("SELECT status FROM job WHERE id = :id")
        .param("id", id).query(String::class.java).optional().map { JobStatus.valueOf(it) }.orElse(null)

    private fun cancelledByUs(job: ClaimedJob): Boolean {
        val state = lockState(job.id) ?: return false
        return state.status == JobStatus.RUNNING && state.lockedBy == job.worker && state.cancelRequested
    }

    private fun lockState(id: UUID): LockState? = jdbc.sql(
        """
        SELECT status, locked_by, cancel_requested_at IS NOT NULL AS cancel_requested
        FROM job WHERE id = :id FOR UPDATE
        """.trimIndent()
    ).param("id", id).query { rs, _ ->
        LockState(JobStatus.valueOf(rs.getString("status")), rs.getString("locked_by"), rs.getBoolean("cancel_requested"))
    }.optional().orElse(null)

    private fun appendEvent(jobId: UUID, type: JobEventType, progress: Int?, message: String?, now: Instant) {
        jdbc.sql(
            """
            INSERT INTO job_event (job_id, seq, type, progress, message, created_at)
            VALUES (
                :jobId,
                COALESCE((SELECT MAX(seq) FROM job_event WHERE job_id = :jobId), 0) + 1,
                :type, :progress, :message, :now
            )
            """.trimIndent()
        ).param("jobId", jobId).param("type", type.wire).param("progress", progress)
            .param("message", message?.take(500)).param("now", now.toOffset()).update()
    }

    private fun errorJson(code: String, message: String): JsonNode {
        val node = json.createObjectNode()
        node.put("code", code)
        node.put("message", message)
        return node
    }

    /** JSON text. Call sites bind it with `CAST(:name AS jsonb)`; the driver is runtime-only. */
    private fun JsonNode.jsonb(): String = json.writeValueAsString(this)

    private fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private fun ResultSet.toJob(): JobRecord {
        val payload = json.readTree(getString("payload"))
        val result = getString("result")?.let { json.readTree(it) }
        val error = getString("error")?.let { json.readTree(it) }
        return JobRecord(
            id = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            type = JobType.valueOf(getString("type")),
            status = JobStatus.valueOf(getString("status")),
            payload = payload,
            result = result,
            error = error,
            progress = getInt("progress"),
            message = getString("progress_message"),
            attempts = getInt("attempts"),
            maxAttempts = getInt("max_attempts"),
            cancelRequested = getBoolean("cancel_requested"),
            idempotencyKey = getString("idempotency_key"),
            createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
            startedAt = getObject("started_at", OffsetDateTime::class.java)?.toInstant(),
            finishedAt = getObject("finished_at", OffsetDateTime::class.java)?.toInstant(),
        )
    }

    private data class LockState(val status: JobStatus, val lockedBy: String?, val cancelRequested: Boolean)
    private data class StuckRow(val id: UUID, val attempts: Int, val maxAttempts: Int, val progress: Int)

    companion object {
        private val SELECT_JOB = """
            SELECT id, user_id, type, status, payload::text AS payload, result::text AS result, error::text AS error,
                   progress, progress_message, attempts, max_attempts,
                   (cancel_requested_at IS NOT NULL) AS cancel_requested, idempotency_key,
                   created_at, started_at, finished_at
            FROM job
        """.trimIndent()
    }
}

data class StoredEvent(val seq: Long, val type: JobEventType, val progress: Int?, val message: String?)
