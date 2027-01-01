package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.intake.DocumentStatus
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.EmbedRequest
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.ModelProfile
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.PlanFeature
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import dev.havlicek.studyguide.study.InstructionLineDetector
import dev.havlicek.studyguide.study.StudyLanguage
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.UUID

data class AskRequest(
    val question: String? = null,
    val documentIds: List<UUID>? = null,
    val language: String? = null,
) {
    override fun toString(): String = "AskRequest(language=$language, documents=${documentIds?.size ?: 0}, chars=${question?.length ?: 0})"
}

/** One citation. [quote] equals the stored page text from [start] until [end]. */
data class AskCitation(
    val documentId: UUID,
    val pageNo: Int,
    val start: Int,
    val end: Int,
    val quote: String,
) {
    override fun toString(): String =
        "AskCitation(documentId=$documentId, pageNo=$pageNo, start=$start, end=$end, chars=${quote.length})"
}

/**
 * The same retrieval and prompts as the SSE path, returned as one completion.
 * Daily ask slots stay on the HTTP path. The model call still goes through [dev.havlicek.studyguide.llm.LlmGateway].
 * [toString] omits the answer and the quotes.
 */
data class AskCompletion(
    val text: String,
    val citations: List<AskCitation>,
    val grounded: Boolean,
    val language: String,
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val reasoningTokens: Int,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val embedCostUsd: BigDecimal,
    val embedLatencyMs: Int,
) {
    override fun toString(): String =
        "AskCompletion(language=$language, grounded=$grounded, citations=${citations.size}, model=$model, chars=${text.length})"
}

/** Final `done` payload. Token counts match the ASK ledger row. [citations] is empty on the fallback path. */
data class AskDone(
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val costUsd: BigDecimal,
    val latencyMs: Int,
    val ttftMs: Int,
    val citations: List<AskCitation>,
)

/**
 * "Ask your notes". Embeds the question, searches only that user's chunks, and streams an answer.
 * When the best hit is below [AskProperties.minSimilarity], the answer is general knowledge with the
 * Phase 6 label and no citations. Retrieved text is data in a fence, never part of the system prompt,
 * and neither the question nor the notes are logged.
 */
