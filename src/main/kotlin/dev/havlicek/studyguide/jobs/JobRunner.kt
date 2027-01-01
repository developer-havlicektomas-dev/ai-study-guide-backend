package dev.havlicek.studyguide.jobs

import dev.havlicek.studyguide.privacy.OpsMetrics
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/** Running flag shared by the worker loops and the SSE threads. Stop flips it so both exit. */
@Component
class JobRuntime {
    private val running = AtomicBoolean(false)

    fun markStarted() = running.set(true)
    fun markStopped() = running.set(false)
    fun isRunning(): Boolean = running.get()
}

@Component
class JobFinalizer(
    private val store: JobStore,
    private val hooks: List<JobFinallyHook>,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Runs the hooks if this caller wins [JobStore.claimFinally]. A second call is a no-op. */
    fun run(jobId: UUID) {
        val job = store.claimFinally(jobId) ?: return
        for (hook in hooks) {
            try {
                hook.onFinally(job)
            } catch (e: Exception) {
                // The timestamp is already set, so we do not run the chain again. Hooks must be idempotent
                // for the crash window; a throw here is logged and the remaining hooks still run.
                log.error("onFinally hook {} failed for job {} ({})", hook.javaClass.simpleName, jobId, e.javaClass.simpleName)
            }
        }
    }
}

