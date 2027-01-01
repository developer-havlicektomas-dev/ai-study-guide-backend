package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The kill switch must be a normal 503 before any SSE byte is written. A second context so the
 * flag is off without changing the other study tests.
 */
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.jobs.worker-count=0",
        "studyguide.llm.enabled=false",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FakeStudyChatConfig::class)
class ExplainKillSwitchTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val model: FakeStudyChatModel,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun user() {
        model.reset()
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("explain-off-" + UUID.randomUUID(), "off@example.com")
        keys.register(userId, key, "test")
    }

    @AfterEach
    fun cleanup() {
        if (::userId.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
    }

    @Test
    fun `kill switch is 503 before the stream starts`() {
        val documentId = UUID.randomUUID()
        val text = "Chloroplasts capture light and turn it into sugar."
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, language, mime, size_bytes, sha256, page_count
            ) VALUES (
                :id, :userId, 'Notes', 'TEXT', 'READY', 'en', 'text/plain', :size, :sha, 1
            )
            """.trimIndent(),
        ).param("id", documentId)
            .param("userId", userId)
            .param("size", text.length.toLong())
            .param("sha", "ab".repeat(32))
            .update()
        jdbc.sql(
            """
            INSERT INTO document_page (document_id, page_no, text, extraction, language)
            VALUES (:id, 1, :text, 'PASTED', 'en')
            """.trimIndent(),
        ).param("id", documentId).param("text", text).update()
        model.streamHandler = { error("model must not be called") }

        mvc.post("/api/v1/documents/$documentId/explain/stream") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            accept = MediaType.TEXT_EVENT_STREAM
            content = """{"language":"en"}"""
        }.andExpect {
            status { isServiceUnavailable() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("LLM_DISABLED") }
            jsonPath("$.status") { value(503) }
        }
        assertEquals(0, model.streamCalls)
        val rows = jdbc.sql("SELECT count(*) FROM llm_usage WHERE user_id = :id").param("id", userId).query(Long::class.java).single()
        assertEquals(0L, rows)
    }
}
