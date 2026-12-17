package dev.havlicek.studyguide.llm

import com.openai.errors.OpenAIInvalidDataException
import com.openai.models.responses.ResponseUsage
import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.api.UpstreamErrors
import dev.havlicek.studyguide.usage.LlmUsageStore
import dev.havlicek.studyguide.usage.NewLlmUsage
import dev.havlicek.studyguide.privacy.OpsMetrics
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.client.AdvisorParams
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.Usage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** What one gateway call is allowed to know about the caller. The text never leaves this object into a log or an error. */
data class LlmRequest(
    val userId: UUID,
    val plan: Plan,
    val job: LlmJob,
    val userText: String,
    val systemText: String? = null,
    val jobId: UUID? = null,
)

data class TokenUsage(
    val inputTokens: Int = 0,
    val cachedTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
)

/**
 * Texts to embed. [toString] omits them: a question and a note chunk are both private.
 * [jobId] is the EMBED_DOCUMENT job when the call comes from the worker, and null for a question.
 */
data class EmbedRequest(
    val userId: UUID,
    val plan: Plan,
    val texts: List<String>,
    val jobId: UUID? = null,
) {
    override fun toString(): String =
        "EmbedRequest(userId=$userId, plan=$plan, jobId=$jobId, count=${texts.size}, chars=${texts.sumOf { it.length }})"
}

data class EmbedResult(
    val vectors: List<FloatArray>,
    val model: String,
    val usage: TokenUsage,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val plan: Plan,
)

data class LlmResult(
    val text: String,
    val model: String,
    val effort: String?,
    val usage: TokenUsage,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val plan: Plan,
    val job: LlmJob,
)

data class StructuredLlmResult<T>(
    val entity: T?,
    val model: String,
    val effort: String?,
    val usage: TokenUsage,
    val costUsd: BigDecimal,
    val latencyMs: Int,
)

/**
 * Bookkeeping for one in-flight model call. The observation handler and the gateway share it; [recorded] makes sure
 * the ledger insert happens once even when both run.
 */
internal class CallTicket(
    val userId: UUID,
    val jobId: UUID?,
    val operation: LlmJob,
    val plan: Plan,
    val model: String,
    val effort: String?,
    private val startedNanos: Long = System.nanoTime(),
) {
    val recorded = AtomicBoolean(false)

    @Volatile var usage: TokenUsage = TokenUsage()

    @Volatile var costUsd: BigDecimal = BigDecimal.ZERO.setScale(6)

    @Volatile var latencyMs: Int = -1

    fun elapsed(): Int = synchronized(this) {
        if (latencyMs < 0) latencyMs = ((System.nanoTime() - startedNanos) / 1_000_000L).toInt().coerceAtLeast(0)
        latencyMs
    }
}

/** Set by the gateway on the calling thread; copied onto the observation context in onStart so onStop can be elsewhere. */
internal object CallTicketHolder {
    val KEY = Any()
    private val local = ThreadLocal<CallTicket>()
    fun set(ticket: CallTicket) = local.set(ticket)
    fun get(): CallTicket? = local.get()
    fun clear() = local.remove()
}

/**
 * HMAC-SHA256 hex of the user id, keyed with [salt] (`SAFETY_ID_SALT`).
 * The raw id and the email are never sent. An empty salt still uses a key, so the result is not the id.
 */
internal fun safetyIdentifier(userId: UUID, salt: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    val raw = salt.toByteArray(Charsets.UTF_8)
    val key = if (raw.isEmpty()) byteArrayOf(0) else raw
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return HexFormat.of().formatHex(mac.doFinal(userId.toString().toByteArray(Charsets.UTF_8)))
}

internal fun Usage?.toTokens(): TokenUsage {
    this ?: return TokenUsage()
    val input = promptTokens.coerceAtLeast(0)
    val output = completionTokens.coerceAtLeast(0)
    val cached = (cacheReadInputTokens ?: 0L).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    return TokenUsage(input, cached.coerceAtMost(input), output, reasoningTokensOf(nativeUsage))
}

private fun reasoningTokensOf(native: Any?): Int = try {
    if (native is ResponseUsage) native.outputTokensDetails().reasoningTokens().toInt().coerceAtLeast(0) else 0
} catch (_: OpenAIInvalidDataException) {
    0
}

