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
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Dev callers are not exempt here, so a missing consent would be 403 on a gated route. */
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.consent.exempt-dev-callers=false",
        "studyguide.rate-limit.export-per-minute=10",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(45, unit = TimeUnit.SECONDS)
class PrivacyConsentTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
) {
    @Test
    fun `export and delete work before the caller has consented`() {
        val token = ApiKeyHasher.generate()
        val id = users.upsertByFirebaseUid("phase14-consent-" + UUID.randomUUID(), null)
        keys.register(id, token, "test")
        mvc.get("/api/v1/me/export") { header(API_KEY_HEADER, token) }
            .andExpect { status { isOk() } }
        mvc.delete("/api/v1/me") { header(API_KEY_HEADER, token) }
            .andExpect { status { isNoContent() } }
    }
}
