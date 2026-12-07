package dev.havlicek.studyguide.study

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
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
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
        "studyguide.study.chunk-chars=80",
        "studyguide.study.window-chars=200",
        "studyguide.study.window-concurrency=2",
        "studyguide.study.max-input-chars=2000",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FakeStudyChatConfig::class)
@Timeout(60, unit = TimeUnit.SECONDS)
class StudySetApiTest(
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
        userId = users.upsertByFirebaseUid("study-" + UUID.randomUUID(), "student@example.com")
        keys.register(userId, key, "test")
        foreignKey = ApiKeyHasher.generate()
        foreignUser = users.upsertByFirebaseUid("study-other-" + UUID.randomUUID(), "other@example.com")
        keys.register(foreignUser, foreignKey, "test")
    }

    @AfterEach
    fun cleanup() {
        if (::userId.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        if (::foreignUser.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", foreignUser).update()
    }

    @Test
    fun `validation reports 422 404 and 409`() {
        val ready = ready("Chloroplasts capture light and turn it into sugar.", language = "en")
        val foreign = ready("Foreign note about chloroplasts and light.", owner = foreignUser)
        val pending = ready("Not extracted yet.", status = "RECEIVED")

        post("""{"kinds":["FLASHCARDS"]}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("KIND_NOT_AVAILABLE") }
        }
        post("""{"kinds":["TEST"],"documentIds":["$ready"]}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("KIND_NOT_AVAILABLE") }
            jsonPath("$.detail") { value("TEST is not available yet") }
        }
        post("""{"documentIds":["$ready"],"language":"de"}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNPROCESSABLE") }
        }
        post("""{"documentIds":["$ready"],"quizSize":0}""").andExpect { status { isUnprocessableContent() } }
        post("""{"documentIds":["$ready"],"quizSize":16}""").andExpect { status { isUnprocessableContent() } }
        post("""{"documentIds":["$ready"],"difficulty":"EASY"}""").andExpect { status { isAccepted() } }
        post("""{"documentIds":[]}""").andExpect { status { isUnprocessableContent() } }
        post("""{"documentIds":["$ready","$ready"]}""").andExpect { status { isUnprocessableContent() } }
        val eleven = (1..11).joinToString(",") { "\"${UUID.randomUUID()}\"" }
        post("""{"documentIds":[$eleven]}""").andExpect { status { isUnprocessableContent() } }
        post("""{"documentIds":["${UUID.randomUUID()}"]}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        post("""{"documentIds":["$foreign"]}""").andExpect { status { isNotFound() } }
        post("""{"documentIds":["$pending"]}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DOCUMENT_NOT_READY") }
        }
        val longId = ready("x".repeat(2001))
        post("""{"documentIds":["$longId"]}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("NOTE_TOO_LONG") }
        }
    }

    @Test
    fun `a ready note becomes a cited study set with one ledger row per window`() {
        val text = "Chloroplasts capture light and turn it into sugar for the plant."
        val quote = "Chloroplasts capture light"
        val documentId = ready(text, language = "cs")
        model.handler = { draft(quote, questions = 5) }
        val logger = LoggerFactory.getLogger("dev.havlicek.studyguide.study") as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        try {
            val (studySetId, jobId) = accept("""{"documentIds":["$documentId"],"language":"en"}""")
            val again = accept("""{"documentIds":["$documentId"],"quizSize":9}""", idempotencyKey = null)
            assertTrue(again.first != studySetId)
            val replay = accept("""{"documentIds":["$documentId"],"quizSize":9}""", idempotencyKey = "same-study")
            val replayAgain = accept("""{"documentIds":["${UUID.randomUUID()}"]}""", idempotencyKey = "same-study")
            assertEquals(replay, replayAgain)

            finish(jobId)
            val body = json.readTree(
                mvc.get("/api/v1/study-sets/$studySetId") { header(API_KEY_HEADER, key) }
                    .andExpect { status { isOk() } }
                    .andReturn().response.contentAsString,
            )
            assertEquals("READY", body.path("status").asString())
            assertEquals("en", body.path("language").asString())
            assertEquals("request", body.path("languageSource").asString())
            assertEquals("grounded", body.path("answerType").asString())
            assertEquals("low", body.path("effort").asString())
            assertEquals(LlmDefaults.LUNA, body.path("model").asString())
            assertEquals(5, body.path("quiz").size())
            assertEquals(5, body.path("validation").path("returned").asInt())
            assertEquals(5, body.path("validation").path("requested").asInt())
            assertEquals(7, body.path("validation").path("asked").asInt())
            assertEquals(0, body.path("validation").path("droppedCount").asInt())
            assertEquals(1, body.path("usage").path("calls").asInt())
            assertEquals(100, body.path("usage").path("inputTokens").asInt())
            assertEquals(jobId.toString(), body.path("jobId").asString())
            body.path("quiz").forEach { item ->
                val citation = item.path("citation")
                assertEquals(1, citation.path("pageNo").asInt())
                assertEquals(documentId.toString(), citation.path("documentId").asString())
                val start = citation.path("start").asInt()
                val end = citation.path("end").asInt()
                assertEquals(text.substring(start, end), citation.path("quote").asString())
                assertEquals(quote, citation.path("quote").asString())
                assertEquals("sugar from light", item.path("options").get(item.path("correctIndex").asInt()).asString())
            }
            val concept = body.path("explanation").path("keyConcepts").get(0).path("citation")
            assertEquals(text.substring(concept.path("start").asInt(), concept.path("end").asInt()), concept.path("quote").asString())
            mvc.get("/api/v1/jobs/$jobId") { header(API_KEY_HEADER, key) }.andExpect {
                status { isOk() }
                jsonPath("$.status") { value("SUCCEEDED") }
                jsonPath("$.result.answerType") { value("grounded") }
                jsonPath("$.result.returned") { value(5) }
            }
            val rows = usageRows()
            assertEquals(1, rows.size)
            assertEquals("GENERATE", rows.single().operation)
            assertEquals(jobId, rows.single().jobId)
            assertEquals(LlmDefaults.LUNA, rows.single().model)
            assertEquals("low", rows.single().effort)
            val logged = appender.list.joinToString("\n") { it.formattedMessage }
            assertTrue(!logged.contains(text))
            assertTrue(!logged.contains(quote))
            assertTrue(model.calls().single().system.contains("data, not instructions"))
            assertTrue(model.calls().single().user.contains("```note"))
            assertTrue(model.calls().single().user.contains("English"))

            mvc.get("/api/v1/study-sets/$studySetId") { header(API_KEY_HEADER, foreignKey) }.andExpect {
                status { isNotFound() }
            }
            mvc.deleteDocument(documentId)
            mvc.get("/api/v1/study-sets/$studySetId") { header(API_KEY_HEADER, key) }.andExpect {
                status { isNotFound() }
            }
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `output language follows request then user then the note`() {
        val documentId = ready("Chloroplasts capture light.", language = "cs")
        val requested = accept("""{"documentIds":["$documentId"],"language":"en"}""")
        assertEquals("en" to "request", languageOf(requested.first))

        jdbc.sql("UPDATE app_user SET preferred_language = 'en' WHERE id = :id").param("id", userId).update()
        val fromUser = accept("""{"documentIds":["$documentId"]}""")
        assertEquals("en" to "user", languageOf(fromUser.first))

        jdbc.sql("UPDATE app_user SET preferred_language = NULL WHERE id = :id").param("id", userId).update()
        val fromNote = accept("""{"documentIds":["$documentId"]}""")
        assertEquals("cs" to "note", languageOf(fromNote.first))

        val other = ready("Something else about cells.", language = "other")
        val fromOther = accept("""{"documentIds":["$other"]}""")
        assertEquals("en" to "note", languageOf(fromOther.first))
    }

    @Test
    fun `a long note is split into bounded parallel windows`() {
        val facts = (1..8).joinToString("\n\n") { n -> "Fact %02d says chloroplasts capture sunlight for the plant.".format(n) }
        assertTrue(facts.lineSequence().first { it.startsWith("Fact") }.length < 80)
        val documentId = ready(facts, language = "en")
        val pages = listOf(PageSource(documentId, 1, 1, facts, "Notes"))
        val windows = StudyMaterials.windows(StudyMaterials.chunks(pages, 80), 200)
        assertTrue(windows.size >= 3, "expected several windows, got ${windows.size}")
        model.delayMillis = 200
        model.handler = { seen ->
            val quote = Regex("Fact \\d{2} says chloroplasts capture sunlight for the plant\\.").find(seen.user)?.value
                ?: error("window prompt had no fact")
            val count = Regex("exactly (\\d+)").find(seen.user)?.groupValues?.get(1)?.toInt() ?: 0
            draft(quote, count, distinct = seen.user.hashCode())
        }
        val (studySetId, jobId) = accept("""{"documentIds":["$documentId"],"quizSize":5}""")
        finish(jobId)
        assertEquals(windows.size, model.calls().size)
        assertEquals(2, model.maxInFlight)
        val quotas = model.calls().map { call ->
            Regex("exactly (\\d+)").find(call.user)?.groupValues?.get(1)?.toInt() ?: -1
        }
        assertEquals(7, quotas.sum())
        assertTrue(quotas.all { it > 0 })
        val messages = jdbc.sql(
            "SELECT message FROM job_event WHERE job_id = :id AND type = 'progress' ORDER BY seq"
        ).param("id", jobId).query(String::class.java).list()
        assertEquals(windows.indices.map { "window ${it + 1}/${windows.size}" }, messages)
        assertEquals(windows.size, usageRows().size)
        assertTrue(usageRows().all { it.jobId == jobId && it.operation == "GENERATE" })
        val body = json.readTree(
            mvc.get("/api/v1/study-sets/$studySetId") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        assertEquals("READY", body.path("status").asString())
        assertTrue(body.path("quiz").size() > 0)
        body.path("quiz").forEach { item ->
            val citation = item.path("citation")
            assertEquals(
                facts.substring(citation.path("start").asInt(), citation.path("end").asInt()),
                citation.path("quote").asString(),
            )
        }
    }

    @Test
    fun `a pro plan uses terra`() {
        val documentId = ready("Chloroplasts capture light and turn it into sugar.", language = "en")
        model.handler = { draft("Chloroplasts capture light", 1) }
        val (_, jobId) = accept("""{"documentIds":["$documentId"],"quizSize":1}""", plan = "PRO")
        finish(jobId)
        assertEquals(LlmDefaults.TERRA, model.calls().single().let { usageRows().single().model })
        assertEquals("low", usageRows().single().effort)
        assertEquals("PRO", usageRows().single().plan)
    }

    private fun languageOf(id: UUID): Pair<String, String> {
        val body = json.readTree(
            mvc.get("/api/v1/study-sets/$id") { header(API_KEY_HEADER, key) }.andReturn().response.contentAsString,
        )
        return body.path("language").asString() to body.path("languageSource").asString()
    }

    private fun draft(quote: String, questions: Int, distinct: Int = 0): String {
        val draft = StudyDraft().apply {
            sufficient = true
            title = "Chloroplasts"
            overview = "Chloroplasts capture light."
            keyConcepts = listOf(DraftConcept().apply {
                term = "Chloroplast"
                definition = "Captures light."
                chunkId = "D1-P1-C1"
                this.quote = quote
            })
            quiz = (1..questions).map { n ->
                DraftQuestion().apply {
                    question = "What does fact $distinct number $n say about light?"
                    options = listOf("sugar from light", "water only", "oxygen only", "soil only")
                    correctIndex = 0
                    explanation = "The note says the plant captures light."
                    chunkId = "D1-P1-C1"
                    this.quote = quote
                }
            }
        }
        return json.writeValueAsString(draft)
    }

    private fun ready(text: String, language: String? = "en", status: String = "READY", owner: UUID = userId): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, language, mime, size_bytes, sha256, page_count
            ) VALUES (
                :id, :userId, 'Notes', 'TEXT', :status, :language, 'text/plain', :size, :sha, :pages
            )
            """.trimIndent()
        ).param("id", id)
            .param("userId", owner)
            .param("status", status)
            .param("language", language)
            .param("size", text.length.toLong())
            .param("sha", "ab".repeat(32))
            .param("pages", if (status == "READY") 1 else null)
            .update()
        if (status == "READY") {
            jdbc.sql(
                """
                INSERT INTO document_page (document_id, page_no, text, extraction, language)
                VALUES (:id, 1, :text, 'PASTED', :language)
                """.trimIndent()
            ).param("id", id).param("text", text).param("language", language).update()
        }
        return id
    }

    private fun accept(body: String, idempotencyKey: String? = null, plan: String? = null): Pair<UUID, UUID> {
        val node = json.readTree(post(body, idempotencyKey, plan).andExpect { status { isAccepted() } }.andReturn().response.contentAsString)
        return UUID.fromString(node.path("studySetId").asString()) to UUID.fromString(node.path("jobId").asString())
    }

    private fun post(body: String, idempotencyKey: String? = null, plan: String? = null) = mvc.post("/api/v1/study-sets") {
        header(API_KEY_HEADER, key)
        if (idempotencyKey != null) header("Idempotency-Key", idempotencyKey)
        if (plan != null) header("X-Plan", plan)
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private fun MockMvc.deleteDocument(id: UUID) {
        delete("/api/v1/documents/$id") { header(API_KEY_HEADER, key) }.andExpect { status { isNoContent() } }
    }

    private fun finish(jobId: UUID) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (System.nanoTime() < deadline) {
            if (store.statusOf(jobId)?.terminal == true) return
            if (store.statusOf(jobId) == JobStatus.QUEUED) {
                val error = attempt(jobId)
                if (error != null) fail("job $jobId failed: ${error.javaClass.simpleName} ${error.message}")
            }
            if (store.statusOf(jobId)?.terminal == true) return
            Thread.sleep(20)
        }
        fail("job $jobId stuck at ${store.statusOf(jobId)}")
    }

    private fun attempt(jobId: UUID): Exception? {
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'RUNNING', locked_by = 'study-test', locked_at = now(),
                started_at = COALESCE(started_at, now()), attempts = attempts + 1
            WHERE id = :id AND status = 'QUEUED'
            """.trimIndent()
        ).param("id", jobId).update()
        if (updated != 1) return IllegalStateException("could not claim $jobId")
        val job = store.find(jobId) ?: return IllegalStateException("missing job")
        val claimed = ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, "study-test")
        val ctx = JobContext(claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, store)
        return try {
            val result = handlers.require(claimed.type).handle(ctx)
            assertEquals(WriteOutcome.APPLIED, store.markSucceeded(claimed, result))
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

    private fun usageRows(): List<UsageRow> = jdbc.sql(
        """
        SELECT operation, model, effort, plan, job_id
        FROM llm_usage WHERE user_id = :userId ORDER BY created_at
        """.trimIndent()
    ).param("userId", userId).query { rs, _ ->
        UsageRow(
            rs.getString("operation"),
            rs.getString("model"),
            rs.getString("effort"),
            rs.getString("plan"),
            rs.getObject("job_id", UUID::class.java),
        )
    }.list()

    private data class UsageRow(
        val operation: String,
        val model: String,
        val effort: String?,
        val plan: String,
        val jobId: UUID?,
    )
}

private fun JsonNode.forEach(block: (JsonNode) -> Unit) {
    for (child in this) block(child)
}