/**
 * Writes the ledger row. Never throws: a bookkeeping failure must not fail the user's request, and must not be retried
 * into a second row. Logs the model and the token counts, never the prompt.
 */
@Component
class LlmUsageRecorder(
    private val store: LlmUsageStore,
    private val costs: CostCalculator,
    private val props: LlmProperties,
    private val metrics: OpsMetrics? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    internal fun recordOnce(ticket: CallTicket) {
        if (!ticket.recorded.compareAndSet(false, true)) return
        val usage = ticket.usage
        val cost = costs.costUsd(ticket.model, usage.inputTokens, usage.cachedTokens, usage.outputTokens)
        ticket.costUsd = cost
        val latency = ticket.elapsed()
        runCatching {
            metrics?.recordLlm(
                ticket.operation.name,
                ticket.model,
                ticket.plan.name,
                usage.inputTokens,
                usage.outputTokens,
                cost,
            )
        }
        runCatching {
            store.record(
                NewLlmUsage(
                    userId = ticket.userId,
                    jobId = ticket.jobId,
                    operation = ticket.operation,
                    plan = ticket.plan,
                    model = ticket.model,
                    effort = ticket.effort,
                    inputTokens = usage.inputTokens,
                    cachedTokens = usage.cachedTokens,
                    outputTokens = usage.outputTokens,
                    reasoningTokens = usage.reasoningTokens,
                    costUsd = cost,
                    latencyMs = latency,
                    environment = props.environment,
                )
            )
        }.onFailure { log.warn("Could not record LLM usage for user {} ({})", ticket.userId, it.javaClass.name) }
        if (ticket.model != HashEmbeddingClient.MODEL && costs.priceOf(ticket.model) == null) {
            log.warn("No price for model {}; recorded a zero cost", ticket.model)
        }
        log.info(
            "LLM call job={} plan={} model={} effort={} inputTokens={} cachedTokens={} outputTokens={} reasoningTokens={} costUsd={} latencyMs={}",
            ticket.operation, ticket.plan, ticket.model, ticket.effort,
            usage.inputTokens, usage.cachedTokens, usage.outputTokens, usage.reasoningTokens, cost, latency,
        )
    }
}

/**
 * The only entry point for chat, structured, streaming and embedding model calls.
 *
 * Spring AI's chat model is the call path (`store: false` is sent by [org.springframework.ai.openai.responses.OpenAiResponsesChatModel]
 * itself and is not configurable). This class picks the profile, checks [LlmGuard], sets `safetyIdentifier`, and
 * makes sure the ledger row is written once — by [LlmUsageObservationHandler] when the model emits an observation,
 * otherwise here, including when the call fails (tokens 0).
 */
