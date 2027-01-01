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
import dev.havlicek.studyguide.llm.ModelProfiles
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
)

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

    fun stream(userId: UUID, request: HttpServletRequest, body: AskRequest?): SseEmitter {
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
        val languageName = StudyLanguage.languageName(language)
        val plan = planGuard.resolve(userId, request)
        val ticket = planGuard.open(userId, request, plan, setOf(PlanFeature.QA), QuotaCounter.ASK, 1)
        // Spend and the daily slot are taken before embed. A kill switch is still a normal HTTP error.
        val embedded = try {
            gateway.embed(EmbedRequest(userId, plan, listOf(question)))
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        val retrieved = try {
            chunks.search(userId, documentIds, embedded.vectors.single(), props.topK)
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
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
                systemText = AskPrompts.system(languageName),
                userText = AskPrompts.ask(question, languageName, AskPrompts.excerpts(kept)),
            )
        } else {
            LlmRequest(
                userId = userId,
                plan = plan,
                job = LlmJob.ASK,
                systemText = AskPrompts.fallbackSystem(),
                userText = AskPrompts.fallback(question, languageName),
            )
        }
        val flux = try {
            gateway.stream(llm).doOnError { ticket.release() }
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        val citations = kept.map { chunk ->
            AskCitation(chunk.documentId, chunk.pageNo, chunk.start, chunk.end, chunk.quote)
        }
        val preamble = if (grounded) null else StudyLanguage.fallbackLabel(language) + "\n\n"
        log.info(
            "ask user={} documents={} language={} grounded={} retrieved={} kept={} flagged={} topSimilarity={} model={}",
            userId,
            documentIds.size,
            language,
            grounded,
            retrieved.size,
            kept.size,
            flagged,
            top?.let { "%.3f".format(it) } ?: "none",
            profile.model,
        )
        return AskStreams.open(flux, profile, costs, json, userId, citations, preamble)
    }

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
