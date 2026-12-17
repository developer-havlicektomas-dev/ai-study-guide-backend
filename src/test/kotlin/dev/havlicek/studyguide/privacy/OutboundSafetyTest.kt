package dev.havlicek.studyguide.privacy

import com.sun.net.httpserver.HttpServer
import dev.havlicek.studyguide.llm.EmbedRequest
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.OcrPageRequest
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.llm.safetyIdentifier
import dev.havlicek.studyguide.study.StudyDraft
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A local stub stands in for the OpenAI host. Every captured body must carry store=false (Responses)
 * or the hashed user field (embeddings), and none may contain the raw user id.
 */
@SpringBootTest(
    properties = [
        "studyguide.llm.caps.global-daily-usd=1000000",
        "studyguide.llm.caps.free-monthly-usd=1000000",
        "studyguide.llm.caps.pro-monthly-usd=1000000",
        "studyguide.llm.caps.dev-refuse-at-usd=1000000",
        "studyguide.llm.caps.dev-budget-usd=1000000",
    ],
)
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(60, unit = TimeUnit.SECONDS)
class OutboundSafetyTest(
    @Autowired private val gateway: LlmGateway,
) {
    @Test
    fun `every job sends store false or the hashed user and never the raw id`() {
        val userId = UUID.randomUUID()
        val hash = safetyIdentifier(userId, "phase14-salt")
        val grade = LlmRequest(userId, Plan.FREE, LlmJob.GRADE, "grade this")
        call("complete") { gateway.complete(grade) }
        call("structured") { gateway.structured(grade.copy(job = LlmJob.GENERATE, userText = "generate"), StudyDraft::class.java) }
        call("ask") { gateway.stream(grade.copy(job = LlmJob.ASK, userText = "ask")).blockLast(Duration.ofSeconds(20)) }
        call("explain") { gateway.stream(grade.copy(job = LlmJob.EXPLAIN, userText = "explain")).blockLast(Duration.ofSeconds(20)) }
        call("ocr") {
            gateway.ocrPage(OcrPageRequest(userId, Plan.FREE, null, byteArrayOf(1, 2, 3), "image/jpeg"))
        }
        call("embed") { gateway.embed(EmbedRequest(userId, Plan.FREE, listOf("embed me"))) }
        assertTrue(captured.isNotEmpty())
        captured.forEach { hit ->
            assertFalse(hit.body.contains(userId.toString()), "${hit.path} leaked the user id")
            if (hit.path.contains("embedding")) {
                assertTrue(hit.body.contains(hash), hit.path)
                assertFalse(hit.body.contains("\"store\":true") || hit.body.contains("\"store\": true"), hit.body)
            } else {
                assertTrue(
                    hit.body.contains("\"store\":false") || hit.body.contains("\"store\": false"),
                    "${hit.path} ${hit.body.take(400)}",
                )
                assertTrue(hit.body.contains(hash), "${hit.path} missing safety id")
            }
        }
        assertTrue(captured.any { it.path.contains("embedding") })
        assertTrue(captured.any { it.path.contains("response") })
    }

    private fun call(name: String, block: () -> Unit) {
        val before = captured.size
        runCatching { block() }
        assertTrue(captured.size > before, "$name made no outbound request")
    }

    companion object {
        private val captured = CopyOnWriteArrayList<Hit>()
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { http ->
            http.createContext("/") { exchange ->
                val body = exchange.requestBody.readBytes().decodeToString()
                captured += Hit(exchange.requestMethod, exchange.requestURI.path, body)
                val bytes = """{"error":{"message":"stub","type":"invalid_request_error"}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            http.start()
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            server.stop(0)
        }

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            val base = "http://127.0.0.1:${server.address.port}"
            registry.add("spring.ai.openai.base-url") { base }
            registry.add("spring.ai.openai.api-key") { "test-placeholder" }
            registry.add("studyguide.llm.safety-identifier-salt") { "phase14-salt" }
            registry.add("studyguide.ask.embeddings") { "openai" }
            registry.add("studyguide.ocr.transport") { "openai" }
        }
    }

    private data class Hit(val method: String, val path: String, val body: String)
}
