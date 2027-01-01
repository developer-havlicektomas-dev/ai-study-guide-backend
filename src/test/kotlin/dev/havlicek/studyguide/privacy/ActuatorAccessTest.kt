package dev.havlicek.studyguide.privacy

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(45, unit = TimeUnit.SECONDS)
class ActuatorAccessTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
) {
    @Test
    fun `health is public and prometheus is not on the api port`() {
        val token = ApiKeyHasher.generate()
        keys.register(users.upsertByFirebaseUid("phase14-act-public-" + UUID.randomUUID(), null), token, "test")
        listOf("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness").forEach { path ->
            mvc.get(path).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("UP") }
            }
        }
        mvc.get("/actuator/prometheus").andExpect { status { isUnauthorized() } }
        mvc.get("/actuator/prometheus") { header(API_KEY_HEADER, token) }.andExpect { status { isForbidden() } }
        mvc.get("/actuator/info") { header(API_KEY_HEADER, token) }.andExpect { status { isForbidden() } }
    }
}

/**
 * A separate management port is a second server. MockMvc only sees the API dispatcher, so this
 * boots the real ports and reads them.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT,
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "server.port=18080",
        "management.server.port=18091",
        "management.endpoints.web.exposure.include=health,info,prometheus",
    ],
)
@ActiveProfiles("test")
@Timeout(60, unit = TimeUnit.SECONDS)
class ActuatorManagementPortTest {
    @Test
    fun `info and prometheus are served on the management port only`() {
        val api = get("http://127.0.0.1:18080/actuator/prometheus")
        assertTrue(api.status == 401 || api.status == 403, "api port status ${api.status} ${api.body.take(200)}")
        assertEquals(404, get("http://127.0.0.1:18080/actuator/health").status, "health moves to the management port")
        val health = get("http://127.0.0.1:18091/actuator/health")
        assertEquals(200, health.status, health.body.take(300))
        val info = get("http://127.0.0.1:18091/actuator/info")
        assertEquals(200, info.status, info.body.take(300))
        val metrics = get("http://127.0.0.1:18091/actuator/prometheus")
        assertEquals(200, metrics.status, metrics.body.take(300))
        assertTrue(metrics.body.contains("jvm_") || metrics.body.contains("process_"), metrics.body.take(300))
    }

    private fun get(url: String): HttpReply {
        val connection = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val body = stream?.readBytes()?.decodeToString().orEmpty()
        connection.disconnect()
        return HttpReply(status, body)
    }

    private data class HttpReply(val status: Int, val body: String)
}