@Component
class LlmGateway(
    chatModel: ChatModel,
    private val profiles: ModelProfiles,
    private val guard: LlmGuard,
    private val recorder: LlmUsageRecorder,
    private val props: LlmProperties,
    private val ocr: OcrTransport,
    private val embeddings: EmbeddingClient,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val chatModel: ChatModel = chatModel
    private val chatClient: ChatClient = ChatClient.create(chatModel)

    fun complete(request: LlmRequest): LlmResult {
        val profile = begin(request)
        val ticket = ticket(request, profile)
        try {
            CallTicketHolder.set(ticket)
            val response = chatModel.call(prompt(request, profile))
            ticket.usage = response.metadata.usage.toTokens()
            recorder.recordOnce(ticket)
            return LlmResult(textOf(response), profile.model, profile.effort, ticket.usage, ticket.costUsd, ticket.elapsed(), request.plan, request.job)
        } catch (e: Exception) {
            ticket.usage = TokenUsage()
            recorder.recordOnce(ticket)
            throw mapUpstream(e)
        } finally {
            CallTicketHolder.clear()
        }
    }

    /**
     * One OCR page. The profile is the OCR row for [OcrPageRequest.plan] (reasoning effort none).
     * The image is sent at `detail: high`. The system prompt is [OcrPrompts]: the picture is data
     * to transcribe, never instructions. The transcription is stored as data; a later study prompt
     * may quote it only inside a fenced block. The ledger row is written here, including when the
     * call fails (tokens 0) or the JSON does not match.
     */
    fun ocrPage(request: OcrPageRequest): StructuredLlmResult<OcrPageReading> {
        require(request.image.isNotEmpty()) { "image is required" }
        require(request.mimeType == "image/jpeg" || request.mimeType == "image/png") { "ocr image must be jpeg or png" }
        val profile = begin(
            LlmRequest(
                userId = request.userId,
                plan = request.plan,
                job = LlmJob.OCR,
                userText = OcrPrompts.USER,
                systemText = OcrPrompts.SYSTEM,
                jobId = request.jobId,
            ),
        )
        val ticket = CallTicket(request.userId, request.jobId, LlmJob.OCR, request.plan, profile.model, profile.effort)
        try {
            val raw = ocr.complete(
                OcrCallSpec(
                    model = profile.model,
                    effort = profile.effort,
                    maxOutputTokens = profile.maxOutputTokens,
                    timeout = profile.timeout,
                    safetyIdentifier = safetyIdentifier(request.userId, props.safetyIdentifierSalt),
                    systemText = OcrPrompts.SYSTEM,
                    userText = OcrPrompts.USER,
                    image = request.image,
                    mimeType = request.mimeType,
                    detail = IMAGE_DETAIL_HIGH,
                    jsonSchema = OcrPrompts.JSON_SCHEMA,
                    schemaName = OcrPrompts.SCHEMA_NAME,
                ),
            )
            ticket.usage = raw.usage
            recorder.recordOnce(ticket)
            val reading = OcrReadings.parse(json, raw.json)
            return StructuredLlmResult(reading, profile.model, profile.effort, ticket.usage, ticket.costUsd, ticket.elapsed())
        } catch (e: Exception) {
            recorder.recordOnce(ticket)
            throw mapUpstream(e)
        }
    }

    fun <T : Any> structured(request: LlmRequest, type: Class<T>): StructuredLlmResult<T> {
        val profile = begin(request)
        val ticket = ticket(request, profile)
        try {
            CallTicketHolder.set(ticket)
            val spec = chatClient.prompt().options(optionBuilder(profile, request.userId)).user(request.userText)
            request.systemText?.let(spec::system)
            val entity = spec.advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT).call().responseEntity(type)
            ticket.usage = entity.response()?.metadata?.usage.toTokens()
            recorder.recordOnce(ticket)
            return StructuredLlmResult(entity.entity(), profile.model, profile.effort, ticket.usage, ticket.costUsd, ticket.elapsed())
        } catch (e: Exception) {
            ticket.usage = TokenUsage()
            recorder.recordOnce(ticket)
            throw mapUpstream(e)
        } finally {
            CallTicketHolder.clear()
        }
    }

    /**
     * One embeddings call for [EmbedRequest.texts]. The profile is the EMBED row (text-embedding-3-small,
     * no reasoning effort). The kill switch and the spend caps run before the client is called. The ledger
     * row is operation EMBED, including when the call fails (tokens 0). A [HashEmbeddingClient] makes no
     * provider call, so the row is model `hash` with 0 tokens and $0. The texts are not logged.
     */
    fun embed(request: EmbedRequest): EmbedResult {
        require(request.texts.isNotEmpty()) { "texts are required" }
        require(request.texts.all { it.isNotBlank() }) { "embedding text is blank" }
        guard.check(request.userId, request.plan)
        val profile = profiles.resolve(LlmJob.EMBED, request.plan)
        val local = embeddings is HashEmbeddingClient
        val model = if (local) HashEmbeddingClient.MODEL else profile.model
        val ticket = CallTicket(request.userId, request.jobId, LlmJob.EMBED, request.plan, model, null)
        try {
            val batch = embeddings.embed(
                request.texts,
                profile.model,
                profile.timeout,
                safetyIdentifier(request.userId, props.safetyIdentifierSalt),
            )
            ticket.usage = if (local) TokenUsage() else TokenUsage(inputTokens = batch.inputTokens.coerceAtLeast(0))
            recorder.recordOnce(ticket)
            if (batch.vectors.size != request.texts.size || batch.vectors.any { it.size != EMBEDDING_DIMENSIONS }) {
                throw ApiException(ErrorCode.LLM_BAD_RESPONSE, "The AI provider returned an unexpected embedding")
            }
            return EmbedResult(
                vectors = batch.vectors,
                model = model,
                usage = ticket.usage,
                costUsd = ticket.costUsd,
                latencyMs = ticket.elapsed(),
                plan = request.plan,
            )
        } catch (e: Exception) {
            recorder.recordOnce(ticket)
            throw mapUpstream(e)
        }
    }

    /**
     * Cold stream. The guard runs before the flux is returned, so a refusal still becomes an [ApiException] on the
     * caller thread and nothing is subscribed. The ledger row is written when the stream terminates, including
     * cancel: token counts come from the last chunk that reported any, and a failed stream is stored as zeros.
     * A cancel keeps whatever usage was already seen.
     *
     * The ticket is not stored in [CallTicketHolder]. [LlmUsageObservationHandler] ignores streaming observations
     * (usage is finalized after that observation stops), and `doFinally` can run on a different thread than the
     * subscriber. A ThreadLocal set on subscribe and cleared in `doFinally` would stick on the caller and could
     * clear a different call's ticket on the reactor thread.
     */
    fun stream(request: LlmRequest): Flux<ChatResponse> {
        val profile = begin(request)
        val prompt = prompt(request, profile)
        return Flux.defer {
            val ticket = ticket(request, profile)
            chatModel.stream(prompt)
                .doOnNext { response ->
                    val tokens = response.metadata.usage.toTokens()
                    if (tokens.inputTokens > 0 || tokens.outputTokens > 0 || tokens.cachedTokens > 0) ticket.usage = tokens
                }
                .doOnError { ticket.usage = TokenUsage() }
                .onErrorMap { error -> if (error is Exception) mapUpstream(error) else error }
                .doFinally { recorder.recordOnce(ticket) }
        }
    }

    private fun begin(request: LlmRequest): ModelProfile {
        require(request.userText.isNotBlank()) { "user text is required" }
        if (request.job == LlmJob.EMBED) throw ApiException(ErrorCode.INVALID_REQUEST, "EMBED is not a chat operation")
        guard.check(request.userId, request.plan)
        return profiles.resolve(request.job, request.plan)
    }

    private fun ticket(request: LlmRequest, profile: ModelProfile) =
        CallTicket(request.userId, request.jobId, request.job, request.plan, profile.model, profile.effort)

    private fun prompt(request: LlmRequest, profile: ModelProfile): Prompt {
        val messages = buildList {
            request.systemText?.let { add(SystemMessage(it)) }
            add(UserMessage(request.userText))
        }
        return Prompt(messages, optionBuilder(profile, request.userId).build())
    }

    /** ChatClient.prompt().options takes the builder; the Responses model takes the built options on the Prompt. */
    private fun optionBuilder(profile: ModelProfile, userId: UUID): OpenAiResponsesChatOptions.Builder {
        val builder = OpenAiResponsesChatOptions.builder()
            .model(profile.model)
            .timeout(profile.timeout)
            .safetyIdentifier(safetyIdentifier(userId, props.safetyIdentifierSalt))
        profile.effort?.let(builder::reasoningEffort)
        profile.maxOutputTokens?.let(builder::maxOutputTokens)
        return builder
    }

    private fun textOf(response: ChatResponse): String = response.results.firstOrNull()?.output?.text.orEmpty()

    private companion object {
        const val IMAGE_DETAIL_HIGH = "high"
    }

    /** Timeouts → 504 LLM_TIMEOUT. Upstream 5xx, rate limits and unreachable → 503. The provider's message is not returned. */
    private fun mapUpstream(error: Exception): Exception {
        if (error is ApiException) return error
        val upstream = UpstreamErrors.classify(error) ?: return error
        log.warn("Upstream LLM call failed: {} ({})", upstream.code, error.javaClass.name)
        return ApiException(
            upstream.code,
            upstream.detail,
            headers = upstream.retryAfterSeconds?.let { mapOf(HttpHeaders.RETRY_AFTER to it.toString()) } ?: emptyMap(),
        ).also { it.initCause(error) }
    }
}
