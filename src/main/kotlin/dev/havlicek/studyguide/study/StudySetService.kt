package dev.havlicek.studyguide.study

import com.fasterxml.jackson.annotation.JsonInclude
import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.intake.DocumentStatus
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.jobs.JobService
import dev.havlicek.studyguide.jobs.JobStore
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.PlanResolver
import dev.havlicek.studyguide.usage.JobUsage
import dev.havlicek.studyguide.usage.LlmUsageStore
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

data class AcceptedStudySet(val studySetId: UUID, val jobId: UUID)

data class CreateStudySetRequest(
    val documentIds: List<UUID>? = null,
    val kinds: List<String>? = null,
    val quizSize: Int? = null,
    val difficulty: String? = null,
    val language: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class UsageView(
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: BigDecimal,
    val latencyMs: Long,
    val calls: Int,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class StudySetView(
    val id: UUID,
    val status: String,
    val documentIds: List<UUID>,
    val kinds: List<String>,
    val options: StudyOptionsView,
    val language: String,
    val languageSource: String,
    val answerType: String? = null,
    val title: String? = null,
    val explanation: ExplanationView? = null,
    val quiz: List<QuizView>? = null,
    val validation: ValidationView? = null,
    val model: String? = null,
    val effort: String? = null,
    val usage: UsageView,
    val jobId: UUID? = null,
    val error: JsonNode? = null,
    val createdAt: Instant,
    val finishedAt: Instant? = null,
)

@Service
class StudySetService(
    private val store: StudySetStore,
    private val documents: DocumentStore,
    private val users: AppUserRepository,
    private val jobs: JobService,
    private val jobStore: JobStore,
    private val usage: LlmUsageStore,
    private val plans: PlanResolver,
    private val props: StudyProperties,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Validates the call, stores a QUEUED study set, and enqueues GENERATE_STUDY_SET.
     * A repeated Idempotency-Key returns the original ids and does not start a second job.
     */
    @Transactional
    fun create(userId: UUID, request: HttpServletRequest, idempotencyKey: String?, body: CreateStudySetRequest): AcceptedStudySet {
        val key = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (key != null && key.length > JobService.MAX_IDEMPOTENCY_KEY) {
            throw IllegalArgumentException("Idempotency-Key must be at most ${JobService.MAX_IDEMPOTENCY_KEY} characters")
        }
        if (key != null) {
            store.findByIdempotency(userId, key)?.let { return accepted(it) }
            if (jobStore.findIdByIdempotency(userId, key) != null) {
                throw ApiException(ErrorCode.CONFLICT, "Idempotency-Key is already used")
            }
        }
        val parsed = parse(body)
        val loaded = load(userId, parsed.documentIds)
        val chars = loaded.pages.sumOf { it.text.length }
        if (chars > props.maxInputChars) {
            throw ApiException(
                ErrorCode.NOTE_TOO_LONG,
                "These notes are longer than ${props.maxInputChars} characters",
                mapOf("maxChars" to props.maxInputChars, "chars" to chars),
            )
        }
        val user = users.findActive(userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        val (language, source) = StudyLanguage.resolve(parsed.language, user.preferredLanguage, loaded.languages)
        val id = UUID.randomUUID()
        val options = StudyOptionsView(parsed.quizSize, parsed.difficulty, language)
        val inserted = store.insert(
            NewStudySet(
                id = id,
                userId = userId,
                documentIds = parsed.documentIds,
                kinds = parsed.kinds,
                options = options,
                language = language,
                languageSource = source.wire,
                idempotencyKey = key,
            ),
        )
        if (!inserted) {
            val existing = store.findByIdempotency(userId, key!!)
                ?: throw IllegalStateException("idempotency key was not stored")
            return accepted(existing)
        }
        val payload = json.createObjectNode()
        payload.put("studySetId", id.toString())
        payload.put("plan", plans.resolve(request).name)
        val jobId = jobs.enqueue(userId, JobType.GENERATE_STUDY_SET, payload, key)
        store.attachJob(id, jobId)
        log.info(
            "accepted studySet={} job={} documents={} kinds={} language={} source={}",
            id, jobId, parsed.documentIds.size, parsed.kinds, language, source.wire,
        )
        return AcceptedStudySet(id, jobId)
    }

    fun get(userId: UUID, id: UUID): StudySetView {
        val row = store.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Study set not found")
        val jobUsage = row.jobId?.let { usage.forJob(it) } ?: JobUsage()
        return row.toView(jobUsage)
    }

    private fun load(userId: UUID, documentIds: List<UUID>): LoadedNotes {
        val pages = mutableListOf<PageSource>()
        val languages = mutableListOf<String?>()
        documentIds.forEachIndexed { index, id ->
            val document = documents.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Document not found")
            if (document.status != DocumentStatus.READY) {
                throw ApiException(
                    ErrorCode.DOCUMENT_NOT_READY,
                    "Document $id is not ready",
                    mapOf("documentId" to id.toString()),
                )
            }
            languages += document.language
            documents.pages(id).forEach { page ->
                pages += PageSource(id, index + 1, page.pageNo, page.text, document.title)
            }
        }
        return LoadedNotes(pages, languages)
    }

    private fun parse(body: CreateStudySetRequest): ParsedRequest {
        val kinds = parseKinds(body.kinds)
        val quizSize = body.quizSize ?: DEFAULT_QUIZ_SIZE
        if (quizSize !in 1..MAX_QUIZ_SIZE) throw unprocessable("quizSize must be from 1 to $MAX_QUIZ_SIZE")
        val difficulty = (body.difficulty ?: DEFAULT_DIFFICULTY).trim().uppercase()
        if (difficulty !in DIFFICULTIES) throw unprocessable("difficulty must be EASY, MEDIUM or HARD")
        val language = body.language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (language != null && language !in LANGUAGES) throw unprocessable("language must be en or cs")
        val ids = body.documentIds ?: throw unprocessable("documentIds is required")
        if (ids.isEmpty() || ids.size > MAX_DOCUMENTS || ids.distinct().size != ids.size) {
            throw unprocessable("documentIds must contain 1 to $MAX_DOCUMENTS distinct ids")
        }
        return ParsedRequest(ids, kinds, quizSize, difficulty, language)
    }

    private fun parseKinds(raw: List<String>?): List<String> {
        if (raw.isNullOrEmpty()) return listOf(StudyKind.EXPLANATION.name, StudyKind.QUIZ.name)
        val kinds = mutableListOf<String>()
        for (item in raw) {
            when (val name = item.trim().uppercase()) {
                StudyKind.EXPLANATION.name, StudyKind.QUIZ.name -> if (name !in kinds) kinds += name
                "FLASHCARDS" -> throw ApiException(ErrorCode.KIND_NOT_AVAILABLE, "FLASHCARDS is not available yet")
                "TEST" -> throw ApiException(ErrorCode.KIND_NOT_AVAILABLE, "TEST is not available yet")
                else -> throw unprocessable("kinds must be EXPLANATION or QUIZ")
            }
        }
        return kinds.ifEmpty { listOf(StudyKind.EXPLANATION.name, StudyKind.QUIZ.name) }
    }

    private fun accepted(row: StudySetRecord): AcceptedStudySet {
        val jobId = row.jobId ?: throw IllegalStateException("study set ${row.id} has no job")
        return AcceptedStudySet(row.id, jobId)
    }

    private fun unprocessable(detail: String) = ApiException(ErrorCode.UNPROCESSABLE, detail)

    private data class LoadedNotes(val pages: List<PageSource>, val languages: List<String?>)

    private data class ParsedRequest(
        val documentIds: List<UUID>,
        val kinds: List<String>,
        val quizSize: Int,
        val difficulty: String,
        val language: String?,
    )

    companion object {
        const val MAX_DOCUMENTS = 10
        const val MAX_QUIZ_SIZE = 15
        const val DEFAULT_QUIZ_SIZE = 5
        const val DEFAULT_DIFFICULTY = "MEDIUM"
        val DIFFICULTIES = setOf("EASY", "MEDIUM", "HARD")
        val LANGUAGES = setOf("en", "cs")
    }
}

private fun StudySetRecord.toView(usage: JobUsage) = StudySetView(
    id = id,
    status = status,
    documentIds = documentIds,
    kinds = kinds,
    options = options,
    language = language,
    languageSource = languageSource,
    answerType = answerType,
    title = content?.title,
    explanation = content?.explanation,
    quiz = content?.quiz,
    validation = validation,
    model = model,
    effort = effort,
    usage = UsageView(usage.inputTokens, usage.outputTokens, usage.costUsd, usage.latencyMs, usage.calls),
    jobId = jobId,
    error = error,
    createdAt = createdAt,
    finishedAt = finishedAt,
)