@Service
class AskService(
    private val documents: DocumentStore,
    private val chunks: ChunkStore,
    private val gateway: LlmGateway,
    private val profiles: ModelProfiles,
    private val costs: CostCalculator,
    private val planGuard: PlanGuard,
    private val props: AskProperties,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Retrieval plus one non-streaming answer. The prompts, the similarity gate and the citations
     * match [stream]. There is no daily slot here: the HTTP path still opens one before it calls [retrieve].
     */
    fun answer(userId: UUID, plan: Plan, body: AskRequest?): AskCompletion {
        val checked = check(userId, body)
        val prepared = retrieve(userId, plan, checked)
        val result = gateway.complete(prepared.request)
        val text = prepared.preamble?.let { it + result.text } ?: result.text
        log.info(
            "ask user={} documents={} language={} grounded={} retrieved={} kept={} flagged={} topSimilarity={} model={}",
            userId,
            checked.documentIds.size,
            prepared.language,
            prepared.grounded,
            prepared.retrieved,
            prepared.citations.size,
            prepared.flagged,
            prepared.topSimilarity?.let { "%.3f".format(it) } ?: "none",
            result.model,
        )
        return AskCompletion(
            text = text,
            citations = prepared.citations,
            grounded = prepared.grounded,
            language = prepared.language,
            model = result.model,
            inputTokens = result.usage.inputTokens,
            outputTokens = result.usage.outputTokens,
            reasoningTokens = result.usage.reasoningTokens,
            costUsd = result.costUsd,
            latencyMs = result.latencyMs,
            embedCostUsd = prepared.embedCostUsd,
            embedLatencyMs = prepared.embedLatencyMs,
        )
    }

    fun stream(userId: UUID, request: HttpServletRequest, body: AskRequest?): SseEmitter {
        val checked = check(userId, body)
        val plan = planGuard.resolve(userId, request)
        val ticket = planGuard.open(userId, request, plan, setOf(PlanFeature.QA), QuotaCounter.ASK, 1)
        // Spend and the daily slot are taken before embed. A kill switch is still a normal HTTP error.
        val prepared = try {
            retrieve(userId, plan, checked)
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        val flux = try {
            gateway.stream(prepared.request).doOnError { ticket.release() }
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        log.info(
            "ask user={} documents={} language={} grounded={} retrieved={} kept={} flagged={} topSimilarity={} model={}",
            userId,
            checked.documentIds.size,
            prepared.language,
            prepared.grounded,
            prepared.retrieved,
            prepared.citations.size,
            prepared.flagged,
            prepared.topSimilarity?.let { "%.3f".format(it) } ?: "none",
            prepared.profile.model,
        )
        return AskStreams.open(flux, prepared.profile, costs, json, userId, prepared.citations, prepared.preamble)
    }

    private fun check(userId: UUID, body: AskRequest?): CheckedAsk {
        val question = body?.question?.trim().orEmpty()
        if (question.isEmpty()) throw ApiException(ErrorCode.INVALID_REQUEST, "question is required")
        if (question.length > MAX_QUESTION_CHARS) {
            throw ApiException(ErrorCode.UNPROCESSABLE, "question must be at most $MAX_QUESTION_CHARS characters")
        }
        val documentIds = body?.documentIds?.distinct().orEmpty()
        if (documentIds.size > MAX_DOCUMENTS) {
            throw ApiException(ErrorCode.UNPROCESSABLE, "documentIds must contain at most $MAX_DOCUMENTS ids")
        }
        documentIds.forEach { id ->
            val document = documents.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Document not found")
            if (document.status != DocumentStatus.READY) {
                throw ApiException(
                    ErrorCode.DOCUMENT_NOT_READY,
                    "Document $id is not ready",
                    mapOf("documentId" to id.toString()),
                )
            }
        }
        val language = AskLanguage.resolve(body?.language, question)
        return CheckedAsk(question, documentIds, language, StudyLanguage.languageName(language))
    }

    private fun retrieve(userId: UUID, plan: Plan, checked: CheckedAsk): PreparedAsk {
        val embedded = gateway.embed(EmbedRequest(userId, plan, listOf(checked.question)))
        val retrieved = chunks.search(userId, checked.documentIds, embedded.vectors.single(), props.topK)
        val top = retrieved.firstOrNull()?.similarity
        val grounded = notesAreSufficient(top, props.minSimilarity)
        val kept = if (grounded) retrieved.filter { notesAreSufficient(it.similarity, props.minSimilarity) } else emptyList()
        val flagged = kept.count { InstructionLineDetector.ranges(it.quote).isNotEmpty() }
        val profile = profiles.resolve(LlmJob.ASK, plan)
        val llm = if (grounded) {
            LlmRequest(
                userId = userId,
                plan = plan,
                job = LlmJob.ASK,
                systemText = AskPrompts.system(checked.languageName),
                userText = AskPrompts.ask(checked.question, checked.languageName, AskPrompts.excerpts(kept)),
            )
        } else {
            LlmRequest(
                userId = userId,
                plan = plan,
                job = LlmJob.ASK,
                systemText = AskPrompts.fallbackSystem(),
                userText = AskPrompts.fallback(checked.question, checked.languageName),
            )
        }
        val citations = kept.map { chunk ->
            AskCitation(chunk.documentId, chunk.pageNo, chunk.start, chunk.end, chunk.quote)
        }
        val preamble = if (grounded) null else StudyLanguage.fallbackLabel(checked.language) + "\n\n"
        return PreparedAsk(
            language = checked.language,
            grounded = grounded,
            request = llm,
            citations = citations,
            preamble = preamble,
            profile = profile,
            embedCostUsd = embedded.costUsd,
            embedLatencyMs = embedded.latencyMs,
            retrieved = retrieved.size,
            flagged = flagged,
            topSimilarity = top,
        )
    }

    private data class CheckedAsk(
        val question: String,
        val documentIds: List<UUID>,
        val language: String,
        val languageName: String,
    )

    private data class PreparedAsk(
        val language: String,
        val grounded: Boolean,
        val request: LlmRequest,
        val citations: List<AskCitation>,
        val preamble: String?,
        val profile: ModelProfile,
        val embedCostUsd: BigDecimal,
        val embedLatencyMs: Int,
        val retrieved: Int,
        val flagged: Int,
        val topSimilarity: Double?,
    )

    companion object {
        const val MAX_QUESTION_CHARS = 2_000
        const val MAX_DOCUMENTS = 10
    }
}

@RestController
@RequestMapping("/api/v1")
class AskController(private val ask: AskService) {
    /**
     * SSE answer over the caller's notes. `delta` events carry text. `done` carries usage and citations.
     * A weak retrieval sends the general-knowledge label as the first delta and an empty citation list.
     * A refusal (kill switch, caps) is a ProblemDetail response and the stream never starts.
     */
    @PostMapping("/ask", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun ask(
        caller: CurrentCaller,
        request: HttpServletRequest,
        response: HttpServletResponse,
        @RequestBody(required = false) body: AskRequest?,
    ): SseEmitter {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache")
        response.setHeader("X-Accel-Buffering", "no")
        return ask.stream(caller.userId, request, body)
    }
}
