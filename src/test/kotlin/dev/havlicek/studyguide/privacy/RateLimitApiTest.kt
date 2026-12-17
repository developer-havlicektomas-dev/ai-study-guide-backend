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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.rate-limit.export-per-minute=2",
        "studyguide.rate-limit.export-per-ip-per-minute=100",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(45, unit = TimeUnit.SECONDS)
class RateLimitApiTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
) {
    @Test
    fun `the third export in a minute is 429 with retry-after`() {
        val first = key()
        val second = key()
        repeat(2) {
            mvc.get("/api/v1/me/export") { header(API_KEY_HEADER, first) }
                .andExpect { status { isOk() } }
        }
        val limited = mvc.get("/api/v1/me/export") {
            header(API_KEY_HEADER, first)
            header("Accept-Language", "cs")
        }.andExpect { status { isTooManyRequests() } }
            .andExpect { header().exists("Retry-After") }
            .andExpect { jsonPath("$.code").value("RATE_LIMITED") }
            .andReturn().response
        assertTrue(limited.contentAsString.contains("Příliš mnoho požadavků"))
        assertTrue(limited.getHeader("Retry-After")!!.toLong() >= 1)
        mvc.get("/api/v1/me/export") { header(API_KEY_HEADER, second) }
            .andExpect { status { isOk() } }
    }

    private fun key(): String {
        val token = ApiKeyHasher.generate()
        val id = users.upsertByFirebaseUid("phase14-rate-" + UUID.randomUUID(), null)
        keys.register(id, token, "test")
        return token
    }
}
