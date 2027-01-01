package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.ModelProfile
import dev.havlicek.studyguide.llm.toTokens
import dev.havlicek.studyguide.study.ExplainSink
import dev.havlicek.studyguide.study.ExplainStreams
import dev.havlicek.studyguide.study.SseExplainSink
import dev.havlicek.studyguide.study.clientGone
import dev.havlicek.studyguide.study.explainProblem
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import reactor.core.Disposable
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Subscribes to an ask flux. A fallback [preamble] is the first delta (the "NOT from your notes" label)
 * and [citations] is empty in that case. Cancelling the client disposes the subscription. The gateway
 * writes the ledger row; this class does not write a second one. The question and the quotes are not logged.
 */
class AskSession(
    private val flux: Flux<ChatResponse>,
    private val profile: ModelProfile,
    private val costs: CostCalculator,
    private val userId: UUID,
    private val citations: List<AskCitation>,
    private val preamble: String?,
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
        if (preamble != null) {
            ttft = elapsed(startedNanos)
            log.info("ask stream user={} model={} ttftMs={} citations={}", userId, profile.model, ttft, citations.size)
            try {
                sink.delta(preamble)
            } catch (e: Exception) {
                if (e is IOException || clientGone(e)) {
                    cancelUpstream()
                    return
                }
                throw e
            }
        }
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
                    log.info("ask stream user={} model={} ttftMs={} citations={}", userId, profile.model, ttft, citations.size)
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
                log.warn("ask stream failed user={} code={} ({})", userId, problem.code, error.javaClass.name)
                try {
                    sink.failure(problem)
                } catch (_: Exception) {
                    // The client already left. The gateway still records the row.
                }
            },
            {
                if (!closed.compareAndSet(false, true)) return@subscribe
                val latency = elapsed(startedNanos)
                val done = AskDone(
                    model = profile.model,
                    inputTokens = input,
                    outputTokens = output,
                    costUsd = costs.costUsd(profile.model, input, cached, output),
                    latencyMs = latency,
                    ttftMs = ttft ?: latency,
                    citations = citations,
                )
                try {
                    sink.done(done)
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

object AskStreams {
    fun open(
        flux: Flux<ChatResponse>,
        profile: ModelProfile,
        costs: CostCalculator,
        json: JsonMapper,
        userId: UUID,
        citations: List<AskCitation>,
        preamble: String?,
    ): SseEmitter {
        val emitter = SseEmitter(ExplainStreams.TIMEOUT.toMillis())
        val sink = SseExplainSink(emitter, json)
        val session = AskSession(flux, profile, costs, userId, citations, preamble, sink)
        emitter.onCompletion { sink.signalClientGone() }
        emitter.onTimeout { sink.signalClientGone() }
        emitter.onError { sink.signalClientGone() }
        Thread.ofVirtual().name("ask-$userId").start { session.start() }
        return emitter
    }
}
