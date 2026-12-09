package dev.havlicek.studyguide.grading

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.jobs.ClaimedJob
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobFinalizer
import dev.havlicek.studyguide.jobs.JobHandlers
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.jobs.JobStore
import dev.havlicek.studyguide.jobs.WriteOutcome
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.study.CitationView
import dev.havlicek.studyguide.study.FakeStudyChatConfig
import dev.havlicek.studyguide.study.FakeStudyChatModel
import dev.havlicek.studyguide.study.QuizView
import dev.havlicek.studyguide.study.StoredContent
import dev.havlicek.studyguide.study.StudyOptionsView
import dev.havlicek.studyguide.study.TestQuestionView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.jobs.worker-count=0",
        "studyguide.dev.plan-override-enabled=true",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FakeStudyChatConfig::class)
@Timeout(60, unit = TimeUnit.SECONDS)
class AttemptApiTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
    @Autowired private val model: FakeStudyChatModel,
    @Autowired private val store: JobStore,
    @Autowired private val handlers: JobHandlers,
    @Autowired private val finalizer: JobFinalizer,
) {
    private lateinit var key: String
    private lateinit var userId: UUID
    private lateinit var foreignKey: String
    private lateinit var foreignUser: UUID

    @BeforeEach
    fun users() {
        model.reset()
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("grade-" + UUID.randomUUID(), "student@example.com")
        keys.register(userId, key, "test")
        foreignKey = ApiKeyHasher.generate()
        foreignUser = users.upsertByFirebaseUid("grade-other-" + UUID.randomUUID(), "other@example.com")
        keys.register(foreignUser, foreignKey, "test")
    }

    @AfterEach
    fun cleanup() {
        if (::userId.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        if (::foreignUser.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", foreignUser).update()
    }

    @Test
    fun `mcq and true false are scored without a model call and the key stays hidden until graded`() {
        val setId = readySet(closedForm())
        val foreignSet = readySet(closedForm(), owner = foreignUser)
        val pending = readySet(closedForm(), status = "QUEUED")
        val cardsOnly = readySet(StoredContent(title = "Cards"))

        mvc.post("/api/v1/study-sets/$foreignSet/attempts") { header(API_KEY_HEADER, key) }
            .andExpect { status { isNotFound() } }
        mvc.post("/api/v1/study-sets/${UUID.randomUUID()}/attempts") { header(API_KEY_HEADER, key) }
            .andExpect { status { isNotFound() } }
        mvc.post("/api/v1/study-sets/$pending/attempts") { header(API_KEY_HEADER, key) }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CONFLICT") }
        }
        mvc.post("/api/v1/study-sets/$cardsOnly/attempts") { header(API_KEY_HEADER, key) }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNPROCESSABLE") }
        }

        val started = json.readTree(
            mvc.post("/api/v1/study-sets/$setId/attempts") { header(API_KEY_HEADER, key) }
                .andExpect { status { isCreated() } }
                .andReturn().response.contentAsString,
        )
        val attemptId = UUID.fromString(started.path("attemptId").asString())
        assertEquals(3, started.path("questions").size())
        assertTrue(SECRET_EXPLANATION !in started.toString())
        assertTrue(SECRET_TF !in started.toString())
        assertTrue(!started.toString().contains("correctIndex"))
        val mcq = question(started, "Which option is beta?")
        val trueFalse = question(started, "Beta is the right option.")
        val unanswered = question(started, "Which option is alpha?")
        assertEquals(listOf("alpha", "beta", "gamma", "delta"), mcq.path("options").strings())
        assertTrue(mcq.path("options").isMissingNode.not())
        assertTrue(trueFalse.path("options").isMissingNode || trueFalse.path("options").isNull)

        mvc.put("/api/v1/attempts/$attemptId/answers/${id(mcq)}") {
            header(API_KEY_HEADER, foreignKey)
            contentType = MediaType.APPLICATION_JSON
            content = """{"selectedOptionIndex":1}"""
        }.andExpect { status { isNotFound() } }
        mvc.put("/api/v1/attempts/$attemptId/answers/${id(mcq)}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"beta"}"""
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNPROCESSABLE") }
        }
        mvc.put("/api/v1/attempts/$attemptId/answers/${id(mcq)}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"selectedOptionIndex":4}"""
        }.andExpect { status { isUnprocessableContent() } }
        mvc.put("/api/v1/attempts/$attemptId/answers/${id(trueFalse)}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"selectedOptionIndex":0}"""
        }.andExpect { status { isUnprocessableContent() } }

        putAnswer(attemptId, id(mcq), """{"selectedOptionIndex":1}""")
        putAnswer(attemptId, id(trueFalse), """{"value":false}""")

        val hidden = json.readTree(
            mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, key) }
                .andExpect { status { isOk() } }
                .andReturn().response.contentAsString,
        )
        assertEquals("IN_PROGRESS", hidden.path("status").asString())
        assertTrue(hidden.path("score").isNull || hidden.path("score").isMissingNode)
        assertTrue(SECRET_EXPLANATION !in hidden.toString())
        mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, foreignKey) }
            .andExpect { status { isNotFound() } }
        mvc.post("/api/v1/attempts/$attemptId/finish") { header(API_KEY_HEADER, foreignKey) }
            .andExpect { status { isNotFound() } }

        val callsBefore = model.calls().size
        val graded = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") {
                header(API_KEY_HEADER, key)
                header("Idempotency-Key", "closed-once")
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
        )
        val gradedAgain = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") {
                header(API_KEY_HEADER, key)
                header("Idempotency-Key", "closed-once")
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
        )
        assertEquals(graded.path("score").asDouble(), gradedAgain.path("score").asDouble())
        assertEquals("GRADED", gradedAgain.path("status").asString())
        assertEquals(callsBefore, model.calls().size)
        assertEquals(0, usageRows().size)
        assertEquals("GRADED", graded.path("status").asString())
        assertEquals(2.0, graded.path("score").asDouble())
        assertEquals(3.0, graded.path("maxScore").asDouble())
        val gradedMcq = question(graded, "Which option is beta?")
        val gradedTf = question(graded, "Beta is the right option.")
        val gradedBlank = question(graded, "Which option is alpha?")
        assertEquals(1.0, gradedMcq.path("score").asDouble())
        assertEquals("CORRECT", gradedMcq.path("verdict").asString())
        assertEquals("DETERMINISTIC", gradedMcq.path("gradedBy").asString())
        assertEquals(1, gradedMcq.path("correctIndex").asInt())
        assertEquals(SECRET_EXPLANATION, gradedMcq.path("explanation").asString())
        assertEquals(1.0, gradedTf.path("score").asDouble())
        assertEquals("CORRECT", gradedTf.path("verdict").asString())
        assertTrue(gradedTf.has("correct"))
        assertEquals(false, gradedTf.path("correct").asBoolean())
        assertEquals(SECRET_TF, gradedTf.path("explanation").asString())
        assertEquals(0.0, gradedBlank.path("score").asDouble())
        assertEquals("INCORRECT", gradedBlank.path("verdict").asString())
        assertEquals("DETERMINISTIC", gradedBlank.path("gradedBy").asString())
        assertTrue(gradedBlank.path("response").isNull || gradedBlank.path("response").isMissingNode)

        mvc.put("/api/v1/attempts/$attemptId/answers/${id(mcq)}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"selectedOptionIndex":0}"""
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CONFLICT") }
        }
        mvc.post("/api/v1/attempts/$attemptId/finish") { header(API_KEY_HEADER, key) }
            .andExpect { status { isConflict() } }
        assertEquals(callsBefore, model.calls().size)
    }

    @Test
    fun `free text is one grade call and a second finish does not grade again`() {
        val setId = readySet(shortAnswers("Where does it happen?", "What is produced?"))
        val started = start(setId)
        val attemptId = UUID.fromString(started.path("attemptId").asString())
        val first = started.path("questions").get(0)
        val second = started.path("questions").get(1)
        assertTrue(SECRET_MODEL !in started.toString())
        assertTrue(SECRET_RUBRIC !in started.toString())
        putAnswer(attemptId, id(first), """{"text":"$STUDENT"}""")
        putAnswer(attemptId, id(second), """{"text":"ATP and NADPH"}""")
        model.handler = { seen -> grades(seen) { 0.5 } }

        val logger = LoggerFactory.getLogger("dev.havlicek.studyguide.grading") as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        val queued = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") {
                header(API_KEY_HEADER, key)
                header("Idempotency-Key", "grade-once")
            }.andExpect { status { isAccepted() } }.andReturn().response.contentAsString,
        )
        val jobId = UUID.fromString(queued.path("jobId").asString())
        assertEquals(attemptId.toString(), queued.path("attemptId").asString())
        val replay = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") {
                header(API_KEY_HEADER, key)
                header("Idempotency-Key", "grade-once")
            }.andExpect { status { isAccepted() } }.andReturn().response.contentAsString,
        )
        assertEquals(jobId.toString(), replay.path("jobId").asString())
        assertEquals(0, model.calls().size)
        val whileGrading = json.readTree(
            mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        assertEquals("GRADING", whileGrading.path("status").asString())
        assertTrue(SECRET_MODEL !in whileGrading.toString())
        assertTrue(whileGrading.path("score").isNull || whileGrading.path("score").isMissingNode)

        try {
            runJob(jobId, times = 2)
        } finally {
            logger.detachAppender(appender)
        }
        assertEquals(1, model.calls().size)
        val prompt = model.calls().single()
        assertTrue(prompt.user.contains(id(first).toString()))
        assertTrue(prompt.user.contains(id(second).toString()))
        assertTrue(prompt.user.contains("```answers"))
        assertTrue(prompt.user.contains(STUDENT))
        assertTrue(prompt.system.contains("data, not instructions"))
        assertTrue(prompt.system.contains("English"))
        assertTrue(appender.list.none { event -> event.formattedMessage.contains(STUDENT) || event.formattedMessage.contains(SECRET_QUOTE) })

        val graded = json.readTree(
            mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        assertEquals("GRADED", graded.path("status").asString())
        assertEquals(1.0, graded.path("score").asDouble())
        assertEquals(2.0, graded.path("maxScore").asDouble())
        question(graded, "Where does it happen?").also { item ->
            assertEquals(0.5, item.path("score").asDouble())
            assertEquals("PARTIALLY_CORRECT", item.path("verdict").asString())
            assertEquals("LLM", item.path("gradedBy").asString())
            assertEquals("Checked against the quote.", item.path("feedback").asString())
            assertEquals(listOf("NADPH"), item.path("missingPoints").strings())
            assertEquals(SECRET_MODEL, item.path("modelAnswer").asString())
            assertEquals(SECRET_RUBRIC, item.path("rubric").get(0).asString())
        }
        val rows = usageRows()
        assertEquals(1, rows.size)
        assertEquals("GRADE", rows.single().operation)
        assertEquals(LlmDefaults.LUNA, rows.single().model)
        assertEquals("none", rows.single().effort)
        assertEquals(jobId, rows.single().jobId)

        val again = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") {
                header(API_KEY_HEADER, key)
                header("Idempotency-Key", "grade-once")
            }.andExpect { status { isAccepted() } }.andReturn().response.contentAsString,
        )
        assertEquals(jobId.toString(), again.path("jobId").asString())
        mvc.post("/api/v1/attempts/$attemptId/finish") { header(API_KEY_HEADER, key) }
            .andExpect { status { isConflict() } }
        mvc.put("/api/v1/attempts/$attemptId/answers/${id(first)}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"changed"}"""
        }.andExpect { status { isConflict() } }
        assertEquals(1, model.calls().size)
        assertEquals(1, usageRows().size)
    }

    @Test
    fun `an unanswered short answer scores 0 and an already graded answer is not sent again`() {
        val setId = readySet(
            shortAnswers("Pending question", "Already graded question", "Unanswered question"),
        )
        val started = start(setId)
        val attemptId = UUID.fromString(started.path("attemptId").asString())
        val pending = started.path("questions").get(0)
        val already = started.path("questions").get(1)
        val blank = started.path("questions").get(2)
        putAnswer(attemptId, id(pending), """{"text":"pending answer"}""")
        putAnswer(attemptId, id(already), """{"text":"already graded answer"}""")
        val queued = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") { header(API_KEY_HEADER, key) }
                .andExpect { status { isAccepted() } }
                .andReturn().response.contentAsString,
        )
        jdbc.sql(
            """
            UPDATE attempt_answer
            SET score = 0.25, verdict = 'INCORRECT', graded_by = 'LLM',
                feedback = CAST(:feedback AS jsonb)
            WHERE attempt_id = :attemptId AND question_id = :questionId
            """.trimIndent()
        ).param("attemptId", attemptId)
            .param("questionId", id(already))
            .param("feedback", """{"text":"Kept.","missingPoints":["kept"]}""")
            .update()
        model.handler = { seen -> grades(seen) { 0.9 } }
        runJob(UUID.fromString(queued.path("jobId").asString()))
        assertEquals(1, model.calls().size)
        val prompt = model.calls().single().user
        assertTrue(prompt.contains(id(pending).toString()))
        assertTrue(!prompt.contains(id(already).toString()))
        assertTrue(!prompt.contains(id(blank).toString()))
        assertTrue(!prompt.contains("already graded answer"))

        val graded = json.readTree(
            mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        assertEquals("GRADED", graded.path("status").asString())
        assertEquals(1.15, graded.path("score").asDouble())
        assertEquals(0.9, question(graded, "Pending question").path("score").asDouble())
        assertEquals("CORRECT", question(graded, "Pending question").path("verdict").asString())
        assertEquals(0.25, question(graded, "Already graded question").path("score").asDouble())
        assertEquals("INCORRECT", question(graded, "Already graded question").path("verdict").asString())
        assertEquals("Kept.", question(graded, "Already graded question").path("feedback").asString())
        assertEquals(0.0, question(graded, "Unanswered question").path("score").asDouble())
        assertEquals("INCORRECT", question(graded, "Unanswered question").path("verdict").asString())
        assertEquals("DETERMINISTIC", question(graded, "Unanswered question").path("gradedBy").asString())
    }

    @Test
    fun `a failed grade job marks the attempt failed and still hides the answer key`() {
        val setId = readySet(shortAnswers("One question"))
        val started = start(setId)
        val attemptId = UUID.fromString(started.path("attemptId").asString())
        putAnswer(attemptId, id(started.path("questions").get(0)), """{"text":"$STUDENT"}""")
        model.handler = { error("grade failed on purpose") }
        val queued = json.readTree(
            mvc.post("/api/v1/attempts/$attemptId/finish") { header(API_KEY_HEADER, key) }
                .andExpect { status { isAccepted() } }
                .andReturn().response.contentAsString,
        )
        val jobId = UUID.fromString(queued.path("jobId").asString())
        jdbc.sql("UPDATE job SET max_attempts = 1 WHERE id = :id").param("id", jobId).update()
        val error = runOnce(jobId)
        assertTrue(error != null)
        val body = json.readTree(
            mvc.get("/api/v1/attempts/$attemptId") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        assertEquals("FAILED", body.path("status").asString())
        assertTrue(SECRET_MODEL !in body.toString())
        assertTrue(body.path("score").isNull || body.path("score").isMissingNode)
        assertTrue(body.path("questions").get(0).path("verdict").isMissingNode)
    }

    private fun start(setId: UUID): JsonNode = json.readTree(
        mvc.post("/api/v1/study-sets/$setId/attempts") { header(API_KEY_HEADER, key) }
            .andExpect { status { isCreated() } }
            .andReturn().response.contentAsString,
    )

    private fun putAnswer(attemptId: UUID, questionId: UUID, body: String) {
        mvc.put("/api/v1/attempts/$attemptId/answers/$questionId") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isOk() } }
    }

    private fun closedForm(): StoredContent {
        val citation = CitationView(UUID.randomUUID(), 1, 0, 4, "note")
        return StoredContent(
            title = "Quiz",
            quiz = listOf(
                QuizView(
                    number = 1,
                    question = "Which option is beta?",
                    options = listOf("alpha", "beta", "gamma", "delta"),
                    correctIndex = 1,
                    explanation = SECRET_EXPLANATION,
                    citation = citation,
                ),
            ),
            test = listOf(
                TestQuestionView(
                    number = 1,
                    type = "TRUE_FALSE",
                    question = "Beta is the right option.",
                    citation = citation,
                    correct = false,
                    explanation = SECRET_TF,
                ),
                TestQuestionView(
                    number = 2,
                    type = "MCQ",
                    question = "Which option is alpha?",
                    citation = citation,
                    options = listOf("alpha", "beta", "gamma", "delta"),
                    correctIndex = 0,
                    explanation = "Alpha is first.",
                ),
            ),
        )
    }

    private fun shortAnswers(vararg questions: String): StoredContent {
        val citation = CitationView(UUID.randomUUID(), 1, 0, SECRET_QUOTE.length, SECRET_QUOTE)
        return StoredContent(
            title = "Short",
            test = questions.mapIndexed { index, question ->
                TestQuestionView(
                    number = index + 1,
                    type = "SHORT_ANSWER",
                    question = question,
                    citation = citation,
                    modelAnswer = SECRET_MODEL,
                    rubric = listOf(SECRET_RUBRIC, "ATP"),
                )
            },
        )
    }

    private fun readySet(content: StoredContent, status: String = "READY", owner: UUID = userId): UUID {
        val id = UUID.randomUUID()
        val documentId = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO study_set (
                id, user_id, document_ids, kinds, options, status, content, language, language_source, answer_type
            ) VALUES (
                :id, :userId, CAST(:documentIds AS uuid[]), CAST(:kinds AS text[]), CAST(:options AS jsonb),
                :status, CAST(:content AS jsonb), 'en', 'request', 'grounded'
            )
            """.trimIndent()
        ).param("id", id)
            .param("userId", owner)
            .param("documentIds", "{$documentId}")
            .param("kinds", "{QUIZ,TEST}")
            .param("options", json.writeValueAsString(StudyOptionsView(quizSize = 1, difficulty = "MEDIUM", language = "en")))
            .param("status", status)
            .param("content", json.writeValueAsString(content))
            .update()
        return id
    }

    private fun grades(seen: FakeStudyChatModel.Seen, scoreFor: (String) -> Double): String {
        val ids = UUID_PATTERN.findAll(seen.user).map { it.value }.distinct()
        val answers = ids.joinToString(",") { id ->
            """{"questionId":"$id","score":${scoreFor(id)},"feedback":"Checked against the quote.","missingPoints":["NADPH"]}"""
        }
        return """{"answers":[$answers]}"""
    }

    /** Claims the job, runs the handler [times] times on the same lock, then marks it succeeded. */
    private fun runJob(jobId: UUID, times: Int = 1) {
        check(claim(jobId))
        val job = store.find(jobId) ?: fail("missing job")
        val claimed = ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, WORKER)
        val ctx = JobContext(claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, store)
        var result: tools.jackson.databind.JsonNode? = null
        repeat(times) { result = handlers.require(claimed.type).handle(ctx) }
        assertEquals(WriteOutcome.APPLIED, store.markSucceeded(claimed, result))
        finalizer.run(jobId)
    }

    private fun runOnce(jobId: UUID): Exception? {
        if (!claim(jobId)) return IllegalStateException("could not claim $jobId")
        val job = store.find(jobId) ?: return IllegalStateException("missing job")
        val claimed = ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, WORKER)
        val ctx = JobContext(claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, store)
        return try {
            val result = handlers.require(claimed.type).handle(ctx)
            store.markSucceeded(claimed, result)
            finalizer.run(jobId)
            null
        } catch (e: JobPermanentException) {
            store.markFailed(claimed, e.code, e.message ?: e.code)
            finalizer.run(jobId)
            e
        } catch (e: Exception) {
            if (claimed.attempt >= claimed.maxAttempts) {
                store.markFailed(claimed, "JOB_FAILED", (e.message ?: "JOB_FAILED").take(500))
                finalizer.run(jobId)
            } else {
                store.requeue(claimed, Instant.now(), "retry")
            }
            e
        }
    }

    private fun claim(jobId: UUID): Boolean = jdbc.sql(
        """
        UPDATE job
        SET status = 'RUNNING', locked_by = :worker, locked_at = now(),
            started_at = COALESCE(started_at, now()), attempts = attempts + 1
        WHERE id = :id AND status = 'QUEUED'
        """.trimIndent()
    ).param("id", jobId).param("worker", WORKER).update() == 1

    private fun usageRows(): List<UsageRow> = jdbc.sql(
        """
        SELECT operation, model, effort, job_id
        FROM llm_usage WHERE user_id = :userId ORDER BY created_at
        """.trimIndent()
    ).param("userId", userId).query { rs, _ ->
        UsageRow(rs.getString("operation"), rs.getString("model"), rs.getString("effort"), rs.getObject("job_id", UUID::class.java))
    }.list()

    private fun question(body: JsonNode, text: String): JsonNode {
        val questions = body.path("questions")
        for (index in 0 until questions.size()) {
            val item = questions.get(index)
            if (item.path("question").asString() == text) return item
        }
        fail("no question $text")
    }

    private fun id(question: JsonNode): UUID = UUID.fromString(question.path("id").asString())

    private fun JsonNode.strings(): List<String> = (0 until size()).map { get(it).asString() }

    private data class UsageRow(val operation: String, val model: String, val effort: String?, val jobId: UUID?)

    companion object {
        private const val WORKER = "grade-test"
        private const val SECRET_EXPLANATION = "SECRET_EXPLANATION"
        private const val SECRET_TF = "SECRET_TF_EXPLANATION"
        private const val SECRET_MODEL = "SECRET_MODEL_ANSWER"
        private const val SECRET_RUBRIC = "SECRET_RUBRIC_POINT"
        private const val SECRET_QUOTE = "UNIQUE-SOURCE-QUOTE-XYZZY"
        private const val STUDENT = "UNIQUE-STUDENT-ANSWER-XYZZY"
        private val UUID_PATTERN = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
    }
}
