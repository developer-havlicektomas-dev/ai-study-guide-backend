package dev.havlicek.studyguide.jobs

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Duration
import java.util.UUID
import kotlin.math.min

@RestController
@RequestMapping("/api/v1/jobs")
class JobController(
    private val jobs: JobService,
    private val store: JobStore,
    private val stream: JobEventStream,
) {
    @GetMapping("/{id}")
    fun get(caller: CurrentCaller, @PathVariable id: UUID): JobView = jobs.get(caller.userId, id)

    /**
     * Ordered events for this job. `id:` is [job_event.seq], so a reconnect sends `Last-Event-ID` and
     * receives only what it has not seen. The stream ends after a terminal event. A comment line
     * (`: heartbeat`) is written on its own while the job is still running.
     */
    @GetMapping("/{id}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun events(
        caller: CurrentCaller,
        @PathVariable id: UUID,
        @RequestHeader(name = "Last-Event-ID", required = false) lastEventId: String?,
        response: HttpServletResponse,
    ): SseEmitter {
        if (store.findForUser(caller.userId, id) == null) throw ApiException(ErrorCode.NOT_FOUND, "Job not found")
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache")
        response.setHeader("X-Accel-Buffering", "no")
        val after = lastEventId?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
        return stream.open(id, after)
    }

    @PostMapping("/{id}/cancel")
    fun cancel(caller: CurrentCaller, @PathVariable id: UUID): JobView = jobs.cancel(caller.userId, id)
}

/**
 * One virtual thread per subscriber, polling [JobStore.eventsAfter]. LISTEN/NOTIFY is not used:
 * a poll of a few hundred milliseconds is enough for progress, and it survives a reconnect.
 */
@org.springframework.stereotype.Component
class JobEventStream(
    private val store: JobStore,
    private val props: JobProperties,
    private val runtime: JobRuntime,
    private val json: JsonMapper,
) {
    fun open(jobId: UUID, afterSeq: Long): SseEmitter {
        val emitter = SseEmitter(STREAM_TIMEOUT.toMillis())
        emitter.onTimeout { emitter.complete() }
        Thread.ofVirtual().name("job-sse-$jobId").start {
            stream(emitter, jobId, afterSeq)
        }
        return emitter
    }

    private fun stream(emitter: SseEmitter, jobId: UUID, afterSeq: Long) {
        var last = afterSeq
        var nextHeartbeat = System.nanoTime() + props.heartbeatInterval.toNanos()
        try {
            while (runtime.isRunning()) {
                val events = store.eventsAfter(jobId, last)
                for (event in events) {
                    emitter.send(
                        SseEmitter.event()
                            .id(event.seq.toString())
                            .name(event.type.wire)
                            .data(body(event, jobId), MediaType.APPLICATION_JSON)
                    )
                    last = event.seq
                    if (event.type.terminal) {
                        emitter.complete()
                        return
                    }
                }
                if (events.isEmpty()) {
                    val status = store.statusOf(jobId)
                    if (status == null || status.terminal) {
                        emitter.complete()
                        return
                    }
                }
                val now = System.nanoTime()
                if (now >= nextHeartbeat) {
                    emitter.send(SseEmitter.event().comment("heartbeat"))
                    nextHeartbeat = now + props.heartbeatInterval.toNanos()
                }
                sleep(props.eventPollInterval)
            }
            emitter.complete()
        } catch (e: Exception) {
            if (!clientGone(e)) emitter.completeWithError(e)
        }
    }

    private fun body(event: StoredEvent, jobId: UUID): String {
        val node = json.createObjectNode()
        node.put("seq", event.seq)
        node.put("type", event.type.wire)
        event.progress?.let { node.put("progress", it) }
        event.message?.let { node.put("message", it) }
        if (event.type.terminal) {
            val job = store.find(jobId)
            if (job?.result != null) node.set("result", job.result)
            if (job?.error != null) node.set("error", job.error)
        }
        return json.writeValueAsString(node)
    }

    private fun sleep(duration: Duration) {
        var left = duration.toMillis()
        while (left > 0 && runtime.isRunning()) {
            Thread.sleep(min(50L, left))
            left -= 50
        }
    }

    private fun clientGone(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is IOException) return true
            if (current.javaClass.name.endsWith("AsyncRequestNotUsableException")) return true
            current = current.cause
        }
        return false
    }

    companion object {
        private val STREAM_TIMEOUT: Duration = Duration.ofHours(6)
    }
}
