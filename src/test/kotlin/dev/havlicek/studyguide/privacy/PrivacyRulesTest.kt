package dev.havlicek.studyguide.privacy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.json.JsonMapper as Jackson2Mapper
import dev.havlicek.studyguide.api.ApiExceptionHandler
import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.OcrCallSpec
import dev.havlicek.studyguide.llm.OcrPrompts
import dev.havlicek.studyguide.llm.embeddingRequest
import dev.havlicek.studyguide.llm.ocrRequest
import dev.havlicek.studyguide.llm.safetyIdentifier
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivacyRulesTest {
    @Test
    fun `the safety identifier is an hmac and not the user id`() {
        val user = UUID.randomUUID()
        val hash = safetyIdentifier(user, "phase14-salt")
        assertTrue(hash.matches(Regex("^[0-9a-f]{64}$")))
        assertFalse(hash.contains(user.toString()))
        val plain = MessageDigest.getInstance("SHA-256")
            .digest(("phase14-salt" + user).toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertFalse(hash == plain)
        assertEquals(hash, safetyIdentifier(user, "phase14-salt"))
    }

    @Test
    fun `rate buckets cover upload ask explain export and billing sync`() {
        assertEquals(RateBucket.UPLOAD, RatePaths.bucket("POST", "/api/v1/documents"))
        assertEquals(RateBucket.UPLOAD, RatePaths.bucket("POST", "/api/v1/documents/text"))
        assertEquals(RateBucket.ASK, RatePaths.bucket("POST", "/api/v1/ask"))
        assertEquals(RateBucket.EXPLAIN, RatePaths.bucket("POST", "/api/v1/documents/${UUID.randomUUID()}/explain/stream"))
        assertEquals(RateBucket.EXPORT, RatePaths.bucket("GET", "/api/v1/me/export"))
        assertEquals(RateBucket.BILLING_SYNC, RatePaths.bucket("POST", "/api/v1/billing/sync"))
        assertEquals(null, RatePaths.bucket("GET", "/api/v1/me"))
        assertEquals(null, RatePaths.bucket("DELETE", "/api/v1/me"))
    }

    @Test
    fun `json log format selects the ecs encoder`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(MapPropertySource("test", mapOf("LOG_FORMAT" to "json")))
        LogFormatEnvironmentPostProcessor().postProcessEnvironment(env, SpringApplication())
        assertEquals("ecs", env.getProperty("logging.structured.format.console"))
    }

    @Test
    fun `an unexpected exception does not log its message`() {
        val logger = LoggerFactory.getLogger(ApiExceptionHandler::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val previous = logger.level
        logger.level = Level.ERROR
        logger.addAppender(appender)
        try {
            ApiExceptionHandler().unexpected(RuntimeException("SENTINEL-NOTE-7f3a"))
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        val text = appender.list.joinToString("\n") { event ->
            event.formattedMessage + (event.throwableProxy?.message ?: "")
        }
        assertTrue(text.contains("RuntimeException"))
        assertFalse(text.contains("SENTINEL-NOTE-7f3a"))
    }

    @Test
    fun `ops meters count tokens cost latency and quota rejections`() {
        val registry = SimpleMeterRegistry()
        val metrics = OpsMetrics(registry)
        metrics.recordLlm("ASK", "gpt-6-luna", "FREE", 3, 4, BigDecimal("0.010000"))
        metrics.recordJob("EXTRACT_DOCUMENT", "SUCCEEDED", 12)
        metrics.recordQuotaRejection("ASK", "FREE")
        assertEquals(3.0, registry.counter("llm.tokens", "job", "ASK", "model", "gpt-6-luna", "plan", "FREE", "direction", "in").count())
        assertEquals(4.0, registry.counter("llm.tokens", "job", "ASK", "model", "gpt-6-luna", "plan", "FREE", "direction", "out").count())
        assertEquals(0.01, registry.counter("llm.cost.usd", "job", "ASK", "model", "gpt-6-luna", "plan", "FREE").count(), 0.000001)
        assertEquals(1.0, registry.counter("job.outcome", "type", "EXTRACT_DOCUMENT", "outcome", "SUCCEEDED").count())
        assertEquals(1.0, registry.counter("quota.rejections", "counter", "ASK", "plan", "FREE").count())
        assertTrue(registry.find("job.latency").timer()!!.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS) >= 12.0)
    }

    @Test
    fun `an embedding request sends the hash as user and does not store a flag`() {
        val user = UUID.randomUUID()
        val hash = safetyIdentifier(user, "phase14-salt")
        val params = embeddingRequest(listOf("note text"), LlmDefaults.EMBEDDING, hash)
        val mapper = Class.forName("com.openai.core.ObjectMappers").getMethod("jsonMapper").invoke(null) as Jackson2Mapper
        val body = mapper.writeValueAsString(params._body())
        assertTrue(body.contains(hash), body)
        assertFalse(body.contains(user.toString()), body)
        assertFalse(body.contains("\"store\":true") || body.contains("\"store\": true"), body)
        val ocr = ocrRequest(
            OcrCallSpec(
                model = LlmDefaults.LUNA,
                effort = "none",
                maxOutputTokens = 32,
                timeout = Duration.ofSeconds(5),
                safetyIdentifier = hash,
                systemText = OcrPrompts.SYSTEM,
                userText = OcrPrompts.USER,
                image = byteArrayOf(1),
                mimeType = "image/png",
                detail = "high",
                jsonSchema = OcrPrompts.JSON_SCHEMA,
                schemaName = OcrPrompts.SCHEMA_NAME,
            ),
        )
        val ocrBody = mapper.writeValueAsString(ocr._body())
        assertTrue(ocrBody.contains("\"store\":false") || ocrBody.contains("\"store\": false"))
        assertTrue(ocrBody.contains(hash))
        assertFalse(ocrBody.contains(user.toString()))
    }
}
