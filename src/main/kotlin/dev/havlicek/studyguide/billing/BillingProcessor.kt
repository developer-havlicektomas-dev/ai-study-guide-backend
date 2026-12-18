package dev.havlicek.studyguide.billing

import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Webhook requests return before this runs. The first try is queued immediately; a poller retries
 * FAILED and PENDING rows and reclaims a PROCESSING row whose lock went stale.
 */
@Component
class BillingProcessor(
    private val store: BillingEventStore,
    private val sync: RevenueCatSync,
    private val props: RevenueCatProperties,
    private val clock: Clock,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(false)
    private val tasks: ExecutorService =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("billing-event-", 0).factory())
    private var poller: Thread? = null

    fun dispatch(eventId: String) {
        tasks.execute {
            try {
                process(eventId)
            } catch (e: Exception) {
                log.error("billing event {} dispatch failed ({})", eventId, e.javaClass.simpleName)
            }
        }
    }

    override fun start() {
        if (!props.processorEnabled) {
            log.info("Billing processor disabled")
            return
        }
        if (!running.compareAndSet(false, true)) return
        poller = Thread.ofVirtual().name("billing-poller").start { pollLoop() }
        log.info("Billing processor started (poll={}, maxAttempts={})", props.pollInterval, props.maxAttempts)
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        poller?.interrupt()
        val deadline = System.nanoTime() + 2_000_000_000L
        val left = deadline - System.nanoTime()
        if (left > 0) poller?.join(left / 1_000_000)
        tasks.shutdownNow()
        log.info("Billing processor stopped")
    }

    override fun isRunning(): Boolean = running.get()

    private fun pollLoop() {
        while (running.get()) {
            try {
                val row = store.claimDue(clock.instant(), props.maxAttempts, staleBefore())
                if (row == null) {
                    sleep()
                    continue
                }
                tasks.execute { execute(row) }
            } catch (e: InterruptedException) {
                if (!running.get()) return
            } catch (e: Exception) {
                log.error("billing poller failed ({})", e.javaClass.simpleName)
                sleep()
            }
        }
    }

    private fun process(eventId: String) {
        val row = store.claim(eventId, clock.instant(), props.maxAttempts, staleBefore()) ?: return
        execute(row)
    }

    private fun execute(row: BillingEventRow) {
        try {
            val outcome = sync.applyEvent(row)
            store.markFinished(row.id, outcome.status, outcome.detail)
            log.info("billing event {} {} -> {}", row.id, row.type, outcome.status)
        } catch (e: Exception) {
            val message = (e.message ?: e.javaClass.simpleName).take(500)
            val next = clock.instant().plus(backoff(row.attempts))
            log.warn("billing event {} attempt {} failed: {}", row.id, row.attempts, message)
            store.markAttemptFailed(row.id, message, props.maxAttempts, next)
        }
    }

    private fun backoff(attempt: Int): java.time.Duration {
        val shift = (attempt - 1).coerceAtLeast(0).coerceAtMost(16)
        var millis = props.retryBase.toMillis().coerceAtLeast(0)
        repeat(shift) {
            if (millis > props.retryCap.toMillis() || millis > Long.MAX_VALUE / 2) return props.retryCap
            millis *= 2
        }
        return java.time.Duration.ofMillis(min(millis, props.retryCap.toMillis()))
    }

    private fun staleBefore(): Instant = clock.instant().minus(props.staleLock)

    private fun sleep() {
        val stepMs = 50L
        var left = props.pollInterval.toMillis()
        while (left > 0 && running.get()) {
            try {
                Thread.sleep(min(stepMs, left))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            left -= stepMs
        }
    }
}
