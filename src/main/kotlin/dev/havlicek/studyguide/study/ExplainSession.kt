package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.api.UpstreamErrors
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.ModelProfile
import dev.havlicek.studyguide.llm.toTokens
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.http.MediaType
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import reactor.core.Disposable
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Final `done` payload. Token counts match the ledger row written for this stream. */
data class ExplainUsage(
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val ttftMs: Int,
)

/** `error` event body. Same fields as a ProblemDetail, without an instance URI. */
data class ExplainProblem(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String,
    val code: String,
)

/**
 * Where explanation events go. [delta] throws [IOException] when the client is gone.
 * [onClientGone] is invoked for a disconnect, a timeout, or a failed send, including one that
 * happened before [onClientGone] was registered.
 */
interface ExplainSink {
    fun delta(text: String)
    fun done(usage: ExplainUsage)
    fun failure(problem: ExplainProblem)
    fun onClientGone(action: () -> Unit)
}

/**
 * Subscribes to an explanation flux and forwards deltas. Cancelling the client disposes the
 * subscription, which cancels the upstream model call. The gateway writes the ledger row from
 * that terminal signal; this class does not write a second one.
 */
class ExplainSession(
    private val flux: Flux<ChatResponse>,
    private val profile: ModelProfile,
    private val costs: CostCalculator,
    private val documentId: UUID,
    private val userId: UUID,
    private val sink: ExplainSink,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val closed = AtomicBoolean(false)
    private val subscription = AtomicReference<Disposable?>(null)

    fun start() {
        val startedNanos = System.nanoTime()
        sink.onClientGone { cancelUpstream() }
        var input = 0
        var cached = 0
        var output = 0
        var ttft: Int? = null
        val disposable = flux.subscribe(
            { response ->
                if (closed.get()) return@subscribe
                val tokens = response.metadata.usage.toTokens()
                if (tokens.inputTokens > 0 || tokens.outputTokens > 0 || tokens.cachedTokens > 0) {
                    input = tokens.inputTokens
                    cached = tokens.cachedTokens
                    output = tokens.outputTokens
                }
                val text = response.result?.output?.text.orEmpty()
                if (text.isEmpty()) return@subscribe
                if (ttft == null) {
                    ttft = elapsed(startedNanos)
                    log.info(
                        "explain stream document={} user={} model={} ttftMs={}",
                        documentId, userId, profile.model, ttft,
                    )
                }
                try {
                    sink.delta(text)
                } catch (e: Exception) {
                    if (e is IOException || clientGone(e)) cancelUpstream() else throw e
                }
            },
            { error ->
                if (!closed.compareAndSet(false, true)) return@subscribe
                val problem = explainProblem(error)
                log.warn(
                    "explain stream failed document={} user={} code={} ({})",
                    documentId, userId, problem.code, error.javaClass.name,
                )
                try {
                    sink.failure(problem)
                } catch (_: Exception) {
                    // The client already left. The gateway still records the row.
                }
            },
            {
                if (!closed.compareAndSet(false, true)) return@subscribe
                val latency = elapsed(startedNanos)
                val usage = ExplainUsage(
                    model = profile.model,
                    inputTokens = input,
                    outputTokens = output,
                    costUsd = costs.costUsd(profile.model, input, cached, output),
                    latencyMs = latency,
                    ttftMs = ttft ?: latency,
                )
                try {
                    sink.done(usage)
                } catch (_: Exception) {
                    // The client left on the last chunk. The gateway still records the row.
                }
            },
        )
        subscription.set(disposable)
        if (closed.get()) disposable.dispose()
    }

    private fun cancelUpstream() {
        closed.set(true)
        subscription.get()?.dispose()
    }

    private fun elapsed(startedNanos: Long): Int = ((System.nanoTime() - startedNanos) / 1_000_000L).toInt().coerceAtLeast(0)
}

/** SSE adapter. A normal completion does not count as the client going away. */
class SseExplainSink(
    private val emitter: SseEmitter,
    private val json: JsonMapper,
) : ExplainSink {
    private val finishedLocally = AtomicBoolean(false)
    private val gone = AtomicBoolean(false)
    private val onGone = AtomicReference<(() -> Unit)?>(null)

    fun signalClientGone() {
        if (finishedLocally.get()) return
        gone.set(true)
        onGone.get()?.invoke()
    }

    override fun delta(text: String) {
        send("delta", mapOf("text" to text))
    }

    override fun done(usage: ExplainUsage) {
        try {
            send("done", usage)
        } finally {
            finish()
        }
    }

    override fun failure(problem: ExplainProblem) {
        try {
            send("error", problem)
        } finally {
            finish()
        }
    }

    override fun onClientGone(action: () -> Unit) {
        onGone.set(action)
        if (gone.get()) action()
    }

    private fun finish() {
        finishedLocally.set(true)
        try {
            emitter.complete()
        } catch (_: Exception) {
            // Already completed, or the client is gone.
        }
    }

    private fun send(event: String, body: Any) {
        try {
            emitter.send(
                SseEmitter.event()
                    .name(event)
                    .data(json.writeValueAsString(body), MediaType.APPLICATION_JSON),
            )
        } catch (e: Exception) {
            if (e is IOException || clientGone(e)) throw IOException("client gone")
            throw e
        }
    }
}

internal fun explainProblem(error: Throwable): ExplainProblem {
    val api = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.filterIsInstance<ApiException>().firstOrNull()
    if (api != null) return problem(api.code, api.message ?: api.code.title)
    val upstream = UpstreamErrors.classify(error)
    if (upstream != null) return problem(upstream.code, upstream.detail)
    return problem(ErrorCode.INTERNAL_ERROR, "Something went wrong on our side.")
}

private fun problem(code: ErrorCode, detail: String): ExplainProblem {
    val body = code.problem(detail)
    return ExplainProblem(
        type = body.type.toString(),
        title = body.title ?: code.title,
        status = body.status,
        detail = body.detail ?: detail,
        code = code.name,
    )
}

internal fun clientGone(error: Throwable): Boolean {
    var current: Throwable? = error
    while (current != null) {
        if (current is IOException) return true
        if (current.javaClass.name.endsWith("AsyncRequestNotUsableException")) return true
        current = current.cause
    }
    return false
}

object ExplainStreams {
    val TIMEOUT: Duration = Duration.ofMinutes(3)

    fun open(
        flux: Flux<ChatResponse>,
        profile: ModelProfile,
        costs: CostCalculator,
        json: JsonMapper,
        documentId: UUID,
        userId: UUID,
    ): SseEmitter {
        val emitter = SseEmitter(TIMEOUT.toMillis())
        val sink = SseExplainSink(emitter, json)
        val session = ExplainSession(flux, profile, costs, documentId, userId, sink)
        emitter.onCompletion { sink.signalClientGone() }
        emitter.onTimeout { sink.signalClientGone() }
        emitter.onError { sink.signalClientGone() }
        Thread.ofVirtual().name("explain-$documentId").start {
            session.start()
        }
        return emitter
    }
}
