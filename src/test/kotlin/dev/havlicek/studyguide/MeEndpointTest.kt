package dev.havlicek.studyguide

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MeEndpointTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
) {
    private lateinit var key: String
    private lateinit var userId: UUID

    @BeforeEach
    fun createUserWithKey() {
        // a fresh random key per test, generated at runtime: no key value in the repo
        key = ApiKeyHasher.generate()
        userId = users.upsertByFirebaseUid("test-" + UUID.randomUUID(), "student@example.com")
        keys.register(userId, key, "test")
    }

    @Test
    fun `health is public`() {
        mvc.get("/actuator/health").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("UP") }
        }
    }

    @Test
    fun `me without a key is a 401 ProblemDetail`() {
        mvc.get("/api/v1/me").andExpect {
            status { isUnauthorized() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            header { string("WWW-Authenticate", "ApiKey header=\"X-API-Key\"") }
            jsonPath("$.type") { value("urn:studyguide:error:unauthenticated") }
            jsonPath("$.title") { value("Missing or invalid credentials") }
            jsonPath("$.status") { value(401) }
            jsonPath("$.detail") { isNotEmpty() }
            jsonPath("$.instance") { value("/api/v1/me") }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
        }
    }

    @Test
    fun `me with an unknown key is 401`() {
        mvc.get("/api/v1/me") { header(API_KEY_HEADER, ApiKeyHasher.generate()) }.andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
            jsonPath("$.detail") { value("Unknown or revoked API key") }
        }
    }

    @Test
    fun `me with a valid key returns the user`() {
        mvc.get("/api/v1/me") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.id") { value(userId.toString()) }
            jsonPath("$.email") { value("student@example.com") }
            jsonPath("$.preferredLanguage") { value(nullValue()) }
            jsonPath("$.authenticatedVia") { value("API_KEY") }
            jsonPath("$.devUser") { value(true) }
            jsonPath("$.consent.satisfied") { value(true) }
            jsonPath("$.consent.devExempt") { value(true) }
            jsonPath("$.consent.ageConfirmed15Plus") { value(false) }
            jsonPath("$.consent.requiredTermsVersion") { value("2026-12-01") }
            jsonPath("$.consent.requiredPrivacyVersion") { value("2026-12-01") }
        }
    }

    @Test
    fun `a revoked key is rejected`() {
        keys.revoke(key)
        mvc.get("/api/v1/me") { header(API_KEY_HEADER, key) }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `unknown routes need auth and then get a ProblemDetail 404`() {
        mvc.get("/api/v1/nope") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    @Test
    fun `dev llm ping is not registered unless enabled`() {
        mvc.post("/api/v1/dev/llm/ping") { header(API_KEY_HEADER, key) }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    @Test
    fun `dev dummy jobs are not registered unless enabled`() {
        mvc.post("/api/v1/dev/jobs/dummy") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"steps":1,"stepMillis":0}"""
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }
}
