package dev.havlicek.studyguide.llm

import com.openai.core.http.Headers
import com.openai.errors.BadRequestException
import com.openai.errors.InternalServerException
import com.openai.errors.OpenAIIoException
import com.openai.models.responses.ResponseUsage
import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.usage.JobUsage
import dev.havlicek.studyguide.usage.LlmUsageStore
import dev.havlicek.studyguide.usage.NewLlmUsage
import dev.havlicek.studyguide.usage.UsageSummary
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.observation.ChatModelObservationContext
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import reactor.core.publisher.Flux
import reactor.core.scheduler.Schedulers
import java.math.BigDecimal
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LlmGatewayTest {
    private val user = UUID.randomUUID()
    private val store = RecordingStore()
    private val props = LlmProperties(safetyIdentifierSalt = "salt")
    private val costs = CostCalculator(props)
    private val recorder = LlmUsageRecorder(store, costs, props)
    private val guard = LlmGuard(store, props, Clock.systemUTC())

    @Test
    fun `a call is booked once with cached and reasoning tokens and the safety identifier`() {
        val model = ScriptedChatModel { response(input = 1000, cached = 200, output = 50, reasoning = 40, text = "ok") }
        val gateway = gateway(model)
        val result = gateway.complete(request())
        assertEquals(1, store.rows.size)
        val row = store.rows.single()
        assertEquals(1000, row.inputTokens)
        assertEquals(200, row.cachedTokens)
        assertEquals(50, row.outputTokens)
        assertEquals(40, row.reasoningTokens)
        assertEquals(BigDecimal("0.000107"), row.costUsd)
        assertEquals(LlmDefaults.LUNA, row.model)
        assertEquals("none", row.effort)
        assertEquals(LlmJob.GRADE, row.operation)
        assertEquals(Plan.FREE, row.plan)
        assertEquals(LlmEnvironment.DEV, row.environment)
        assertEquals(result.costUsd, row.costUsd)
        assertEquals(result.usage.reasoningTokens, row.reasoningTokens)
        assertEquals("ok", result.text)
        val options = model.prompts.single().options as OpenAiResponsesChatOptions
        assertEquals(LlmDefaults.LUNA, options.model)
        assertEquals("none", options.reasoningEffort)
        assertEquals(2048, options.maxOutputTokens)
        assertEquals(Duration.ofSeconds(60), options.timeout)
        assertEquals(safetyIdentifier(user, "salt"), options.safetyIdentifier)
        assertEquals(64, options.safetyIdentifier!!.length)
        assertFalse(options.safetyIdentifier!!.contains(user.toString()))
    }

    @Test
    fun `an observing model and the gateway together still write one row`() {
        val registry = ObservationRegistry.create()
        registry.observationConfig().observationHandler(LlmUsageObservationHandler(recorder))
        val model = ObservingChatModel(registry) { response(10, 0, 4, 1, "pong") }
        val gateway = gateway(model)
        val result = gateway.complete(request(job = LlmJob.ASK))
        assertEquals(1, store.rows.size)
        assertEquals(10, store.rows.single().inputTokens)
        assertEquals(4, result.usage.outputTokens)
        assertEquals(1, result.usage.reasoningTokens)
        assertEquals("low", result.effort)
        assertEquals(LlmDefaults.LUNA, result.model)
    }

    @Test
    fun `timeout and upstream 503 map to ProblemDetail codes and book a zero row`() {
        val model = ScriptedChatModel { throw TimeoutException("timed out while reading the note") }
        val gateway = gateway(model)
        val timeout = assertFailsWith<ApiException> { gateway.complete(request()) }
        assertEquals(ErrorCode.LLM_TIMEOUT, timeout.code)
        assertEquals(504, timeout.code.status.value())
        assertFalse(timeout.message!!.contains("note"))
        assertEquals(1, store.rows.size)
        assertEquals(0, store.rows.single().inputTokens)
        assertEquals(0, store.rows.single().outputTokens)
        assertEquals(0, BigDecimal.ZERO.compareTo(store.rows.single().costUsd))

        model.next = { throw OpenAIIoException("read", SocketTimeoutException("the prompt was huge")) }
        val wrapped = assertFailsWith<ApiException> { gateway.complete(request()) }
        assertEquals(ErrorCode.LLM_TIMEOUT, wrapped.code)
        assertFalse(wrapped.message!!.contains("prompt"))

        model.next = { throw serverError(503) }
        val unavailable = assertFailsWith<ApiException> { gateway.complete(request()) }
        assertEquals(ErrorCode.LLM_UNAVAILABLE, unavailable.code)
        assertEquals(503, unavailable.code.status.value())
        assertEquals(3, store.rows.size)
        assertTrue(store.rows.all { it.userId == user })

        model.next = { throw BadRequestException.builder().headers(Headers.builder().build()).build() }
        val rejected = assertFailsWith<ApiException> { gateway.complete(request()) }
        assertEquals(ErrorCode.LLM_BAD_RESPONSE, rejected.code)
        assertTrue(generateSequence(rejected as Throwable) { it.cause }.any { it is BadRequestException })
        assertEquals(4, store.rows.size)
    }

    @Test
    fun `a refused call writes no ledger row`() {
        val store = ProbingStore()
        val model = ScriptedChatModel { error("model must not be called") }
        val gateway = gateway(model, LlmGuard(store, LlmProperties(enabled = false), Clock.systemUTC()))
        // recorder points at the other store; the guard throws first, so neither is written
        assertEquals(ErrorCode.LLM_DISABLED, assertFailsWith<ApiException> { gateway.complete(request()) }.code)
        assertEquals(0, this.store.rows.size)
        assertEquals(emptyList(), store.calls)
    }

    @Test
    fun `a stream is booked once and a failed stream is zeros`() {
        val calls = AtomicInteger()
        val model = ScriptedChatModel { response(8, 2, 3, 0, "s") }
        model.streamNext = { prompt ->
            model.prompts += prompt
            if (calls.incrementAndGet() == 1) Flux.just(response(8, 2, 3, 0, "s")) else Flux.error(TimeoutException("slow"))
        }
        val gateway = gateway(model)
        val text = gateway.stream(request()).map { it.result!!.output.text ?: "" }.blockLast(Duration.ofSeconds(5))
        assertEquals("s", text)
        assertEquals(1, store.rows.size)
        assertEquals(8, store.rows.single().inputTokens)
        assertEquals(2, store.rows.single().cachedTokens)

        val error = assertFailsWith<ApiException> { gateway.stream(request()).blockLast(Duration.ofSeconds(5)) }
        assertEquals(ErrorCode.LLM_TIMEOUT, error.code)
        assertEquals(2, store.rows.size)
        assertEquals(0, store.rows.last().outputTokens)
        assertEquals(0, store.rows.last().inputTokens)
    }

    @Test
    fun `a refused stream throws before the model is subscribed and writes no row`() {
        var subscribed = false
        val model = ScriptedChatModel { response(1, 0, 1, 0, "x") }
        model.streamNext = {
            subscribed = true
            Flux.just(response(1, 0, 1, 0, "x"))
        }
        val gateway = gateway(model, LlmGuard(store, LlmProperties(enabled = false), Clock.systemUTC()))
        val disabled = assertFailsWith<ApiException> { gateway.stream(request()) }
        assertEquals(ErrorCode.LLM_DISABLED, disabled.code)
        assertEquals(503, disabled.code.status.value())
        assertFalse(subscribed)
        assertEquals(0, store.rows.size)
    }

    @Test
    fun `a stream does not touch the caller thread's call ticket when completion hops threads`() {
        val model = ScriptedChatModel { response(4, 1, 2, 0, "hi") }
        model.streamNext = {
            Flux.just(response(4, 1, 2, 0, "hi")).subscribeOn(Schedulers.boundedElastic())
        }
        val gateway = gateway(model)
        val mine = CallTicket(user, null, LlmJob.GRADE, Plan.FREE, LlmDefaults.LUNA, "none")
        CallTicketHolder.set(mine)
        try {
            val text = gateway.stream(request()).map { it.result?.output?.text.orEmpty() }.blockLast(Duration.ofSeconds(5))
            assertEquals("hi", text)
            assertSame(mine, CallTicketHolder.get())
        } finally {
            CallTicketHolder.clear()
        }
        // doFinally records on the scheduler thread after the terminal signal reaches blockLast.
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (store.rows.size < 1 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(1, store.rows.size)
        assertEquals(4, store.rows.single().inputTokens)
        assertEquals(2, store.rows.single().outputTokens)
    }

    @Test
    fun `cancelling a stream books one row with the usage seen so far`() {
        val model = ScriptedChatModel { response(1, 0, 1, 0, "x") }
        model.streamNext = {
            Flux.create { sink ->
                sink.onCancel { }
                sink.next(response(9, 1, 4, 0, "a"))
            }
        }
        val gateway = gateway(model)
        val disposable = gateway.stream(request()).subscribe()
        disposable.dispose()
        assertEquals(1, store.rows.size)
        assertEquals(9, store.rows.single().inputTokens)
        assertEquals(1, store.rows.single().cachedTokens)
        assertEquals(4, store.rows.single().outputTokens)
        assertEquals(LlmJob.GRADE, store.rows.single().operation)
    }

    @Test
    fun `an embedding call is booked as EMBED at the embedding price and does not log the text`() {
        val secret = "chloroplast-secret-text"
        val seen = mutableListOf<String>()
        val client = EmbeddingClient { texts, model, _, _ ->
            seen += model
            assertEquals(listOf(secret), texts)
            EmbeddingBatch(listOf(FloatArray(EMBEDDING_DIMENSIONS) { 0.01f }), 1_000_000)
        }
        val gateway = gateway(ScriptedChatModel { error("chat model must not be called") }, embeddings = client)
        val result = gateway.embed(EmbedRequest(user, Plan.PRO, listOf(secret)))
        assertEquals(LlmDefaults.EMBEDDING, seen.single())
        assertEquals(LlmDefaults.EMBEDDING, result.model)
        assertEquals(Plan.PRO, result.plan)
        assertEquals(1_000_000, result.usage.inputTokens)
        assertEquals(0, result.usage.outputTokens)
        assertEquals(0, BigDecimal("0.02").compareTo(result.costUsd))
        val row = store.rows.single()
        assertEquals(LlmJob.EMBED, row.operation)
        assertEquals(Plan.PRO, row.plan)
        assertEquals(LlmDefaults.EMBEDDING, row.model)
        assertEquals(null, row.effort)
        assertEquals(1_000_000, row.inputTokens)
        assertEquals(0, row.outputTokens)
        assertEquals(0, BigDecimal("0.02").compareTo(row.costUsd))
    }

    @Test
    fun `a hash embedding is booked as model hash with zero tokens and zero cost`() {
        val gateway = gateway(
            ScriptedChatModel { error("chat model must not be called") },
            embeddings = HashEmbeddingClient(),
        )
        val result = gateway.embed(EmbedRequest(user, Plan.FREE, listOf("photosynthesis")))
        assertEquals(HashEmbeddingClient.MODEL, result.model)
        assertEquals(0, result.usage.inputTokens)
        assertEquals(0, result.usage.outputTokens)
        assertEquals(0, BigDecimal.ZERO.compareTo(result.costUsd))
        val row = store.rows.single()
        assertEquals(LlmJob.EMBED, row.operation)
        assertEquals("hash", row.model)
        assertEquals(0, row.inputTokens)
        assertEquals(0, BigDecimal.ZERO.compareTo(row.costUsd))
    }

    @Test
    fun `the kill switch refuses an embedding before the client is called`() {
        val called = java.util.concurrent.atomic.AtomicBoolean(false)
        val client = EmbeddingClient { _, _, _, _ ->
            called.set(true)
            error("embed must not be called")
        }
        val gateway = gateway(
            ScriptedChatModel { error("chat model must not be called") },
            LlmGuard(store, props.copy(enabled = false), Clock.systemUTC()),
            client,
        )
        val error = assertFailsWith<ApiException> {
            gateway.embed(EmbedRequest(user, Plan.FREE, listOf("notes")))
        }
        assertEquals(ErrorCode.LLM_DISABLED, error.code)
        assertFalse(called.get())
        assertEquals(0, store.rows.size)
    }

    private fun request(job: LlmJob = LlmJob.GRADE) = LlmRequest(user, Plan.FREE, job, userText = "Reply with the single word pong.")

    private fun gateway(
        model: ChatModel,
        guard: LlmGuard = this.guard,
        embeddings: EmbeddingClient = EmbeddingClient { _, _, _, _ -> error("embed is not used") },
    ) = LlmGateway(
        model,
        ModelProfiles(props),
        guard,
        recorder,
            props,
            OcrTransport { error("ocr not used") },
            embeddings,
            tools.jackson.databind.json.JsonMapper.builder().build(),
        )
}

internal class RecordingStore : LlmUsageStore {
    val rows = mutableListOf<NewLlmUsage>()
    override fun record(row: NewLlmUsage) { rows += row }
    override fun globalCostUsd(from: Instant, to: Instant) = rows.fold(BigDecimal.ZERO) { acc, row -> acc + row.costUsd }
    override fun userCostUsd(userId: UUID, from: Instant, to: Instant) =
        rows.filter { it.userId == userId }.fold(BigDecimal.ZERO) { acc, row -> acc + row.costUsd }
    override fun devEvalCostUsd() = rows.filter { it.environment == LlmEnvironment.DEV || it.environment == LlmEnvironment.EVAL }
        .fold(BigDecimal.ZERO) { acc, row -> acc + row.costUsd }
    override fun summary(userId: UUID, from: Instant, to: Instant) = UsageSummary()
    override fun forJob(jobId: UUID): JobUsage {
        val matched = rows.filter { it.jobId == jobId }
        return JobUsage(
            calls = matched.size,
            inputTokens = matched.sumOf { it.inputTokens.toLong() },
            outputTokens = matched.sumOf { it.outputTokens.toLong() },
            costUsd = matched.fold(BigDecimal.ZERO.setScale(6)) { acc, row -> acc + row.costUsd },
            latencyMs = matched.sumOf { it.latencyMs.toLong() },
        )
    }
}

class ScriptedChatModel(var next: (Prompt) -> ChatResponse) : ChatModel {
    val prompts = mutableListOf<Prompt>()
    var streamNext: ((Prompt) -> Flux<ChatResponse>)? = null
    override fun call(prompt: Prompt): ChatResponse {
        prompts += prompt
        return next(prompt)
    }
    override fun stream(prompt: Prompt): Flux<ChatResponse> = streamNext?.invoke(prompt) ?: Flux.defer {
        prompts += prompt
        Flux.just(next(prompt))
    }
}

internal class ObservingChatModel(
    private val registry: ObservationRegistry,
    private val next: (Prompt) -> ChatResponse,
) : ChatModel {
    override fun call(prompt: Prompt): ChatResponse {
        val context = ChatModelObservationContext.builder().prompt(prompt).provider("openai").build()
        return Observation.createNotStarted("gen_ai.client.operation", { context }, registry).observe<ChatResponse> {
            val response = next(prompt)
            context.setResponse(response)
            response
        }
    }
}

private fun serverError(status: Int): InternalServerException =
    InternalServerException.builder().statusCode(status).headers(Headers.builder().build()).build()

fun response(input: Int, cached: Int, output: Int, reasoning: Int, text: String): ChatResponse {
    val native = ResponseUsage.builder()
        .inputTokens(input.toLong())
        .outputTokens(output.toLong())
        .totalTokens((input + output).toLong())
        .inputTokensDetails(
            ResponseUsage.InputTokensDetails.builder().cachedTokens(cached.toLong()).cacheWriteTokens(0).build(),
        )
        .outputTokensDetails(ResponseUsage.OutputTokensDetails.builder().reasoningTokens(reasoning.toLong()).build())
        .build()
    val usage = DefaultUsage(input, output, input + output, native, cached.toLong(), 0L)
    return ChatResponse(
        listOf(Generation(AssistantMessage(text))),
        ChatResponseMetadata.builder().model("gpt-6-luna-dated").usage(usage).build(),
    )
}
