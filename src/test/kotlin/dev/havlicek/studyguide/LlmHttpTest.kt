package dev.havlicek.studyguide

import com.openai.core.http.Headers
import com.openai.errors.InternalServerException
import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.llm.CallTicket
import dev.havlicek.studyguide.llm.CallTicketHolder
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.response
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.observation.ChatModelObservationContext
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder", "studyguide.dev.llm-ping-enabled=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(LlmHttpTest.FakeModelConfig::class)
class LlmHttpTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val model: dev.havlicek.studyguide.llm.ScriptedChatModel,
    @Autowired private val registry: ObservationRegistry,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun userAndModel() {
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("llm-" + UUID.randomUUID(), "llm@example.com")
        keys.register(userId, key, "test")
        model.next = { response(1000, 200, 50, 40, "pong") }
        model.prompts.clear()
        jdbc.sql("DELETE FROM llm_usage WHERE model = 'cap-probe'").update()
    }

    /** DEV rows count toward the dev/eval budget. Leave them and a few runs trip the $8 refuse-at. */
    @AfterEach
    fun deleteUsageRows() {
        if (::userId.isInitialized) {
            jdbc.sql("DELETE FROM llm_usage WHERE user_id = :userId").param("userId", userId).update()
        }
    }

    @Test
    fun `ping returns the routed call and books it once`() {
        mvc.post("/api/v1/dev/llm/ping") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect {
            status { isOk() }
            jsonPath("$.job") { value("GRADE") }
            jsonPath("$.plan") { value("FREE") }
            jsonPath("$.model") { value(LlmDefaults.LUNA) }
            jsonPath("$.effort") { value("none") }
            jsonPath("$.inputTokens") { value(1000) }
            jsonPath("$.cachedTokens") { value(200) }
            jsonPath("$.outputTokens") { value(50) }
            jsonPath("$.reasoningTokens") { value(40) }
            jsonPath("$.costUsd") { value(0.000107) }
            jsonPath("$.latencyMs") { isNumber() }
        }
        val rows = rowsFor(userId)
        assertEquals(1, rows.size)
        assertEquals(1000, rows.single().input)
        assertEquals(200, rows.single().cached)
        assertEquals(50, rows.single().output)
        assertEquals(40, rows.single().reasoning)
        assertEquals(0, BigDecimal("0.000107").compareTo(rows.single().cost))
        assertEquals(LlmDefaults.LUNA, rows.single().model)
        assertEquals("GRADE", rows.single().operation)
    }

    @Test
    fun `a timeout is 504 and a 503 is LLM_UNAVAILABLE, each booked once as zeros`() {
        model.next = { throw TimeoutException("timed out reading the note") }
        val timeout = mvc.post("/api/v1/dev/llm/ping") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"job":"ASK"}"""
        }.andExpect {
            status { isGatewayTimeout() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("LLM_TIMEOUT") }
            jsonPath("$.status") { value(504) }
            jsonPath("$.type") { value("urn:studyguide:error:llm-timeout") }
        }.andReturn().response.contentAsString
        assertFalse(timeout.contains("note"))
        assertFalse(timeout.contains("Reply with"))
        assertEquals(1, rowsFor(userId).size)
        assertEquals(0, rowsFor(userId).single().input)
        assertEquals(0, rowsFor(userId).single().output)

        model.next = {
            throw InternalServerException.builder().statusCode(503).headers(Headers.builder().build()).build()
        }
        val unavailable = mvc.post("/api/v1/dev/llm/ping") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect {
            status { isServiceUnavailable() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("LLM_UNAVAILABLE") }
            jsonPath("$.status") { value(503) }
        }.andReturn().response.contentAsString
        assertFalse(unavailable.contains("Reply with"))
        assertEquals(2, rowsFor(userId).size)
        assertTrue(rowsFor(userId).all { it.input == 0 && it.output == 0 })
    }

    @Test
    fun `usage reports month-to-date, today, plan and the monthly cap`() {
        val today = LocalDate.now(ZoneOffset.UTC)
        insert(userId, today.atTime(12, 0).toInstant(ZoneOffset.UTC), 10, 1, 4, 2, "0.100000")
        insert(userId, today.minusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC), 5, 0, 2, 0, "0.050000")
        val body = mvc.get("/api/v1/usage") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.plan") { value("FREE") }
            jsonPath("$.monthlyCapUsd") { value(0.50) }
            jsonPath("$.month.calls") { isNumber() }
            jsonPath("$.month.inputTokens") { isNumber() }
            jsonPath("$.month.cachedTokens") { isNumber() }
            jsonPath("$.month.outputTokens") { isNumber() }
            jsonPath("$.month.reasoningTokens") { isNumber() }
            jsonPath("$.month.costUsd") { isNumber() }
            jsonPath("$.today.calls") { isNumber() }
            jsonPath("$.today.inputTokens") { isNumber() }
            jsonPath("$.today.costUsd") { isNumber() }
        }.andReturn().response.contentAsString
        val json = JsonMapper.builder().build().readTree(body)
        val monthCalls = if (today.dayOfMonth == 1) 1 else 2
        val monthInput = if (today.dayOfMonth == 1) 10 else 15
        val monthCost = if (today.dayOfMonth == 1) BigDecimal("0.100000") else BigDecimal("0.150000")
        assertEquals(monthCalls, json.path("month").path("calls").asInt())
        assertEquals(monthInput.toLong(), json.path("month").path("inputTokens").asLong())
        assertEquals(1L, json.path("month").path("cachedTokens").asLong())
        assertEquals(0, monthCost.compareTo(json.path("month").path("costUsd").decimalValue()))
        assertEquals(1, json.path("today").path("calls").asInt())
        assertEquals(10L, json.path("today").path("inputTokens").asLong())
        assertEquals(1L, json.path("today").path("cachedTokens").asLong())
        assertEquals(4L, json.path("today").path("outputTokens").asLong())
        assertEquals(2L, json.path("today").path("reasoningTokens").asLong())
        assertEquals(0, BigDecimal("0.100000").compareTo(json.path("today").path("costUsd").decimalValue()))
        assertEquals(0, BigDecimal("0.50").compareTo(json.path("monthlyCapUsd").decimalValue()))
    }

    @Test
    fun `usage and ping require a key`() {
        mvc.get("/api/v1/usage").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
        }
        mvc.post("/api/v1/dev/llm/ping").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `dev entitlements are not registered unless the flag is on`() {
        mvc.put("/api/v1/dev/entitlements/$userId") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"plan":"PRO"}"""
        }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `the monthly cap is a 429 and does not call the model`() {
        insert(userId, Instant.now(), 0, 0, 0, 0, "0.500000")
        mvc.post("/api/v1/dev/llm/ping") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect {
            status { isTooManyRequests() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("MONTHLY_CAP_REACHED") }
            jsonPath("$.plan") { value("FREE") }
        }
        assertEquals(0, model.prompts.size)
    }

    @Test
    fun `global daily cap and the dev budget are distinct refusals`() {
        val probeUser = users.upsertByFirebaseUid("probe-" + UUID.randomUUID(), null)
        try {
            insert(probeUser, Instant.now(), 0, 0, 0, 0, "5.000000", modelName = "cap-probe")
            mvc.post("/api/v1/dev/llm/ping") {
                header(API_KEY_HEADER, key)
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }.andExpect {
                status { isTooManyRequests() }
                jsonPath("$.code") { value("GLOBAL_DAILY_CAP_REACHED") }
            }
            assertEquals(0, model.prompts.size)
        } finally {
            jdbc.sql("DELETE FROM llm_usage WHERE model = 'cap-probe'").update()
        }

        try {
            // Forty days ago, so the row counts toward the all-time dev budget and not toward today's global cap.
            insert(probeUser, Instant.now().minusSeconds(40L * 24 * 60 * 60), 0, 0, 0, 0, "8.000000", modelName = "cap-probe")
            mvc.post("/api/v1/dev/llm/ping") {
                header(API_KEY_HEADER, key)
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }.andExpect {
                status { isServiceUnavailable() }
                jsonPath("$.code") { value("DEV_BUDGET_REACHED") }
            }
        } finally {
            jdbc.sql("DELETE FROM llm_usage WHERE model = 'cap-probe'").update()
        }
    }

    @Test
    fun `the observation handler books a chat observation exactly once`() {
        val ticket = CallTicket(userId, null, LlmJob.GRADE, Plan.FREE, LlmDefaults.LUNA, "none")
        CallTicketHolder.set(ticket)
        try {
            val context = ChatModelObservationContext.builder().prompt(Prompt("ping")).provider("openai").build()
            Observation.createNotStarted("gen_ai.client.operation", { context }, registry).observe<Unit> {
                context.setResponse(response(7, 1, 3, 2, "pong"))
            }
        } finally {
            CallTicketHolder.clear()
        }
        val rows = rowsFor(userId)
        assertEquals(1, rows.size)
        assertEquals(7, rows.single().input)
        assertEquals(1, rows.single().cached)
        assertEquals(3, rows.single().output)
        assertEquals(2, rows.single().reasoning)
        assertEquals("GRADE", rows.single().operation)
    }

    private fun rowsFor(userId: UUID): List<UsageRow> = jdbc.sql(
        """
        SELECT model, operation, input_tokens, cached_tokens, output_tokens, reasoning_tokens, cost_usd
        FROM llm_usage WHERE user_id = :userId ORDER BY created_at
        """.trimIndent()
    ).param("userId", userId).query { rs, _ ->
        UsageRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getBigDecimal(7))
    }.list()

    private fun insert(
        userId: UUID, at: Instant, input: Int, cached: Int, output: Int, reasoning: Int, cost: String, modelName: String = LlmDefaults.LUNA,
    ) {
        jdbc.sql(
            """
            INSERT INTO llm_usage (
                user_id, operation, plan, model, effort, input_tokens, cached_tokens, output_tokens, reasoning_tokens,
                cost_usd, latency_ms, environment, created_at
            ) VALUES (
                :userId, 'GRADE', 'FREE', :model, 'none', :input, :cached, :output, :reasoning,
                :cost, 1, 'DEV', :at
            )
            """.trimIndent()
        )
            .param("userId", userId).param("model", modelName)
            .param("input", input).param("cached", cached).param("output", output).param("reasoning", reasoning)
            .param("cost", BigDecimal(cost)).param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
            .update()
    }

    private data class UsageRow(val model: String, val operation: String, val input: Int, val cached: Int, val output: Int, val reasoning: Int, val cost: BigDecimal)

    @TestConfiguration
    class FakeModelConfig {
        @Bean
        @Primary
        fun chatModel(): dev.havlicek.studyguide.llm.ScriptedChatModel =
            dev.havlicek.studyguide.llm.ScriptedChatModel { response(1000, 200, 50, 40, "pong") }
    }
}
