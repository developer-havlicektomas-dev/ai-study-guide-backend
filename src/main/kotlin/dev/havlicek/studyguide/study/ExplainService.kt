package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.intake.DocumentStatus
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

data class ExplainRequest(
    val language: String? = null,
)

/**
 * Streams an explanation of one READY document. [LlmGateway.stream] runs the kill switch before the
 * flux exists, so a refusal is a normal HTTP error and no SSE bytes are sent.
 */
@Service
class ExplainService(
    private val documents: DocumentStore,
    private val users: AppUserRepository,
    private val planGuard: PlanGuard,
    private val gateway: LlmGateway,
    private val profiles: ModelProfiles,
    private val costs: CostCalculator,
    private val props: StudyProperties,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun stream(userId: UUID, request: HttpServletRequest, documentId: UUID, body: ExplainRequest?): SseEmitter {
        val document = documents.findForUser(userId, documentId) ?: throw ApiException(ErrorCode.NOT_FOUND, "Document not found")
        if (document.status != DocumentStatus.READY) {
            throw ApiException(
                ErrorCode.DOCUMENT_NOT_READY,
                "Document $documentId is not ready",
                mapOf("documentId" to documentId.toString()),
            )
        }
        val pages = documents.pages(documentId)
        val chars = pages.sumOf { it.text.length }
        if (chars > props.maxInputChars) {
            throw ApiException(
                ErrorCode.NOTE_TOO_LONG,
                "These notes are longer than ${props.maxInputChars} characters",
                mapOf("maxChars" to props.maxInputChars, "chars" to chars),
            )
        }
        val requested = body?.language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (requested != null && requested !in StudySetService.LANGUAGES) {
            throw ApiException(ErrorCode.UNPROCESSABLE, "language must be en or cs")
        }
        val user = users.findActive(userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        val (language, source) = StudyLanguage.resolve(requested, user.preferredLanguage, listOf(document.language))
        val languageName = StudyLanguage.languageName(language)
        val note = pages.joinToString("\n\n") { page -> "Page ${page.pageNo}\n${page.text}" }
        val plan = planGuard.resolve(userId, request)
        val ticket = planGuard.open(userId, request, plan, emptySet(), QuotaCounter.GENERATION, 1)
        val profile = profiles.resolve(LlmJob.EXPLAIN, plan)
        // begin() inside stream() checks the guard again before this flux can be subscribed.
        val flux = try {
            gateway.stream(
                LlmRequest(
                    userId = userId,
                    plan = plan,
                    job = LlmJob.EXPLAIN,
                    userText = StudyPrompts.explain(document.title.orEmpty(), languageName, note),
                    systemText = StudyPrompts.explainSystem(languageName),
                ),
            ).doOnError { ticket.release() }
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        log.info(
            "explain stream document={} user={} language={} source={} model={}",
            documentId, userId, language, source.wire, profile.model,
        )
        return ExplainStreams.open(flux, profile, costs, json, documentId, userId)
    }
}

@RestController
@RequestMapping("/api/v1/documents")
class ExplainController(private val explain: ExplainService) {
    /**
     * SSE explanation of a READY document the caller owns. `delta` events carry text chunks.
     * `done` carries usage, including time to first token. A refusal (kill switch, caps) is a
     * ProblemDetail response and the stream never starts.
     */
    @PostMapping("/{id}/explain/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun stream(
        caller: CurrentCaller,
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable id: UUID,
        @RequestBody(required = false) body: ExplainRequest?,
    ): SseEmitter {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache")
        response.setHeader("X-Accel-Buffering", "no")
        return explain.stream(caller.userId, request, id, body)
    }
}
