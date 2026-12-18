package dev.havlicek.studyguide.intake

import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Deletes temp directories older than [UploadProperties.sweepAge]. [start] runs one pass immediately
 * so a crash (the process died before onFinally) does not leave originals on disk until the first tick.
 * The same [sweep] runs on the schedule after that.
 */
@Component
class UploadTempSweeper(
    private val storage: UploadStorage,
    private val documents: DocumentStore,
    private val props: UploadProperties,
    private val clock: Clock,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    override fun start() {
        if (!props.sweeperEnabled) {
            log.info("Upload temp sweeper disabled")
            return
        }
        if (!running.compareAndSet(false, true)) return
        try {
            storage.ensureBase()
            sweep()
        } catch (e: Exception) {
            log.error("upload temp startup sweep failed ({})", e.javaClass.simpleName)
        }
        val worker = Thread.ofVirtual().name("upload-temp-sweeper").unstarted { loop() }
        thread = worker
        worker.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        thread?.join(2_000)
        thread = null
    }

    override fun isRunning(): Boolean = running.get()

    fun sweep(now: Instant = clock.instant()) {
        val removed = storage.deleteOlderThan(now.minus(props.sweepAge))
        removed.forEach { documents.markOriginalDeleted(it) }
        if (removed.isNotEmpty()) log.info("removed {} expired upload directories", removed.size)
    }

    private fun loop() {
        while (running.get()) {
            if (!sleep(props.sweepInterval)) return
            if (!running.get()) return
            try {
                sweep()
            } catch (e: Exception) {
                log.error("upload temp sweep failed ({})", e.javaClass.simpleName)
            }
        }
    }

    private fun sleep(duration: Duration): Boolean {
        var left = duration.toMillis()
        while (left > 0 && running.get()) {
            try {
                Thread.sleep(min(200L, left))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            left -= 200
        }
        return running.get()
    }
}
