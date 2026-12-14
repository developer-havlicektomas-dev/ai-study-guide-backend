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
import dev.havlicek.studyguide.plans.PlanFeature
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import dev.havlicek.studyguide.plans.QuotaTicket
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
    val flashcardCount: Int? = null,
    /** Total TEST questions when per-type counts are omitted. Split across MCQ, true/false and short answer. */
    val testSize: Int? = null,
    val mcqCount: Int? = null,
    val trueFalseCount: Int? = null,
    val shortAnswerCount: Int? = null,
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
    val flashcards: List<FlashcardView>? = null,
    val test: List<TestQuestionView>? = null,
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
    private val planGuard: PlanGuard,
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
        val plan = planGuard.resolve(userId, request)
        val ticket = planGuard.open(userId, request, plan, features(parsed), QuotaCounter.GENERATION, 1)
        try {
            return insertAndEnqueue(userId, key, parsed, language, source, plan, ticket)
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
    }

    private fun insertAndEnqueue(
        userId: UUID,
        key: String?,
        parsed: ParsedRequest,
        language: String,
        source: LanguageSource,
        plan: dev.havlicek.studyguide.llm.Plan,
        ticket: QuotaTicket,
    ): AcceptedStudySet {
        val id = UUID.randomUUID()
        val options = StudyOptionsView(
            quizSize = parsed.quizSize,
            difficulty = parsed.difficulty,
            language = language,
            flashcardCount = parsed.flashcardCount,
            mcqCount = parsed.testCounts.mcq,
            trueFalseCount = parsed.testCounts.trueFalse,
            shortAnswerCount = parsed.testCounts.shortAnswer,
        )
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
            ticket.release()
            val existing = store.findByIdempotency(userId, key!!)
                ?: throw IllegalStateException("idempotency key was not stored")
            return accepted(existing)
        }
        val payload = json.createObjectNode()
        payload.put("studySetId", id.toString())
        payload.put("plan", plan.name)
        ticket.writeOn(payload)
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
        val flashcardCount = flashcardCount(body, kinds)
        val testCounts = testCounts(body, kinds)
        return ParsedRequest(ids, kinds, quizSize, difficulty, language, flashcardCount, testCounts)
    }

    private fun parseKinds(raw: List<String>?): List<String> {
        if (raw.isNullOrEmpty()) return listOf(StudyKind.EXPLANATION.name, StudyKind.QUIZ.name)
        val known = StudyKind.entries.map { it.name }.toSet()
        val kinds = mutableListOf<String>()
        for (item in raw) {
            val name = item.trim().uppercase()
            if (name !in known) throw unprocessable("kinds must be EXPLANATION, QUIZ, FLASHCARDS or TEST")
            if (name !in kinds) kinds += name
        }
        return kinds.ifEmpty { listOf(StudyKind.EXPLANATION.name, StudyKind.QUIZ.name) }
    }

    private fun flashcardCount(body: CreateStudySetRequest, kinds: List<String>): Int {
        val count = body.flashcardCount
        if (count != null && count !in 1..MAX_FLASHCARDS) {
            throw unprocessable("flashcardCount must be from 1 to $MAX_FLASHCARDS")
        }
        if (StudyKind.FLASHCARDS.name !in kinds) return 0
        return count ?: DEFAULT_FLASHCARDS
    }

    /**
     * Per-type counts win over [CreateStudySetRequest.testSize]. When neither is set, a TEST is
     * [DEFAULT_TEST_SIZE] questions split across MCQ, true/false and short answer.
     */
    private fun testCounts(body: CreateStudySetRequest, kinds: List<String>): TestCounts {
        val mcq = count(body.mcqCount, "mcqCount")
        val trueFalse = count(body.trueFalseCount, "trueFalseCount")
        val shortAnswer = count(body.shortAnswerCount, "shortAnswerCount")
        val perType = body.mcqCount != null || body.trueFalseCount != null || body.shortAnswerCount != null
        if (body.testSize != null && body.testSize !in 1..MAX_TEST_SIZE) {
            throw unprocessable("testSize must be from 1 to $MAX_TEST_SIZE")
        }
        if (StudyKind.TEST.name !in kinds) return TestCounts(0, 0, 0)
        val counts = when {
            perType -> TestCounts(mcq ?: 0, trueFalse ?: 0, shortAnswer ?: 0)
            else -> TestCounts.mix(body.testSize ?: DEFAULT_TEST_SIZE)
        }
        if (counts.total !in 1..MAX_TEST_SIZE) throw unprocessable("a test needs 1 to $MAX_TEST_SIZE questions")
        return counts
    }

    private fun count(value: Int?, name: String): Int? {
        if (value != null && value !in 0..MAX_PER_TYPE) throw unprocessable("$name must be from 0 to $MAX_PER_TYPE")
        return value
    }

    private fun accepted(row: StudySetRecord): AcceptedStudySet {
        val jobId = row.jobId ?: throw IllegalStateException("study set ${row.id} has no job")
        return AcceptedStudySet(row.id, jobId)
    }

    private fun features(parsed: ParsedRequest): Set<PlanFeature> {
        val locked = mutableSetOf<PlanFeature>()
        if (StudyKind.FLASHCARDS.name in parsed.kinds) locked += PlanFeature.FLASHCARDS
        if (StudyKind.TEST.name in parsed.kinds) locked += PlanFeature.TEST
        if (parsed.difficulty == "HARD") locked += PlanFeature.HARD
        return locked
    }

    private fun unprocessable(detail: String) = ApiException(ErrorCode.UNPROCESSABLE, detail)

    private data class LoadedNotes(val pages: List<PageSource>, val languages: List<String?>)

    private data class ParsedRequest(
        val documentIds: List<UUID>,
        val kinds: List<String>,
        val quizSize: Int,
        val difficulty: String,
        val language: String?,
        val flashcardCount: Int,
        val testCounts: TestCounts,
    )

    companion object {
        const val MAX_DOCUMENTS = 10
        const val MAX_QUIZ_SIZE = 15
        const val DEFAULT_QUIZ_SIZE = 5
        const val MAX_FLASHCARDS = 20
        const val DEFAULT_FLASHCARDS = 8
        const val MAX_PER_TYPE = 10
        const val MAX_TEST_SIZE = 15
        const val DEFAULT_TEST_SIZE = 6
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
    flashcards = content?.flashcards,
    test = content?.test,
    validation = validation,
    model = model,
    effort = effort,
    usage = UsageView(usage.inputTokens, usage.outputTokens, usage.costUsd, usage.latencyMs, usage.calls),
    jobId = jobId,
    error = error,
    createdAt = createdAt,
    finishedAt = finishedAt,
)
