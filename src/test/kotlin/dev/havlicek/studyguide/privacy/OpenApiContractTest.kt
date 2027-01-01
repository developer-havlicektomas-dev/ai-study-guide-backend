package dev.havlicek.studyguide.privacy

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

@Tag("openapi")
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "springdoc.api-docs.enabled=true",
        "springdoc.swagger-ui.enabled=false",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(60, unit = TimeUnit.SECONDS)
class OpenApiContractTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val json: JsonMapper,
) {
    @Test
    fun `docs openapi json matches the live spec`() {
        val raw = mvc.get("/v3/api-docs").andExpect { status { isOk() } }.andReturn().response.contentAsString
        val live = json.readTree(raw)
        assertTrue(live.path("components").path("securitySchemes").has("firebaseBearer"))
        assertTrue(live.path("components").path("securitySchemes").has("devApiKey"))
        assertTrue(live.path("paths").has("/api/v1/me"))
        assertTrue(live.path("paths").path("/api/v1/me").has("delete"))
        assertTrue(live.path("paths").has("/api/v1/me/export"))
        val file = File("docs/openapi.json")
        if (System.getProperty("updateOpenApi") == "true") {
            file.parentFile.mkdirs()
            file.writeText(json.writerWithDefaultPrettyPrinter().writeValueAsString(live) + "\n")
            return
        }
        if (!file.isFile) {
            fail("docs/openapi.json is missing. Run ./gradlew generateOpenApi")
        }
        assertEquals(json.readTree(file), live)
    }
}
