package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.jobs.JobService
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.llm.FakeOcrConfig
import dev.havlicek.studyguide.llm.FakeOcrTransport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.annotation.DirtiesContext.ClassMode
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.fail

/** The live Phase 3 runner claims EXTRACT_DOCUMENT. The context is closed afterwards so it cannot take later tests' jobs. */
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.jobs.worker-count=1",
        "studyguide.jobs.poll-interval=30ms",
        "studyguide.jobs.retry-base=20ms",
        "studyguide.jobs.retry-cap=40ms",
        "studyguide.jobs.shutdown-wait=2s",
        "studyguide.ocr.transport=fake",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FakeOcrConfig::class)
@DirtiesContext(classMode = ClassMode.AFTER_CLASS)
@Timeout(45, unit = TimeUnit.SECONDS)
class DocumentPipelineTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jobs: JobService,
    @Autowired private val documents: DocumentService,
    @Autowired private val storage: UploadStorage,
    @Autowired private val json: JsonMapper,
    @Autowired private val ocr: FakeOcrTransport,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun user() {
        ocr.reset()
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("pipe-" + UUID.randomUUID(), "student@example.com")
        keys.register(userId, key, "test")
    }

    @Test
    fun `a digital pdf becomes READY and the temp dir is empty`() {
        val (documentId, jobId) = upload(TestFiles.pdf("Hello from phase 4"), "notes.pdf", "application/pdf")
        await("pdf") {
            val job = jobs.get(userId, jobId)
            val doc = documents.get(userId, documentId)
            job.status == JobStatus.SUCCEEDED && doc.status == DocumentStatus.READY && !storage.exists(documentId)
        }
        mvc.get("/api/v1/documents/$documentId") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("READY") }
            jsonPath("$.pages[0].text") { value("Hello from phase 4") }
            jsonPath("$.pages[0].extraction") { value("TEXT_LAYER") }
            jsonPath("$.originalDeletedAt") { isNotEmpty() }
        }
        assertEquals(JobStatus.SUCCEEDED, jobs.get(userId, jobId).status)
        assertEquals(emptyList(), ocr.calls())
        assertFalse(storage.exists(documentId))
    }

    @Test
    fun `an image job succeeds with OCR text and the temp dir is empty`() {
        val (documentId, jobId) = upload(TestFiles.jpeg(16, 12), "photo.jpg", "image/jpeg")
        await("image") {
            val job = jobs.get(userId, jobId)
            job.status == JobStatus.SUCCEEDED && !storage.exists(documentId)
        }
        val job = jobs.get(userId, jobId)
        assertEquals(1, job.attempts)
        assertEquals(1, job.result!!.path("ocrPageCount").asInt())
        val doc = documents.get(userId, documentId)
        assertEquals(DocumentStatus.READY, doc.status)
        assertEquals(FakeOcrTransport.DEFAULT_TEXT, doc.pages.single().text)
        assertEquals(Extraction.OCR, doc.pages.single().extraction)
        assertEquals(1, ocr.calls().size)
        assertFalse(storage.exists(documentId))
    }

    private fun upload(bytes: ByteArray, filename: String, contentType: String): Pair<UUID, UUID> {
        val body = mvc.perform(
            multipart("/api/v1/documents")
                .file(MockMultipartFile("file", filename, contentType, bytes))
                .header(API_KEY_HEADER, key),
        ).andExpect(status().isAccepted()).andReturn().response.contentAsString
        val node = json.readTree(body).get(0)
        return UUID.fromString(node.path("documentId").asString()) to UUID.fromString(node.path("jobId").asString())
    }

    private fun await(label: String, probe: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(25)
        }
        fail("$label pipeline did not finish")
    }
}
