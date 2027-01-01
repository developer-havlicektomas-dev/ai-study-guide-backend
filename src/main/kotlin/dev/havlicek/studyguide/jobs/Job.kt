package dev.havlicek.studyguide.jobs

import org.springframework.boot.context.properties.ConfigurationProperties
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.math.min

/** What the worker will run. EXTRACT_DOCUMENT is Phase 4, GENERATE_STUDY_SET is Phase 6; DEV_DUMMY stays for the queue tests. */
enum class JobType {
    EXTRACT_DOCUMENT,
    EMBED_DOCUMENT,
    GENERATE_STUDY_SET,
    GRADE_ATTEMPT,
    DEV_DUMMY,
}

enum class JobStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    val terminal: Boolean
        get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

/**
 * One ordered SSE record. [seq] is the event id (`id:` / `Last-Event-ID`). [wire] is the SSE event name.
 * Stored lowercase; the job status enum stays uppercase to match the `job.status` check.
 */
enum class JobEventType(val wire: String) {
    QUEUED("queued"),
    STARTED("started"),
    PROGRESS("progress"),
    RETRY("retry"),
    WARNING("warning"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    CANCELLED("cancelled");

    val terminal: Boolean
        get() = this == SUCCEEDED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(wire: String): JobEventType = entries.first { it.wire == wire }
    }
}

/** `studyguide.jobs.*`. Same prefix as the rest of the app; every knob has an `${ENV:default}`. */
@ConfigurationProperties("studyguide.jobs")
data class JobProperties(
    /** Parallel claim loops. 0 disables the runner (tests that do not exercise the queue). */
    val workerCount: Int = 2,
    val pollInterval: Duration = Duration.ofMillis(500),
    /** A RUNNING row whose locked_at is older than this is recovered (re-queued, or FAILED). */
    val lockTimeout: Duration = Duration.ofMinutes(10),
    /** First retry waits about this long, then doubles. See [JobBackoff]. */
    val retryBase: Duration = Duration.ofSeconds(1),
    val retryCap: Duration = Duration.ofSeconds(60),
    /** SSE comment (`: heartbeat`) interval. Proxies drop silent streams. */
    val heartbeatInterval: Duration = Duration.ofSeconds(15),
    /** How often an open stream polls `job_event` for rows past `Last-Event-ID`. */
    val eventPollInterval: Duration = Duration.ofMillis(250),
    val maxAttempts: Int = 3,
    /** How long shutdown waits for a worker to notice the interrupt and release its lock. */
    val shutdownWait: Duration = Duration.ofSeconds(20),
)

/**
 * Equal jitter: `min(cap, base * 2^(attempt-1)) * (0.5 + 0.5 * u)` with `u` in [0, 1].
 * Half the exponential delay is fixed and half is random, so retries spread out without collapsing to zero.
 * [attempt] is 1-based: the attempt that just failed.
 */
object JobBackoff {
    fun delay(attempt: Int, base: Duration, cap: Duration, unitRandom: Double): Duration {
        val u = unitRandom.coerceIn(0.0, 1.0)
        val shift = (attempt - 1).coerceAtLeast(0).coerceAtMost(30)
        val capMs = cap.toMillis().coerceAtLeast(0)
        var exp = base.toMillis().coerceAtLeast(0)
        for (i in 0 until shift) {
            if (exp >= capMs || exp > Long.MAX_VALUE / 2) {
                exp = Long.MAX_VALUE
                break
            }
            exp *= 2
        }
        val capped = min(exp, capMs)
        val factor = 0.5 + 0.5 * u
        return Duration.ofMillis((capped * factor).toLong())
    }
}

data class JobRecord(
    val id: UUID,
    val userId: UUID,
    val type: JobType,
    val status: JobStatus,
    val payload: JsonNode,
    val result: JsonNode?,
    val error: JsonNode?,
    val progress: Int,
    val message: String?,
    val attempts: Int,
    val maxAttempts: Int,
    val cancelRequested: Boolean,
    val idempotencyKey: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)

/** A row this worker just claimed. [attempt] is already incremented. */
data class ClaimedJob(
    val id: UUID,
    val userId: UUID,
    val type: JobType,
    val payload: JsonNode,
    val attempt: Int,
    val maxAttempts: Int,
    val worker: String,
)

data class JobView(
    val id: UUID,
    val type: JobType,
    val status: JobStatus,
    val progress: Int,
    val message: String?,
    val result: JsonNode?,
    val error: JsonNode?,
    val attempts: Int,
    val maxAttempts: Int,
    val cancelRequested: Boolean,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
)

fun JobRecord.toView() = JobView(
    id, type, status, progress, message, result, error, attempts, maxAttempts, cancelRequested, createdAt, startedAt, finishedAt,
)

/** The handler asked to stop. Not a failure and not retried. */
class JobCancelledException : RuntimeException("cancelled")

/** Recovery (or another worker) took the row. The caller must not write a terminal state. */
class JobLockLostException : RuntimeException("lock lost")

/** Will not succeed on a later attempt (unknown type, bad payload). Skips backoff. */
class JobPermanentException(message: String, val code: String = "NOT_IMPLEMENTED") : RuntimeException(message)

enum class CancelOutcome { NOT_FOUND, CONFLICT, CANCELLED, REQUESTED }

enum class WriteOutcome { APPLIED, CANCELLED, LOST }

/**
 * Passed to a [JobHandler]. [progress] and [isCancelled] are the cooperative cancel checks:
 * a running job is not killed from outside; the next check throws [JobCancelledException].
 * Both also refresh `locked_at`, so a handler that reports progress is not recovered as stuck.
 */
class JobContext(
    val jobId: UUID,
    val userId: UUID,
    val type: JobType,
    val attempt: Int,
    val maxAttempts: Int,
    val payload: JsonNode,
    private val worker: String,
    private val store: JobStore,
) {
    fun isCancelled(): Boolean = store.isCancelRequested(jobId, worker)

    fun progress(percent: Int, message: String) {
        require(percent in 0..100) { "progress must be 0..100" }
        store.saveProgress(jobId, worker, percent, message.take(500))
    }

    /** A non-terminal SSE event. Does not change the percent. The message must not contain page text. */
    fun warn(message: String) {
        store.saveWarning(jobId, worker, message.take(500))
    }
}

interface JobHandler {
    val types: Set<JobType>
    fun handle(ctx: JobContext): JsonNode?
}

/** Called once when a job reaches SUCCEEDED, FAILED or CANCELLED. Later phases delete temp files here. */
fun interface JobFinallyHook {
    fun onFinally(job: JobRecord)
}
