package dev.havlicek.studyguide.jobs

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.privacy.OpsMetrics
import org.springframework.stereotype.Service
import java.time.Duration
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Service
class JobService(
    private val store: JobStore,
    private val finalizer: JobFinalizer,
    private val props: JobProperties,
    private val clock: Clock,
    private val metrics: OpsMetrics,
) {
    /**
     * Inserts a job, or returns the id already stored for this user and [idempotencyKey].
     * A repeated key does not start a second run, even when the payload differs.
     */
    fun enqueue(
        userId: UUID,
        type: JobType,
        payload: JsonNode,
        idempotencyKey: String?,
        maxAttempts: Int = props.maxAttempts,
        runAfter: Instant = clock.instant(),
    ): UUID {
        require(payload.isObject) { "payload must be a JSON object" }
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (key != null && key.length > MAX_IDEMPOTENCY_KEY) {
            throw IllegalArgumentException("Idempotency-Key must be at most $MAX_IDEMPOTENCY_KEY characters")
        }
        if (key != null) store.findIdByIdempotency(userId, key)?.let { return it }
        return store.insert(userId, type, payload, maxAttempts, runAfter, key)
            ?: store.findIdByIdempotency(userId, key!!)
            ?: throw IllegalStateException("idempotency key was not stored")
    }

    fun get(userId: UUID, id: UUID): JobView = requireOwned(userId, id).toView()

    /** Queued jobs become CANCELLED here. Running jobs only record the request; the handler stops itself. */
    fun cancel(userId: UUID, id: UUID): JobView {
        val outcome = store.requestCancel(userId, id)
        when (outcome) {
            CancelOutcome.NOT_FOUND -> throw ApiException(ErrorCode.NOT_FOUND, "Job not found")
            CancelOutcome.CONFLICT -> throw ApiException(ErrorCode.CONFLICT, "This job is already finished")
            CancelOutcome.CANCELLED -> finalizer.run(id)
            CancelOutcome.REQUESTED -> Unit
        }
        val view = requireOwned(userId, id).toView()
        if (outcome == CancelOutcome.CANCELLED) {
            val start = view.startedAt ?: view.createdAt
            val end = view.finishedAt ?: clock.instant()
            metrics.recordJob(view.type.name, "CANCELLED", Duration.between(start, end).toMillis().coerceAtLeast(0))
        }
        return view
    }

    private fun requireOwned(userId: UUID, id: UUID): JobRecord =
        store.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Job not found")

    companion object {
        const val MAX_IDEMPOTENCY_KEY = 200
    }
}
