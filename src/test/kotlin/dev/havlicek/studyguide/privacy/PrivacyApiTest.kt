package dev.havlicek.studyguide.privacy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.intake.UploadStorage
import dev.havlicek.studyguide.jobs.ClaimedJob
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobFinalizer
import dev.havlicek.studyguide.jobs.JobHandlers
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobStore
import dev.havlicek.studyguide.jobs.WriteOutcome
import dev.havlicek.studyguide.llm.EMBEDDING_DIMENSIONS
import dev.havlicek.studyguide.retrieval.vectorLiteral
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Delete, export, retention and the log audit. Workers stay off. Each case owns its rows, because the
 * database is shared with the rest of the suite.
 */
@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(60, unit = TimeUnit.SECONDS)
class PrivacyApiTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val storage: UploadStorage,
    @Autowired private val retention: RetentionJob,
    @Autowired private val store: JobStore,
    @Autowired private val handlers: JobHandlers,
    @Autowired private val finalizer: JobFinalizer,
    @Autowired private val json: JsonMapper,
) {
    private val temps = mutableListOf<UUID>()

    @AfterEach
    fun removeTemps() {
        temps.forEach { storage.delete(it) }
    }

    @Test
    fun `delete removes one account and leaves the other`() {
        val firebase = "phase14-" + UUID.randomUUID()
        val (key, user) = user(firebase, "a@example.com")
        val other = user("phase14-b-" + UUID.randomUUID(), "b@example.com")
        val doc = document(user, "READY", "keep-this-page")
        val page = page(doc, "keep-this-page")
        chunk(user, doc, page, "keep-this-page")
        val job = job(user, "RUNNING", "{}")
        jdbc.sql("INSERT INTO job_event (job_id, seq, type, message) VALUES (:id, 1, 'started', 'working')")
            .param("id", job).update()
        val set = studySet(user, doc)
        val question = UUID.randomUUID()
        val attempt = attempt(user, set, question)
        jdbc.sql(
            """
            INSERT INTO usage_daily (user_id, usage_day, counter, used) VALUES (:id, CURRENT_DATE, 'ASK', 2)
            """.trimIndent()
        ).param("id", user).update()
        jdbc.sql(
            """
            INSERT INTO entitlement (user_id, plan, source, status) VALUES (:id, 'PRO', 'MANUAL', 'ACTIVE')
            """.trimIndent()
        ).param("id", user).update()
        val model = "phase14-" + UUID.randomUUID().toString().replace("-", "")
        jdbc.sql(
            """
            INSERT INTO llm_usage (
                user_id, operation, plan, model, input_tokens, output_tokens, cost_usd, latency_ms, environment
            ) VALUES (:id, 'EXPLAIN', 'FREE', :model, 10, 4, 1.250000, 12, 'DEV')
            """.trimIndent()
        ).param("id", user).param("model", model).update()
        val event = "phase14-" + UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO billing_event (id, type, app_user_id, payload, status)
            VALUES (:id, 'INITIAL_PURCHASE', :uid, '{"email":"hidden@example.com"}'::jsonb, 'PENDING')
            """.trimIndent()
        ).param("id", event).param("uid", firebase).update()
        storage.writeBounded(doc, "bytes".byteInputStream(), 100)
        temps += doc
        storage.writeBounded(other.second, "other".byteInputStream(), 100)
        temps += other.second
        val otherDoc = document(other.second, "READY", "other-page")
        page(otherDoc, "other-page")

        mvc.delete("/api/v1/me") { header(API_KEY_HEADER, key) }
            .andExpect { status { isNoContent() } }
        mvc.delete("/api/v1/me") { header(API_KEY_HEADER, key) }
            .andExpect { status { isUnauthorized() } }

        assertEquals(0, count("SELECT count(*)::int FROM app_user WHERE id = :id", user))
        assertEquals(0, count("SELECT count(*)::int FROM document WHERE user_id = :id", user))
        assertEquals(0, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", doc))
        assertEquals(0, count("SELECT count(*)::int FROM document_chunk WHERE document_id = :id", doc))
        assertEquals(0, count("SELECT count(*)::int FROM study_set WHERE user_id = :id", user))
        assertEquals(0, count("SELECT count(*)::int FROM quiz_attempt WHERE id = :id", attempt))
        assertEquals(0, count("SELECT count(*)::int FROM attempt_answer WHERE attempt_id = :id", attempt))
        assertEquals(0, count("SELECT count(*)::int FROM job WHERE id = :id", job))
        assertEquals(0, count("SELECT count(*)::int FROM job_event WHERE job_id = :id", job))
        assertEquals(0, count("SELECT count(*)::int FROM usage_daily WHERE user_id = :id", user))
        assertEquals(0, count("SELECT count(*)::int FROM entitlement WHERE user_id = :id", user))
        assertEquals(0, count("SELECT count(*)::int FROM api_key WHERE user_id = :id", user))
        assertFalse(storage.exists(doc))
        val ledger = jdbc.sql("SELECT user_id, cost_usd FROM llm_usage WHERE model = :model")
            .param("model", model)
            .query { rs, _ -> rs.getObject("user_id") to rs.getBigDecimal("cost_usd") }
            .single()
        assertEquals(null, ledger.first)
        assertEquals(0, ledger.second.compareTo(java.math.BigDecimal("1.250000")))
        val billing = jdbc.sql("SELECT app_user_id, payload::text AS payload, status FROM billing_event WHERE id = :id")
            .param("id", event)
            .query { rs, _ -> Triple(rs.getString("app_user_id"), rs.getString("payload"), rs.getString("status")) }
            .single()
        assertEquals(null, billing.first)
        assertTrue(billing.second.contains("redacted"))
        assertEquals("IGNORED", billing.third)

        assertEquals(1, count("SELECT count(*)::int FROM app_user WHERE id = :id", other.second))
        assertEquals(1, count("SELECT count(*)::int FROM document WHERE id = :id", otherDoc))
        assertEquals(1, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", otherDoc))
        assertTrue(storage.exists(other.second))

        val again = users.upsertByFirebaseUid(firebase, "a@example.com")
        assertNotEquals(user, again)
        val fresh = ApiKeyHasher.generate()
        keys.register(again, fresh, "test")
        assertEquals(0, count("SELECT count(*)::int FROM document WHERE user_id = :id", again))
        mvc.delete("/api/v1/me") { header(API_KEY_HEADER, fresh) }
            .andExpect { status { isNoContent() } }
        assertEquals(0, count("SELECT count(*)::int FROM app_user WHERE id = :id", again))
    }

    @Test
    fun `export is a json attachment of the stored rows without vectors`() {
        val (key, user) = user("phase14-export-" + UUID.randomUUID(), "export@example.com")
        val doc = document(user, "READY", "export-page-text")
        val page = page(doc, "export-page-text")
        chunk(user, doc, page, "export-page-text")
        studySet(user, doc)
        val question = UUID.randomUUID()
        attempt(user, studySetId(user), question)
        job(user, "SUCCEEDED", """{"documentId":"$doc"}""")
        jdbc.sql(
            """
            INSERT INTO entitlement (user_id, plan, source, status) VALUES (:id, 'FREE', 'MANUAL', 'ACTIVE')
            """.trimIndent()
        ).param("id", user).update()
        jdbc.sql(
            """
            INSERT INTO usage_daily (user_id, usage_day, counter, used) VALUES (:id, CURRENT_DATE, 'ASK', 3)
            """.trimIndent()
        ).param("id", user).update()

        mvc.get("/api/v1/me/export") { header(API_KEY_HEADER, key) }
            .andExpect { status { isOk() } }
            .andExpect { header().string("Content-Disposition", "attachment; filename=\"study-guide-export.json\"") }
            .andExpect { jsonPath("$.profile.email").value("export@example.com") }
            .andExpect { jsonPath("$.profile.id").value(user.toString()) }
            .andExpect { jsonPath("$.consent.ageConfirmed15Plus").exists() }
            .andExpect { jsonPath("$.entitlement.plan").value("FREE") }
            .andExpect { jsonPath("$.usage.daily[0].counter").value("ASK") }
            .andExpect { jsonPath("$.usage.daily[0].used").value(3) }
            .andExpect { jsonPath("$.documents[0].pages[0].text").value("export-page-text") }
            .andExpect { jsonPath("$.documents[0].chunkCount").value(1) }
            .andExpect { jsonPath("$.documents[0].embedding").doesNotExist() }
            .andExpect { jsonPath("$.studySets[0].content.title").value("Notes") }
            .andExpect { jsonPath("$.attempts[0].status").value("GRADED") }
            .andExpect { jsonPath("$.attempts[0].answers[0].verdict").value("CORRECT") }
            .andExpect { jsonPath("$.jobs[0].type").value("EXTRACT_DOCUMENT") }
            .andExpect { jsonPath("$.jobs[0].payload").doesNotExist() }
            .andExpect { jsonPath("$.jobs[0].result").doesNotExist() }
    }

    @Test
    fun `a sentinel note never reaches the logs`() {
        val (key, user) = user("phase14-log-" + UUID.randomUUID(), null)
        val sentinel = "SENTINEL-NOTE-7f3a"
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val previous = root.level
        root.level = Level.DEBUG
        root.addAppender(appender)
        try {
            val body = mvc.post("/api/v1/documents/text") {
                header(API_KEY_HEADER, key)
                contentType = MediaType.APPLICATION_JSON
                content = """{"title":"Notes","text":"$sentinel"}"""
            }.andExpect { status { isAccepted() } }.andReturn().response.contentAsString
            val node = json.readTree(body)
            drive(UUID.fromString(node.path("jobId").asString()))
            val exported = mvc.get("/api/v1/me/export") { header(API_KEY_HEADER, key) }
                .andExpect { status { isOk() } }
                .andReturn().response.contentAsString
            assertTrue(exported.contains(sentinel))
            val leaked = appender.list.filter { event ->
                event.formattedMessage.contains(sentinel) ||
                    event.throwableProxy?.message?.contains(sentinel) == true
            }
            assertTrue(leaked.isEmpty(), leaked.joinToString { it.loggerName + ": " + it.formattedMessage })
            assertNotEquals(user, UUID(0, 0))
        } finally {
            root.detachAppender(appender)
            root.level = previous
        }
    }

    @Test
    fun `retention drops inactive notes and old failed pages`() {
        val inactive = user("phase14-old-" + UUID.randomUUID(), null).second
        val active = user("phase14-new-" + UUID.randomUUID(), null).second
        jdbc.sql("UPDATE app_user SET last_active_at = now() - interval '13 months' WHERE id = :id")
            .param("id", inactive).update()
        val oldDoc = document(inactive, "READY", "inactive-page")
        page(oldDoc, "inactive-page")
        studySet(inactive, oldDoc)
        job(inactive, "SUCCEEDED", "{}")
        jdbc.sql(
            """
            INSERT INTO entitlement (user_id, plan, source, status) VALUES (:id, 'FREE', 'MANUAL', 'ACTIVE')
            """.trimIndent()
        ).param("id", inactive).update()
        storage.writeBounded(oldDoc, "old".byteInputStream(), 100)
        temps += oldDoc

        val kept = document(active, "READY", "active-page")
        page(kept, "active-page")

        val failed = document(active, "FAILED", "failed-page")
        page(failed, "failed-page")
        jdbc.sql("UPDATE document SET created_at = now() - interval '48 hours' WHERE id = :id")
            .param("id", failed).update()
        storage.writeBounded(failed, "failed".byteInputStream(), 100)
        temps += failed

        val young = document(active, "FAILED", "young-page")
        page(young, "young-page")
        storage.writeBounded(young, "young".byteInputStream(), 100)
        temps += young

        val cancelledDoc = document(active, "PROCESSING", "cancelled-page")
        page(cancelledDoc, "cancelled-page")
        jdbc.sql("UPDATE document SET created_at = now() - interval '48 hours' WHERE id = :id")
            .param("id", cancelledDoc).update()
        val cancelledJob = job(active, "CANCELLED", """{"documentId":"$cancelledDoc"}""")
        jdbc.sql("UPDATE job SET type = 'EXTRACT_DOCUMENT' WHERE id = :id").param("id", cancelledJob).update()

        val stale = UUID.randomUUID()
        storage.writeBounded(stale, "stale".byteInputStream(), 100)
        temps += stale
        storage.markModified(stale, Instant.now().minusSeconds(2 * 3600))

        val report = retention.run()
        assertFalse(report.skipped)
        assertTrue(report.inactiveAccounts >= 1)
        assertTrue(report.failedDocuments >= 2)
        assertTrue(report.staleTempFiles >= 1)

        assertEquals(1, count("SELECT count(*)::int FROM app_user WHERE id = :id", inactive))
        assertEquals(0, count("SELECT count(*)::int FROM document WHERE user_id = :id", inactive))
        assertEquals(0, count("SELECT count(*)::int FROM study_set WHERE user_id = :id", inactive))
        assertEquals(0, count("SELECT count(*)::int FROM job WHERE user_id = :id", inactive))
        assertEquals(1, count("SELECT count(*)::int FROM entitlement WHERE user_id = :id", inactive))
        assertFalse(storage.exists(oldDoc))

        assertEquals(1, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", kept))
        assertEquals(0, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", failed))
        assertEquals(0, count("SELECT count(*)::int FROM document_chunk WHERE document_id = :id", failed))
        assertEquals("FAILED", statusOf(failed))
        assertFalse(storage.exists(failed))
        assertEquals(1, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", young))
        assertTrue(storage.exists(young))
        assertEquals(0, count("SELECT count(*)::int FROM document_page WHERE document_id = :id", cancelledDoc))
        assertFalse(storage.exists(stale))

        val again = retention.run()
        assertFalse(again.skipped)
        assertEquals(0, again.failedDocuments)
    }

    private fun user(uid: String, email: String?): Pair<String, UUID> {
        val key = ApiKeyHasher.generate()
        val id = users.upsertByFirebaseUid(uid, email)
        keys.register(id, key, "test")
        return key to id
    }

    private fun document(owner: UUID, status: String, text: String): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, language, mime, size_bytes, sha256, page_count
            ) VALUES (
                :id, :user, 'Notes', 'TEXT', :status, 'en', 'text/plain', :size, :sha, :pages
            )
            """.trimIndent()
        ).param("id", id)
            .param("user", owner)
            .param("status", status)
            .param("size", text.length.toLong())
            .param("sha", "ab".repeat(32))
            .param("pages", if (status == "READY") 1 else null)
            .update()
        return id
    }

    private fun page(documentId: UUID, text: String): UUID {
        jdbc.sql(
            """
            INSERT INTO document_page (document_id, page_no, text, extraction, language)
            VALUES (:id, 1, :text, 'PASTED', 'en')
            """.trimIndent()
        ).param("id", documentId).param("text", text).update()
        return jdbc.sql("SELECT id FROM document_page WHERE document_id = :id AND page_no = 1")
            .param("id", documentId).query(UUID::class.java).single()
    }

    private fun chunk(owner: UUID, documentId: UUID, pageId: UUID, text: String) {
        jdbc.sql(
            """
            INSERT INTO document_chunk (
                user_id, document_id, page_id, page_no, start_offset, end_offset, content, embedding
            ) VALUES (
                :user, :doc, :page, 1, 0, :end, :text, CAST(:embedding AS vector)
            )
            """.trimIndent()
        ).param("user", owner)
            .param("doc", documentId)
            .param("page", pageId)
            .param("end", text.length)
            .param("text", text)
            .param("embedding", vectorLiteral(FloatArray(EMBEDDING_DIMENSIONS) { 0.01f }))
            .update()
    }

    private fun job(owner: UUID, status: String, payload: String): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO job (id, user_id, type, status, payload, locked_by, locked_at, started_at)
            VALUES (
                :id, :user, 'EXTRACT_DOCUMENT', :status, CAST(:payload AS jsonb),
                CASE WHEN :status = 'RUNNING' THEN 'worker' ELSE NULL END,
                CASE WHEN :status = 'RUNNING' THEN now() ELSE NULL END,
                CASE WHEN :status = 'RUNNING' THEN now() ELSE NULL END
            )
            """.trimIndent()
        ).param("id", id).param("user", owner).param("status", status).param("payload", payload).update()
        return id
    }

    private fun studySet(owner: UUID, documentId: UUID): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO study_set (
                id, user_id, document_ids, kinds, options, status, content, language, language_source
            ) VALUES (
                :id, :user, ARRAY[CAST(:doc AS uuid)], ARRAY['QUIZ']::text[], '{}'::jsonb, 'READY',
                '{"title":"Notes"}'::jsonb, 'en', 'request'
            )
            """.trimIndent()
        ).param("id", id).param("user", owner).param("doc", documentId).update()
        return id
    }

    private fun studySetId(owner: UUID): UUID =
        jdbc.sql("SELECT id FROM study_set WHERE user_id = :id ORDER BY created_at DESC LIMIT 1")
            .param("id", owner).query(UUID::class.java).single()

    private fun attempt(owner: UUID, setId: UUID, question: UUID): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO quiz_attempt (
                id, user_id, study_set_id, status, score, max_score, questions, finished_at, graded_at
            ) VALUES (
                :id, :user, :set, 'GRADED', 1, 1, CAST(:questions AS jsonb), now(), now()
            )
            """.trimIndent()
        ).param("id", id).param("user", owner).param("set", setId)
            .param("questions", """{"items":[{"id":"$question","stem":"What is light?"}]}""")
            .update()
        jdbc.sql(
            """
            INSERT INTO attempt_answer (id, attempt_id, question_id, response, score, verdict, feedback, graded_by)
            VALUES (
                :id, :attempt, :question, '{"text":"light"}'::jsonb, 1, 'CORRECT', '{"text":"yes"}'::jsonb,
                'DETERMINISTIC'
            )
            """.trimIndent()
        ).param("id", UUID.randomUUID()).param("attempt", id).param("question", question).update()
        return id
    }

    private fun count(sql: String, id: UUID): Int =
        jdbc.sql(sql).param("id", id).query(Int::class.java).single()

    private fun statusOf(id: UUID): String =
        jdbc.sql("SELECT status FROM document WHERE id = :id").param("id", id).query(String::class.java).single()

    private fun drive(jobId: UUID) {
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'RUNNING', locked_by = 'privacy-test', locked_at = now(),
                started_at = COALESCE(started_at, now()), attempts = attempts + 1
            WHERE id = :id AND status = 'QUEUED'
            """.trimIndent()
        ).param("id", jobId).update()
        if (updated != 1) return
        val job = store.find(jobId) ?: return
        val claimed = ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, "privacy-test")
        val ctx = JobContext(
            claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, store,
        )
        try {
            val result = handlers.require(claimed.type).handle(ctx)
            assertEquals(WriteOutcome.APPLIED, store.markSucceeded(claimed, result))
        } catch (e: JobPermanentException) {
            assertEquals(WriteOutcome.APPLIED, store.markFailed(claimed, e.code, e.message ?: e.code))
        }
        finalizer.run(jobId)
    }
}
