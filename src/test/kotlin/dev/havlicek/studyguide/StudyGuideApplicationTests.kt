package dev.havlicek.studyguide

import org.junit.jupiter.api.Test
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import kotlin.test.assertEquals
import kotlin.test.assertIs

@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@ActiveProfiles("test")
class StudyGuideApplicationTests(
    @Autowired private val chatModel: ChatModel,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `context loads with the Responses API chat model`() {
        assertIs<OpenAiResponsesChatModel>(chatModel)
    }

    @Test
    fun `flyway created the phase 1 tables and pgvector is available`() {
        val tables = jdbc.sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN ('app_user', 'api_key') ORDER BY 1")
            .query(String::class.java).list()
        assertEquals(listOf("api_key", "app_user"), tables)
        assertEquals(1, jdbc.sql("SELECT count(*) FROM pg_extension WHERE extname = 'vector'").query(Int::class.java).single())
    }
}
