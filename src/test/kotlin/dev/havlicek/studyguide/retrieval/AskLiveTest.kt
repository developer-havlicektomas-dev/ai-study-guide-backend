package dev.havlicek.studyguide.retrieval

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Czech question over two English notes. Excluded from `./gradlew build`.
 * Run with `./gradlew liveTest` when OPENAI_API_KEY is set. The embeddings client is the real one;
 * the test profile's hash stand-in is overridden.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest(properties = ["studyguide.ask.embeddings=openai"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
class AskLiveTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val embed: EmbedDocumentHandler,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
    @Autowired private val guard: LlmGuard,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    @Timeout(3, unit = TimeUnit.MINUTES)
    fun `a czech question finds the photosynthesis page across two notes`() {
        val userId = users.upsertByFirebaseUid("live-ask-" + UUID.randomUUID(), null)
        val key = ApiKeyHasher.generate()
        keys.register(userId, key, "live-ask")
        val photo = insert(userId, PHOTO)
        val history = insert(userId, HISTORY)
        val logger = LoggerFactory.getLogger(AskService::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
        try {
            embed.embed(userId, photo, Plan.FREE, null)
            embed.embed(userId, history, Plan.FREE, null)
            val body = ask(key, """{"question":"Kde probíhá fotosyntéza?","documentIds":["$photo","$history"]}""")
            val done = json.readTree(frames(body).last { it.event == "done" }.data!!)
            val citations = done.path("citations")
            assertTrue(citations.size() >= 1)
            val top = citations.get(0)
            assertEquals(photo.toString(), top.path("documentId").asString())
            assertEquals(1, top.path("pageNo").asInt())
            val start = top.path("start").asInt()
            val end = top.path("end").asInt()
            assertEquals(PHOTO.substring(start, end), top.path("quote").asString())
            val logged = appender.list.joinToString("\n") { it.formattedMessage }
            assertTrue(!logged.contains("Kde probíhá"))
            assertTrue(!logged.contains("maple-leaf-chloroplast"))
            assertTrue(!logged.contains("Westphalia"))
        } finally {
            logger.detachAppender(appender)
            jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        }
    }

    private fun insert(userId: UUID, text: String): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, language, mime, size_bytes, sha256, page_count
            ) VALUES (
                :id, :userId, 'Notes', 'TEXT', 'READY', 'en', 'text/plain', :size, :sha, 1
            )
            """.trimIndent()
        ).param("id", id)
            .param("userId", userId)
            .param("size", text.length.toLong())
            .param("sha", "cd".repeat(32))
            .update()
        jdbc.sql(
            """
            INSERT INTO document_page (document_id, page_no, text, extraction, language)
            VALUES (:id, 1, :text, 'PASTED', 'en')
            """.trimIndent()
        ).param("id", id).param("text", text).update()
        return id
    }

    private fun ask(key: String, body: String): String {
        val result = mvc.post("/api/v1/ask") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            accept = MediaType.TEXT_EVENT_STREAM
            content = body
        }.andExpect {
            request { asyncStarted() }
            status { isOk() }
        }.andReturn()
        return mvc.perform(asyncDispatch(result)).andReturn().response.contentAsString
    }

    private fun frames(raw: String): List<AskFrame> = raw.split("\n\n").mapNotNull { frame ->
        if (frame.isBlank()) return@mapNotNull null
        var event: String? = null
        val data = StringBuilder()
        for (line in frame.split('\n')) {
            when {
                line.startsWith("event:") -> event = line.substringAfter(':').trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substringAfter(':').trim())
                }
            }
        }
        AskFrame(event, data.toString().ifEmpty { null })
    }

    private data class AskFrame(val event: String?, val data: String?)

    companion object {
        const val PHOTO: String =
            "Photosynthesis happens in the maple-leaf-chloroplast. Chlorophyll captures light and the plant stores sugar."
        const val HISTORY: String =
            "The Peace of Westphalia was signed in 1648 and ended the Thirty Years' War."
    }
}
