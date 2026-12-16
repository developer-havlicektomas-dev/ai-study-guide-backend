package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.jobs.JobRecord
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.ScriptedChatModel
import dev.havlicek.studyguide.llm.response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.jobs.worker-count=0",
        "studyguide.dev.llm-ping-enabled=true",
        "studyguide.dev.entitlements-enabled=true",
        "studyguide.plans.free.daily-generations=2",
        "studyguide.plans.free.max-pages-per-upload=1",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PlanEnforcementTest.FakeModelConfig::class)
class PlanEnforcementTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
    @Autowired private val model: ScriptedChatModel,
    @Autowired private val quotas: QuotaStore,
    @Autowired private val hook: QuotaRefundHook,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun userAndModel() {
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("plan-" + UUID.randomUUID(), "plan@example.com")
        keys.register(userId, key, "test")
        model.next = { response(1000, 200, 50, 40, "pong") }
        model.prompts.clear()
    }

    @AfterEach
    fun deleteUser() {
        if (::userId.isInitialized) jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
    }

    @Test
    fun `the plan catalogue is public and names luna and terra`() {
        val body = mvc.get("/api/v1/plans").andExpect {
            status { isOk() }
        }.andReturn().response.contentAsString
        val plans = JsonMapper.builder().build().readTree(body).path("plans")
        val free = plans.first { it.path("plan").asString() == "FREE" }
        val pro = plans.first { it.path("plan").asString() == "PRO" }
        assertEquals(LlmDefaults.LUNA, free.path("model").asString())
        assertEquals(2, free.path("dailyGenerations").asInt())
        assertEquals(1, free.path("maxPagesPerUpload").asInt())
        assertEquals(0, BigDecimal("0.50").compareTo(free.path("monthlyCapUsd").decimalValue()))
        assertTrue(free.path("features").none { it.asString() == "HARD" })
        assertEquals(LlmDefaults.TERRA, pro.path("model").asString())
        assertEquals(50, pro.path("dailyGenerations").asInt())
        assertEquals(50, pro.path("maxPagesPerUpload").asInt())
        assertEquals(0, BigDecimal("15").compareTo(pro.path("monthlyCapUsd").decimalValue()))
        assertTrue(pro.path("features").any { it.asString() == "HARD" })
    }

    @Test
    fun `a downgrade switches the model on the next request and X-Plan is ignored`() {
        ping().andExpect {
            status { isOk() }
            jsonPath("$.plan") { value("FREE") }
            jsonPath("$.model") { value(LlmDefaults.LUNA) }
        }
        entitle("PRO").andExpect { jsonPath("$.effectivePlan") { value("PRO") } }
        ping().andExpect {
            status { isOk() }
            jsonPath("$.plan") { value("PRO") }
            jsonPath("$.model") { value(LlmDefaults.TERRA) }
        }
        entitle("PRO", status = "INACTIVE").andExpect { jsonPath("$.effectivePlan") { value("FREE") } }
        ping().andExpect {
            status { isOk() }
            jsonPath("$.model") { value(LlmDefaults.LUNA) }
        }
        entitle("PRO", expiresAt = "2000-01-01T00:00:00Z").andExpect { jsonPath("$.effectivePlan") { value("FREE") } }
        ping().andExpect {
            status { isOk() }
            jsonPath("$.model") { value(LlmDefaults.LUNA) }
        }
        entitle("FREE")
        ping(planHeader = "PRO").andExpect {
            status { isOk() }
            jsonPath("$.plan") { value("FREE") }
            jsonPath("$.model") { value(LlmDefaults.LUNA) }
        }
    }

    @Test
    fun `the daily generation counter stops at the limit and usage reports the remainder`() {
        repeat(2) {
            ping(job = "GENERATE").andExpect { status { isOk() } }
        }
        val blocked = ping(job = "GENERATE").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("QUOTA_EXCEEDED") }
            jsonPath("$.limit") { value(2) }
            jsonPath("$.used") { value(2) }
            jsonPath("$.counter") { value("GENERATION") }
        }.andReturn()
        val retryAfter = blocked.response.getHeader("Retry-After")?.toLongOrNull() ?: fail("missing Retry-After")
        assertTrue(retryAfter >= 1)
        assertTrue(blocked.response.contentAsString.contains("resetAt"))
        assertEquals(2, model.prompts.size)
        assertEquals(2, used("GENERATION"))

        val usage = JsonMapper.builder().build().readTree(
            mvc.get("/api/v1/usage") { header(API_KEY_HEADER, key) }.andExpect {
                status { isOk() }
                jsonPath("$.plan") { value("FREE") }
                jsonPath("$.monthlyResetsAt") { exists() }
                jsonPath("$.dailyResetsAt") { exists() }
            }.andReturn().response.contentAsString,
        )
        val generation = usage.path("quotas").first { it.path("counter").asString() == "GENERATION" }
        assertEquals(2, generation.path("used").asInt())
        assertEquals(2, generation.path("limit").asInt())
        assertEquals(0, generation.path("remaining").asInt())
    }

    @Test
    fun `a failed model call refunds the daily slot`() {
        model.next = { throw TimeoutException("timed out") }
        ping().andExpect { status { isGatewayTimeout() } }
        assertEquals(0, used("GRADE"))
        model.next = { response(1000, 200, 50, 40, "pong") }
        ping().andExpect { status { isOk() } }
        assertEquals(1, used("GRADE"))
    }

    @Test
    fun `the monthly cap blocks before a slot is taken`() {
        insertCost("0.500000")
        val blocked = ping(language = "cs").andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("MONTHLY_CAP_REACHED") }
            jsonPath("$.plan") { value("FREE") }
        }.andReturn()
        assertTrue(blocked.response.contentAsString.contains("Měsíční"))
        assertTrue((blocked.response.getHeader("Retry-After")?.toLongOrNull() ?: 0) >= 1)
        assertEquals(0, model.prompts.size)
        assertEquals(0, used("GRADE"))
    }

    @Test
    fun `hard difficulty and extra pages are 402 until the plan includes them`() {
        val documentId = readyDocument()
        val locked = mvc.post("/api/v1/study-sets") {
            header(API_KEY_HEADER, key)
            header("Accept-Language", "cs")
            contentType = MediaType.APPLICATION_JSON
            content = """{"documentIds":["$documentId"],"difficulty":"HARD"}"""
        }.andExpect {
            status { isEqualTo(402) }
            jsonPath("$.code") { value("PLAN_FEATURE_LOCKED") }
        }.andReturn().response.contentAsString
        assertTrue(locked.contains("neobsahuje"))
        assertEquals(0, used("GENERATION"))

        val pages = mvc.post("/api/v1/documents/text") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"a\u000cb"}"""
        }.andExpect {
            status { isEqualTo(402) }
            jsonPath("$.code") { value("PLAN_FEATURE_LOCKED") }
            jsonPath("$.limit") { value(1) }
            jsonPath("$.requested") { value(2) }
        }.andReturn().response.contentAsString
        assertTrue(pages.contains("pages"))
        assertEquals(0, used("PAGES"))

        entitle("PRO")
        mvc.post("/api/v1/study-sets") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"documentIds":["$documentId"],"difficulty":"HARD"}"""
        }.andExpect { status { isAccepted() } }
        mvc.post("/api/v1/documents/text") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"a\u000cb"}"""
        }.andExpect { status { isAccepted() } }
    }

    @Test
    fun `twenty parallel takes stop at the limit`() {
        val day = LocalDate.now(ZoneOffset.UTC)
        assertEquals(null, quotas.tryConsume(userId, day, QuotaCounter.ASK, 6, 5))
        assertEquals(0, quotas.used(userId, day, QuotaCounter.ASK))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(20)
        try {
            val futures = (1..20).map {
                pool.submit(Callable {
                    start.await(10, TimeUnit.SECONDS)
                    quotas.tryConsume(userId, day, QuotaCounter.ASK, 1, 5)
                })
            }
            start.countDown()
            val taken = futures.map { it.get(30, TimeUnit.SECONDS) }.filterNotNull()
            assertEquals(5, taken.size)
            assertEquals(setOf(1, 2, 3, 4, 5), taken.toSet())
            assertEquals(5, quotas.used(userId, day, QuotaCounter.ASK))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a failed job refunds its slot and a succeeded job keeps it`() {
        val day = LocalDate.now(ZoneOffset.UTC)
        assertEquals(1, quotas.tryConsume(userId, day, QuotaCounter.GRADE, 1, 5))
        val payload = json.createObjectNode()
        val quota = payload.putObject("quota")
        quota.put("counter", "GRADE")
        quota.put("day", day.toString())
        quota.put("amount", 1)
        hook.onFinally(job(JobStatus.SUCCEEDED, payload))
        assertEquals(1, quotas.used(userId, day, QuotaCounter.GRADE))
        hook.onFinally(job(JobStatus.FAILED, payload))
        assertEquals(0, quotas.used(userId, day, QuotaCounter.GRADE))
        hook.onFinally(job(JobStatus.CANCELLED, payload))
        assertEquals(0, quotas.used(userId, day, QuotaCounter.GRADE))
    }

    @Test
    fun `an unknown user cannot be entitled`() {
        mvc.put("/api/v1/dev/entitlements/${UUID.randomUUID()}") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"plan":"PRO"}"""
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    private fun ping(job: String? = null, planHeader: String? = null, language: String? = null) =
        mvc.post("/api/v1/dev/llm/ping") {
            header(API_KEY_HEADER, key)
            if (planHeader != null) header("X-Plan", planHeader)
            if (language != null) header("Accept-Language", language)
            contentType = MediaType.APPLICATION_JSON
            content = if (job == null) "{}" else """{"job":"$job"}"""
        }

    private fun entitle(plan: String, status: String? = null, expiresAt: String? = null) =
        mvc.put("/api/v1/dev/entitlements/$userId") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            val fields = mutableListOf(""""plan":"$plan"""")
            if (status != null) fields += """"status":"$status""""
            if (expiresAt != null) fields += """"expiresAt":"$expiresAt""""
            content = "{${fields.joinToString(",")}}"
        }.andExpect { status { isOk() } }

    private fun used(counter: String): Int = jdbc.sql(
        """
        SELECT COALESCE(SUM(used), 0) FROM usage_daily
        WHERE user_id = :id AND counter = :counter
        """.trimIndent()
    ).param("id", userId).param("counter", counter).query(Int::class.java).single()

    private fun readyDocument(): UUID {
        val id = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, language, mime, size_bytes, sha256, page_count
            ) VALUES (
                :id, :userId, 'Notes', 'TEXT', 'READY', 'en', 'text/plain', 4, :sha, 1
            )
            """.trimIndent()
        ).param("id", id).param("userId", userId).param("sha", "ab".repeat(32)).update()
        return id
    }

    private fun insertCost(cost: String) {
        jdbc.sql(
            """
            INSERT INTO llm_usage (
                user_id, operation, plan, model, effort, input_tokens, cached_tokens, output_tokens, reasoning_tokens,
                cost_usd, latency_ms, environment, created_at
            ) VALUES (
                :userId, 'GRADE', 'FREE', :model, 'none', 0, 0, 0, 0, :cost, 1, 'DEV', :at
            )
            """.trimIndent()
        )
            .param("userId", userId)
            .param("model", LlmDefaults.LUNA)
            .param("cost", BigDecimal(cost))
            .param("at", OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC))
            .update()
    }

    private fun job(status: JobStatus, payload: JsonNode) = JobRecord(
        id = UUID.randomUUID(),
        userId = userId,
        type = JobType.GRADE_ATTEMPT,
        status = status,
        payload = payload,
        result = null,
        error = null,
        progress = 0,
        message = null,
        attempts = 1,
        maxAttempts = 3,
        cancelRequested = false,
        idempotencyKey = null,
        createdAt = Instant.EPOCH,
        startedAt = null,
        finishedAt = Instant.EPOCH,
    )

    @TestConfiguration
    class FakeModelConfig {
        @Bean
        @Primary
        fun chatModel(): ScriptedChatModel = ScriptedChatModel { response(1000, 200, 50, 40, "pong") }
    }
}
