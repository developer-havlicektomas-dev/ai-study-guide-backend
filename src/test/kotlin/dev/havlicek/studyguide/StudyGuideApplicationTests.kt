package dev.havlicek.studyguide

import com.openai.client.OpenAIClient
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmProperties
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.PlanFeature
import dev.havlicek.studyguide.plans.PlanProperties
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@ActiveProfiles("test")
class StudyGuideApplicationTests(
    @Autowired private val chatModel: ChatModel,
    @Autowired private val openAiClient: OpenAIClient,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val llm: LlmProperties,
    @Autowired private val profiles: ModelProfiles,
    @Autowired private val plans: PlanProperties,
) {
    @Test
    fun `context loads with the Responses API chat model`() {
        assertIs<OpenAiResponsesChatModel>(chatModel)
    }

    @Test
    fun `flyway created the tables and pgvector is available`() {
        val tables = jdbc.sql(
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'public' AND table_name IN (
                'app_user', 'api_key', 'llm_usage', 'job', 'job_event', 'study_set', 'document_chunk',
                'billing_event', 'entitlement', 'usage_daily'
            )
            ORDER BY 1
            """.trimIndent()
        ).query(String::class.java).list()
        assertEquals(
            listOf(
                "api_key", "app_user", "billing_event", "document_chunk", "entitlement", "job", "job_event",
                "llm_usage", "study_set", "usage_daily",
            ),
            tables,
        )
        val preferred = jdbc.sql(
            """
            SELECT is_nullable, column_default
            FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'app_user' AND column_name = 'preferred_language'
            """.trimIndent()
        ).query { rs, _ -> rs.getString("is_nullable") to rs.getString("column_default") }.single()
        assertEquals("YES", preferred.first)
        assertEquals(null, preferred.second)
        val age = jdbc.sql(
            """
            SELECT data_type, is_nullable, column_default
            FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'app_user' AND column_name = 'age_confirmed_15_plus'
            """.trimIndent()
        ).query { rs, _ -> Triple(rs.getString("data_type"), rs.getString("is_nullable"), rs.getString("column_default")) }.single()
        assertEquals("boolean", age.first)
        assertEquals("NO", age.second)
        assertTrue(age.third?.contains("false") == true)
        val birth = jdbc.sql(
            """
            SELECT count(*) FROM information_schema.columns
            WHERE table_schema = 'public' AND table_name = 'app_user' AND column_name ~* 'birth'
            """.trimIndent()
        ).query(Int::class.java).single()
        assertEquals(0, birth)
        assertEquals(1, jdbc.sql("SELECT count(*) FROM pg_extension WHERE extname = 'vector'").query(Int::class.java).single())
    }

    @Test
    fun `yaml binds prices, caps and the routing table`() {
        assertIs<OpenAIClient>(openAiClient)
        assertEquals(0, BigDecimal("1.00").compareTo(llm.prices.getValue(LlmDefaults.TERRA).inputPerMillion))
        assertEquals(0, BigDecimal("0.05").compareTo(llm.prices.getValue(LlmDefaults.TERRA).cachedInputPerMillion))
        assertEquals(0, BigDecimal("5.00").compareTo(llm.prices.getValue(LlmDefaults.TERRA).outputPerMillion))
        assertEquals(0, BigDecimal("0.10").compareTo(llm.prices.getValue(LlmDefaults.LUNA).inputPerMillion))
        assertEquals(0, BigDecimal("0.02").compareTo(llm.prices.getValue(LlmDefaults.EMBEDDING).inputPerMillion))
        assertEquals(0, BigDecimal.ONE.compareTo(llm.longContextPriceFactor))
        assertEquals(272_000L, llm.longContextInputLimit)
        assertEquals(0, BigDecimal("0.50").compareTo(llm.caps.freeMonthlyUsd))
        assertEquals(0, BigDecimal("15").compareTo(llm.caps.proMonthlyUsd))
        assertEquals(3, plans.free.dailyGenerations)
        assertEquals(20, plans.free.dailyAsks)
        assertEquals(20, plans.free.dailyGrades)
        assertEquals(20, plans.free.dailyPages)
        assertEquals(10, plans.free.maxPagesPerUpload)
        assertEquals(0, BigDecimal("0.50").compareTo(plans.free.monthlyUsd))
        assertFalse(plans.free.features.map { it.uppercase() }.contains(PlanFeature.HARD.name))
        assertEquals(50, plans.pro.dailyGenerations)
        assertEquals(200, plans.pro.dailyAsks)
        assertEquals(300, plans.pro.dailyPages)
        assertEquals(50, plans.pro.maxPagesPerUpload)
        assertEquals(0, BigDecimal("15").compareTo(plans.pro.monthlyUsd))
        assertTrue(plans.pro.features.map { it.uppercase() }.contains(PlanFeature.HARD.name))
        assertEquals(0, BigDecimal("10").compareTo(llm.caps.devBudgetUsd))
        assertEquals(0, BigDecimal("8").compareTo(llm.caps.devRefuseAtUsd))
        assertEquals(LlmDefaults.LUNA, profiles.resolve(LlmJob.GRADE, Plan.FREE).model)
        assertEquals("none", profiles.resolve(LlmJob.GRADE, Plan.FREE).effort)
        assertEquals(LlmDefaults.TERRA, profiles.resolve(LlmJob.ASK, Plan.PRO).model)
        assertEquals("low", profiles.resolve(LlmJob.ASK, Plan.PRO).effort)
        assertEquals(LlmDefaults.EMBEDDING, profiles.resolve(LlmJob.EMBED, Plan.PRO).model)
        assertEquals(LlmDefaults.LUNA, profiles.resolve(LlmJob.EXPLAIN, Plan.FREE).model)
        assertEquals("none", profiles.resolve(LlmJob.EXPLAIN, Plan.FREE).effort)
        assertEquals(1024, profiles.resolve(LlmJob.EXPLAIN, Plan.FREE).maxOutputTokens)
        assertEquals(LlmDefaults.TERRA, profiles.resolve(LlmJob.EXPLAIN, Plan.PRO).model)
    }
}
