package dev.havlicek.studyguide.intake

import ch.qos.logback.classic.Level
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
import dev.havlicek.studyguide.llm.FakeOcrConfig
import dev.havlicek.studyguide.llm.FakeOcrTransport
import dev.havlicek.studyguide.llm.LlmDefaults
import org.junit.jupiter.api.AfterEach
import org.springframework.context.annotation.Import
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Workers are off. Jobs are driven with the real handler, store and onFinally hook, so a Phase 3 runner
 * left alive by another test class cannot race these cases. [DocumentPipelineTest] covers the live worker.
 */
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.dev.plan-override-enabled=true",
        "studyguide.jobs.worker-count=0",
        "studyguide.uploads.free.max-bytes-per-file=65536",
        "studyguide.ocr.transport=fake",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FakeOcrConfig::class)
@Timeout(45, unit = TimeUnit.SECONDS)
class DocumentIntakeTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val store: JobStore,
    @Autowired private val handlers: JobHandlers,
    @Autowired private val finalizer: JobFinalizer,
    @Autowired private val documents: DocumentService,
    @Autowired private val storage: UploadStorage,
    @Autowired private val sweeper: UploadTempSweeper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
    @Autowired private val ocr: FakeOcrTransport,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun user() {
        ocr.reset()
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("doc-" + UUID.randomUUID(), "student@example.com")
        keys.register(userId, key, "test")
    }

    @AfterEach
    fun removeTemps() {
        storage.childIds().forEach { storage.delete(it) }
    }

    @Test
    fun `jpeg and png are accepted and a fake type or a mismatched claim is rejected`() {
        val jpeg = TestFiles.jpeg(12, 8)
        val png = TestFiles.png(12, 8)
        val accepted = accepted(postFiles(part("photo.jpg", "image/jpeg", jpeg), part("scan.png", "image/png", png)))
        assertEquals(2, accepted.size)
        val jpegDoc = documents.get(userId, accepted[0].documentId)
        assertEquals("image/jpeg", jpegDoc.mime)
        assertEquals(SourceKind.IMAGE, jpegDoc.sourceKind)
        assertEquals(sha256(jpeg), jpegDoc.sha256)
        assertEquals(jpeg.size.toLong(), jpegDoc.sizeBytes)
        assertEquals(DocumentStatus.RECEIVED, jpegDoc.status)

        val marker = "PLAINTEXT-NOT-A-PDF-7f3a"
        val before = storage.childIds().toSet()
        val fake = postFiles(part("notes.pdf", "application/pdf", marker.encodeToByteArray()))
            .andExpect(status().`is`(415))
            .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA"))
            .andReturn().response.contentAsString
        assertFalse(fake.contains(marker))
        assertEquals(before, storage.childIds().toSet())

        postFiles(part("photo.png", "image/png", jpeg))
            .andExpect(status().`is`(415))
            .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA"))
        assertEquals(before, storage.childIds().toSet())
    }

    @Test
    fun `an oversized upload is 413 and leaves no file behind`() {
        val before = storage.childIds().toSet()
        val big = ByteArray(70_000)
        big[0] = 0xFF.toByte()
        big[1] = 0xD8.toByte()
        big[2] = 0xFF.toByte()
        postFiles(part("big.jpg", "image/jpeg", big))
            .andExpect(status().`is`(413))
            .andExpect(jsonPath("$.code").value("PAYLOAD_TOO_LARGE"))
        assertEquals(before, storage.childIds().toSet())
    }

    @Test
    fun `too many files and too many pages follow the plan`() {
        val before = storage.childIds().toSet()
        val six = Array(6) { part("p$it.png", "image/png", TestFiles.png(4, 4)) }
        postFiles(*six)
            .andExpect(status().`is`(422))
            .andExpect(jsonPath("$.code").value("TOO_MANY_FILES"))
        assertEquals(before, storage.childIds().toSet())

        val pages = TestFiles.pdf(*Array(21) { "p$it" })
        assertTrue(pages.size < 60_000, "fixture is ${pages.size} bytes, so this must fail on pages rather than size")
        postFiles(part("long.pdf", "application/pdf", pages))
            .andExpect(status().isPaymentRequired())
            .andExpect(jsonPath("$.code").value("PLAN_FEATURE_LOCKED"))
            .andExpect(jsonPath("$.limit").value(10))
        assertEquals(before, storage.childIds().toSet())

        val overCeiling = TestFiles.pdf(*Array(51) { "p$it" })
        postFiles(part("huge.pdf", "application/pdf", overCeiling))
            .andExpect(status().`is`(422))
            .andExpect(jsonPath("$.code").value("TOO_MANY_PAGES"))
        assertEquals(before, storage.childIds().toSet())

        val pro = accepted(postFiles(part("long.pdf", "application/pdf", pages), plan = "PRO"))
        assertEquals(1, pro.size)
        assertEquals(DocumentStatus.RECEIVED, documents.get(userId, pro[0].documentId).status)
    }

    @Test
    fun `pdf text layer is stored per page and the original is deleted`() {
        val bytes = TestFiles.pdf("Alpha page", null)
        val sha = sha256(bytes)
        val (documentId, jobId) = accepted(postFiles(part("notes.pdf", "application/pdf", bytes))).single()
        assertTrue(storage.exists(documentId))
        finish(jobId)

        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("READY") }
            jsonPath("$.sourceKind") { value("PDF") }
            jsonPath("$.mime") { value("application/pdf") }
            jsonPath("$.sha256") { value(sha) }
            jsonPath("$.sizeBytes") { value(bytes.size) }
            jsonPath("$.pageCount") { value(2) }
            jsonPath("$.pages[0].text") { value("Alpha page") }
            jsonPath("$.pages[0].extraction") { value("TEXT_LAYER") }
            jsonPath("$.pages[1].text") { value(FakeOcrTransport.DEFAULT_TEXT) }
            jsonPath("$.pages[1].extraction") { value("OCR") }
            jsonPath("$.pages[1].language") { value("en") }
            jsonPath("$.pages[1].model") { value(LlmDefaults.LUNA) }
            jsonPath("$.originalDeletedAt") { isNotEmpty() }
        }
        assertEquals(1, ocr.calls().size)
        val jobBody = mvc.get("/api/v1/jobs/$jobId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("SUCCEEDED") }
            jsonPath("$.result.pageCount") { value(2) }
            jsonPath("$.result.ocrPageCount") { value(1) }
            jsonPath("$.result.pagesWithoutText") { value(0) }
        }.andReturn().response.contentAsString
        assertFalse(jobBody.contains("Alpha page"))
        assertFalse(storage.exists(documentId))
    }

    @Test
    fun `pasted text is split on form feeds into pages`() {
        val text = "Příliš žluťoučký\u000Cdruhá strana"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val body = json.createObjectNode()
        body.put("title", "Poznámky")
        body.put("text", text)
        val raw = mvc.post("/api/v1/documents/text") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = json.writeValueAsString(body)
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.documentId") { isNotEmpty() }
            jsonPath("$.jobId") { isNotEmpty() }
        }.andReturn().response.contentAsString
        val node = json.readTree(raw)
        val documentId = UUID.fromString(node.path("documentId").asString())
        finish(UUID.fromString(node.path("jobId").asString()))

        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.title") { value("Poznámky") }
            jsonPath("$.sourceKind") { value("TEXT") }
            jsonPath("$.mime") { value("text/plain") }
            jsonPath("$.status") { value("READY") }
            jsonPath("$.sha256") { value(sha256(bytes)) }
            jsonPath("$.sizeBytes") { value(bytes.size) }
            jsonPath("$.pageCount") { value(2) }
            jsonPath("$.pages[0].text") { value("Příliš žluťoučký") }
            jsonPath("$.pages[0].extraction") { value("PASTED") }
            jsonPath("$.pages[1].text") { value("druhá strana") }
            jsonPath("$.pages[1].extraction") { value("PASTED") }
        }
        assertFalse(storage.exists(documentId))
    }

    @Test
    fun `an image is OCR'd into a READY document and the temp file is deleted`() {
        val (documentId, jobId) = accepted(postFiles(part("photo.jpg", "image/jpeg", TestFiles.jpeg(10, 10)))).single()
        finish(jobId)
        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("READY") }
            jsonPath("$.pages[0].text") { value(FakeOcrTransport.DEFAULT_TEXT) }
            jsonPath("$.pages[0].extraction") { value("OCR") }
            jsonPath("$.originalDeletedAt") { isNotEmpty() }
        }
        mvc.get("/api/v1/jobs/$jobId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("SUCCEEDED") }
            jsonPath("$.attempts") { value(1) }
            jsonPath("$.result.ocrPageCount") { value(1) }
        }
        assertEquals(1, ocr.calls().size)
        assertFalse(storage.exists(documentId))
    }

    @Test
    fun `cancel deletes the temp file`() {
        val (documentId, jobId) = accepted(postFiles(part("notes.pdf", "application/pdf", TestFiles.pdf("Later")))).single()
        assertTrue(storage.exists(documentId))
        mvc.post("/api/v1/jobs/$jobId/cancel") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }
        await { settled(jobId) && !storage.exists(documentId) }
        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.error.code") { value("CANCELLED") }
            jsonPath("$.originalDeletedAt") { isNotEmpty() }
        }
    }

    @Test
    fun `another user gets 404 and delete removes the text`() {
        val (documentId, jobId) = accepted(postFiles(part("notes.pdf", "application/pdf", TestFiles.pdf("Mine")))).single()
        finish(jobId)
        val (otherKey, _) = userWithKey("other-" + UUID.randomUUID())
        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        mvc.delete("/api/v1/documents/$documentId") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isNotFound() }
        }
        assertEquals("READY", documents.get(userId, documentId).status.name)
        mvc.get("/api/v1/documents") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(0) }
        }

        mvc.delete("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNoContent() }
        }
        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNotFound() }
        }
        mvc.get("/api/v1/documents") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(0) }
        }
        val pages = jdbc.sql("SELECT count(*) FROM document_page WHERE document_id = :id")
            .param("id", documentId).query(Long::class.java).single()
        assertEquals(0L, pages)
        mvc.delete("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNotFound() }
        }
    }

    @Test
    fun `extracted text and file bytes are not written to the log`() {
        val sentinel = "SENTINEL-PHASE4-7f3a"
        val logger = LoggerFactory.getLogger("dev.havlicek.studyguide") as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val previous = logger.level
        logger.level = Level.TRACE
        logger.addAppender(appender)
        try {
            val (documentId, jobId) = accepted(postFiles(part("notes.pdf", "application/pdf", TestFiles.pdf(sentinel)))).single()
            finish(jobId)
            val detail = mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }
                .andReturn().response.contentAsString
            assertTrue(detail.contains(sentinel), "the page text should be stored even though it must not be logged")
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        val leaked = appender.list.filter { event ->
            val text = buildString {
                append(event.formattedMessage)
                event.throwableProxy?.message?.let { append(' ').append(it) }
            }
            text.contains(sentinel)
        }
        assertTrue(leaked.isEmpty(), "log contained the page text: ${leaked.map { it.formattedMessage }}")
    }

    @Test
    fun `the sweeper removes a crashed leftover and leaves a fresh directory`() {
        val old = accepted(postFiles(part("old.pdf", "application/pdf", TestFiles.pdf("Old")))).single()
        storage.markModified(old.documentId, Instant.now().minus(Duration.ofMinutes(20)))
        val fresh = accepted(postFiles(part("new.png", "image/png", TestFiles.png(6, 6)))).single()
        sweeper.sweep()
        assertFalse(storage.exists(old.documentId))
        assertTrue(storage.exists(fresh.documentId))
        val deletedAt = documents.get(userId, old.documentId).originalDeletedAt
        assertTrue(deletedAt != null, "startup and the schedule both call sweep, which stamps originalDeletedAt")
    }

    @Test
    fun `missing credentials, an empty body and a blank paste are rejected`() {
        mvc.post("/api/v1/documents/text") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"hello"}"""
        }.andExpect { status { isUnauthorized() } }

        mvc.perform(multipart("/api/v1/documents").header(API_KEY_HEADER, key))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))

        mvc.post("/api/v1/documents/text") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"  "}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    private fun postFiles(vararg files: MockMultipartFile, plan: String? = null): ResultActions {
        var request = multipart("/api/v1/documents").header(API_KEY_HEADER, key)
        if (plan != null) request = request.header("X-Plan", plan)
        files.forEach { request = request.file(it) }
        return mvc.perform(request)
    }

    private fun part(filename: String, contentType: String, bytes: ByteArray) =
        MockMultipartFile("file", filename, contentType, bytes)

    private fun accepted(result: ResultActions): List<AcceptedDocument> {
        val node = json.readTree(
            result.andExpect(status().isAccepted()).andReturn().response.contentAsString,
        )
        return (0 until node.size()).map { index ->
            val item = node.get(index)
            AcceptedDocument(
                UUID.fromString(item.path("documentId").asString()),
                UUID.fromString(item.path("jobId").asString()),
            )
        }
    }

    /** Claims this job only, runs the handler, then the once-only finally hook. */
    private fun finish(jobId: UUID) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < deadline) {
            if (settled(jobId)) return
            if (store.statusOf(jobId) == JobStatus.QUEUED) drive(jobId)
            if (settled(jobId)) return
            Thread.sleep(20)
        }
        fail("job $jobId stuck at ${store.statusOf(jobId)}")
    }

    private fun drive(jobId: UUID) {
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'RUNNING', locked_by = 'doc-test', locked_at = now(),
                started_at = COALESCE(started_at, now()), attempts = attempts + 1
            WHERE id = :id AND status = 'QUEUED'
            """.trimIndent()
        ).param("id", jobId).update()
        if (updated != 1) return
        val job = store.find(jobId) ?: return
        val claimed = ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, "doc-test")
        val ctx = JobContext(claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, store)
        try {
            val result = handlers.require(claimed.type).handle(ctx)
            assertEquals(WriteOutcome.APPLIED, store.markSucceeded(claimed, result))
        } catch (e: JobPermanentException) {
            assertEquals(WriteOutcome.APPLIED, store.markFailed(claimed, e.code, e.message ?: e.code))
        }
        finalizer.run(jobId)
    }

    private fun settled(jobId: UUID): Boolean {
        val status = store.statusOf(jobId) ?: return false
        if (!status.terminal) return false
        return jdbc.sql("SELECT finally_ran_at IS NOT NULL FROM job WHERE id = :id")
            .param("id", jobId).query(Boolean::class.java).single()
    }

    private fun await(probe: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(20)
        }
        fail("condition not met")
    }

    private fun userWithKey(uid: String): Pair<String, UUID> {
        val apiKey = ApiKeyHasher.generate()
        val id = users.upsertByFirebaseUid(uid, null)
        keys.register(id, apiKey, "test")
        return apiKey to id
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
