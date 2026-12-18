package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmProperties
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.LlmUsageRecorder
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.llm.OcrTransport
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.ScriptedChatModel
import dev.havlicek.studyguide.llm.response
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExplainSessionTest {
    private val user = UUID.randomUUID()
    private val document = UUID.randomUUID()
    private val json = JsonMapper.builder().build()
    private val props = LlmProperties(safetyIdentifierSalt = "salt")
    private val costs = CostCalculator(props)

    @Test
    fun `deltas are followed by one done event and one ledger row`() {
        val model = scripted { prompt ->
            Flux.just(response(8, 1, 3, 0, "Chloroplasts "), response(8, 1, 5, 0, "capture light."))
        }
        val sink = RecordingSink()
        session(model, sink).start()
        assertEquals(listOf("delta:Chloroplasts ", "delta:capture light.", "done"), sink.events)
        val usage = sink.usage!!
        assertEquals("gpt-6-luna", usage.model)
        assertEquals(8, usage.inputTokens)
        assertEquals(5, usage.outputTokens)
        assertTrue(usage.ttftMs >= 0)
        assertTrue(usage.latencyMs >= usage.ttftMs)
        assertEquals(1, model.store.rows.size)
        assertEquals(LlmJob.EXPLAIN, model.store.rows.single().operation)
        assertEquals(8, model.store.rows.single().inputTokens)
        assertEquals(5, model.store.rows.single().outputTokens)
    }

    @Test
    fun `a client disconnect cancels the upstream flux and books one row`() {
        val cancelled = AtomicBoolean(false)
        val model = scripted {
            Flux.create { sink ->
                sink.onCancel { cancelled.set(true) }
                sink.next(response(9, 0, 4, 0, "Hello"))
            }
        }
        val sink = RecordingSink()
        session(model, sink).start()
        assertEquals(listOf("delta:Hello"), sink.events)
        sink.clientGone()
        assertTrue(cancelled.get())
        assertEquals(1, model.store.rows.size)
        assertEquals(9, model.store.rows.single().inputTokens)
        assertEquals(4, model.store.rows.single().outputTokens)
        assertTrue(sink.events.none { it.startsWith("done") })
    }

    @Test
    fun `a send failure cancels the upstream flux and books one row`() {
        val cancelled = CountDownLatch(1)
        val model = scripted {
            Flux.create { sink ->
                sink.onCancel { cancelled.countDown() }
                sink.next(response(6, 0, 2, 0, "Hello"))
            }
        }
        val sink = RecordingSink(failDelta = true)
        session(model, sink).start()
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
        assertEquals(1, model.store.rows.size)
        assertEquals(6, model.store.rows.single().inputTokens)
        assertTrue(sink.events.none { it.startsWith("done") || it.startsWith("delta") })
    }

    @Test
    fun `a failed stream sends one error event and one zero ledger row`() {
        val model = scripted { Flux.error(TimeoutException("slow note")) }
        val sink = RecordingSink()
        session(model, sink).start()
        assertEquals(listOf("error:LLM_TIMEOUT"), sink.events)
        assertEquals(504, sink.problem!!.status)
        assertEquals("LLM_TIMEOUT", sink.problem!!.code)
        assertTrue(!sink.problem!!.detail.contains("note"))
        assertEquals(1, model.store.rows.size)
        assertEquals(0, model.store.rows.single().inputTokens)
        assertEquals(0, model.store.rows.single().outputTokens)
    }

    private fun session(model: WiredModel, sink: RecordingSink): ExplainSession {
        val gateway = LlmGateway(
            model.chat,
            ModelProfiles(props),
            LlmGuard(model.store, props, Clock.systemUTC()),
            LlmUsageRecorder(model.store, costs, props),
            props,
            OcrTransport { error("ocr is not used") },
            dev.havlicek.studyguide.llm.EmbeddingClient { _, _, _, _ -> error("embed is not used") },
            json,
        )
        val flux = gateway.stream(LlmRequest(user, Plan.FREE, LlmJob.EXPLAIN, userText = "Explain the note."))
        val profile = ModelProfiles(props).resolve(LlmJob.EXPLAIN, Plan.FREE)
        return ExplainSession(flux, profile, costs, document, user, sink)
    }

    private fun scripted(stream: (org.springframework.ai.chat.prompt.Prompt) -> Flux<org.springframework.ai.chat.model.ChatResponse>): WiredModel {
        val chat = ScriptedChatModel { response(1, 0, 1, 0, "unused") }
        chat.streamNext = stream
        return WiredModel(chat, dev.havlicek.studyguide.study.MemoryUsageStore())
    }

    private class WiredModel(val chat: ScriptedChatModel, val store: MemoryUsageStore)
}

private class RecordingSink(private val failDelta: Boolean = false) : ExplainSink {
    val events = mutableListOf<String>()
    var usage: ExplainUsage? = null
    var problem: ExplainProblem? = null
    private val gone = AtomicReference<(() -> Unit)?>(null)

    override fun delta(text: String) {
        if (failDelta) throw IOException("client gone")
        events += "delta:$text"
    }

    override fun done(body: Any) {
        this.usage = body as ExplainUsage
        events += "done"
    }

    override fun failure(problem: ExplainProblem) {
        this.problem = problem
        events += "error:${problem.code}"
    }

    override fun onClientGone(action: () -> Unit) {
        gone.set(action)
    }

    fun clientGone() {
        gone.get()?.invoke()
    }
}

/** Ledger stand-in shared with the session tests. Not the generator's private store. */
internal class MemoryUsageStore : dev.havlicek.studyguide.usage.LlmUsageStore {
    val rows = mutableListOf<dev.havlicek.studyguide.usage.NewLlmUsage>()
    override fun record(row: dev.havlicek.studyguide.usage.NewLlmUsage) { rows += row }
    override fun globalCostUsd(from: java.time.Instant, to: java.time.Instant) = java.math.BigDecimal.ZERO
    override fun userCostUsd(userId: UUID, from: java.time.Instant, to: java.time.Instant) = java.math.BigDecimal.ZERO
    override fun devEvalCostUsd() = java.math.BigDecimal.ZERO
    override fun summary(userId: UUID, from: java.time.Instant, to: java.time.Instant) = dev.havlicek.studyguide.usage.UsageSummary()
    override fun forJob(jobId: UUID) = dev.havlicek.studyguide.usage.JobUsage()
}