@Component
class JobRunner(
    private val store: JobStore,
    private val handlers: JobHandlers,
    private val finalizer: JobFinalizer,
    private val props: JobProperties,
    private val runtime: JobRuntime,
    private val clock: Clock,
    private val metrics: OpsMetrics,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val threads = mutableListOf<Thread>()
    private val process = UUID.randomUUID().toString().substring(0, 8)

    override fun start() {
        if (runtime.isRunning()) return
        check(props.workerCount >= 0) { "studyguide.jobs.worker-count must be >= 0" }
        check(props.maxAttempts >= 1) { "studyguide.jobs.max-attempts must be >= 1" }
        runtime.markStarted()
        if (props.workerCount == 0) {
            log.info("Job runner idle (worker-count=0)")
            return
        }
        repeat(props.workerCount) { index ->
            val name = "$process#$index"
            spawn("job-worker-$index") { workerLoop(name) }
        }
        spawn("job-housekeeping") { housekeepingLoop() }
        log.info(
            "Job runner started (workers={}, poll={}, lockTimeout={}, retry={}..{})",
            props.workerCount, props.pollInterval, props.lockTimeout, props.retryBase, props.retryCap,
        )
    }

    override fun stop() {
        runtime.markStopped()
        threads.forEach { it.interrupt() }
        val deadline = System.nanoTime() + props.shutdownWait.toNanos()
        for (thread in threads) {
            val leftMs = (deadline - System.nanoTime()) / 1_000_000
            if (leftMs <= 0) break
            thread.join(leftMs)
        }
        threads.clear()
        log.info("Job runner stopped")
    }

    override fun isRunning(): Boolean = runtime.isRunning()

    private fun spawn(name: String, body: () -> Unit) {
        val thread = Thread.ofVirtual().name(name).unstarted(body)
        threads += thread
        thread.start()
    }

    private fun workerLoop(worker: String) {
        while (runtime.isRunning()) {
            try {
                val job = store.claim(worker, clock.instant())
                if (job == null) {
                    sleep(props.pollInterval)
                    continue
                }
                execute(job)
            } catch (e: InterruptedException) {
                if (!runtime.isRunning()) return
                log.warn("job worker {} interrupted", worker)
            } catch (e: Exception) {
                log.error("job worker {} failed ({})", worker, e.javaClass.simpleName)
                sleep(props.pollInterval)
            }
        }
    }

    private fun housekeepingLoop() {
        while (runtime.isRunning()) {
            try {
                store.recoverStuck(props.lockTimeout, clock.instant()).forEach { finalizer.run(it) }
                store.pendingFinally(20).forEach { finalizer.run(it) }
            } catch (e: InterruptedException) {
                if (!runtime.isRunning()) return
            } catch (e: Exception) {
                log.error("job housekeeping failed ({})", e.javaClass.simpleName)
            }
            sleep(props.pollInterval)
        }
    }

    private fun execute(job: ClaimedJob) {
        val handler = handlers.require(job.type)
        val ctx = JobContext(job.id, job.userId, job.type, job.attempt, job.maxAttempts, job.payload, job.worker, store)
        try {
            if (ctx.isCancelled()) throw JobCancelledException()
            val result = handler.handle(ctx)
            if (ctx.isCancelled()) throw JobCancelledException()
            wrote(store.markSucceeded(job, result), job)
        } catch (e: JobCancelledException) {
            finishCancel(job)
        } catch (e: JobLockLostException) {
            log.warn("job {} lost its lock on attempt {}", job.id, job.attempt)
        } catch (e: JobPermanentException) {
            wrote(store.markFailed(job, e.code, e.message ?: e.code), job)
        } catch (e: InterruptedException) {
            if (!runtime.isRunning()) store.releaseForShutdown(job) else retryOrFail(job, e)
        } catch (e: Exception) {
            retryOrFail(job, e)
        }
    }

    private fun wrote(outcome: WriteOutcome, job: ClaimedJob) {
        when (outcome) {
            WriteOutcome.APPLIED -> {
                log.info("job {} {} attempt {}/{} terminal", job.id, job.type, job.attempt, job.maxAttempts)
                record(job, store.statusOf(job.id)?.name ?: "SUCCEEDED")
                finalizer.run(job.id)
            }
            WriteOutcome.CANCELLED -> finishCancel(job)
            WriteOutcome.LOST -> log.warn("job {} write lost the lock", job.id)
        }
    }

    private fun finishCancel(job: ClaimedJob) {
        if (store.markCancelled(job)) {
            log.info("job {} cancelled on attempt {}", job.id, job.attempt)
            record(job, "CANCELLED")
            finalizer.run(job.id)
        }
    }

    private fun retryOrFail(job: ClaimedJob, error: Exception) {
        val message = (error.message ?: error.javaClass.simpleName).take(500)
        val logged = error.javaClass.simpleName
        try {
            if (store.isCancelRequested(job.id, job.worker)) {
                finishCancel(job)
                return
            }
        } catch (_: JobLockLostException) {
            return
        } catch (_: JobCancelledException) {
            finishCancel(job)
            return
        }
        if (job.attempt >= job.maxAttempts) {
            log.info("job {} failed after {}/{} ({})", job.id, job.attempt, job.maxAttempts, logged)
            wrote(store.markFailed(job, "JOB_FAILED", message), job)
            return
        }
        val delay = JobBackoff.delay(job.attempt, props.retryBase, props.retryCap, ThreadLocalRandom.current().nextDouble())
        val retryMessage = "attempt ${job.attempt} failed; retrying"
        log.info("job {} {} ({}); next attempt after {}", job.id, retryMessage, logged, delay)
        when (store.requeue(job, Instant.now(clock).plus(delay), retryMessage)) {
            WriteOutcome.APPLIED -> Unit
            WriteOutcome.CANCELLED -> finishCancel(job)
            WriteOutcome.LOST -> log.warn("job {} could not be requeued", job.id)
        }
    }

    private fun record(job: ClaimedJob, outcome: String) {
        val row = store.find(job.id) ?: return
        val start = row.startedAt ?: row.createdAt
        val end = row.finishedAt ?: clock.instant()
        val latency = Duration.between(start, end).toMillis().coerceAtLeast(0)
        metrics.recordJob(job.type.name, outcome, latency)
    }

    private fun sleep(duration: Duration) {
        val stepMs = 50L
        var left = duration.toMillis()
        while (left > 0 && runtime.isRunning()) {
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
