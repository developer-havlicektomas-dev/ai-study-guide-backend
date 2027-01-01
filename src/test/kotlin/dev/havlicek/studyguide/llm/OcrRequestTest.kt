package dev.havlicek.studyguide.llm

import com.fasterxml.jackson.databind.json.JsonMapper as Jackson2Mapper
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OcrRequestTest {
    private val json = JsonMapper.builder().build()

    @Test
    fun `the Responses request is strict json schema at detail high and is not stored`() {
        val params = ocrRequest(
            OcrCallSpec(
                model = LlmDefaults.LUNA,
                effort = "none",
                maxOutputTokens = 4096,
                timeout = Duration.ofSeconds(120),
                safetyIdentifier = "abc123",
                systemText = OcrPrompts.SYSTEM,
                userText = OcrPrompts.USER,
                image = byteArrayOf(9, 8, 7),
                mimeType = "image/png",
                detail = "high",
                jsonSchema = OcrPrompts.JSON_SCHEMA,
                schemaName = OcrPrompts.SCHEMA_NAME,
            ),
        )
        // ObjectMappers is Kotlin-internal in the SDK; the same mapper serializes the request body.
        val mapper = Class.forName("com.openai.core.ObjectMappers").getMethod("jsonMapper").invoke(null) as Jackson2Mapper
        val body = mapper.writeValueAsString(params._body())
        assertTrue(body.contains("\"detail\":\"high\"") || body.contains("\"detail\": \"high\""), body)
        assertTrue(body.contains("\"strict\":true") || body.contains("\"strict\": true"), body)
        assertTrue(body.contains("\"store\":false") || body.contains("\"store\": false"), body)
        assertTrue(body.contains("\"ocr_page\""), body)
        assertTrue(body.contains("abc123"), body)
        assertTrue(body.contains("none"), body)
        assertTrue(!body.contains("PAGE-TEXT"))
    }

    @Test
    fun `a matching body parses and a bad language does not`() {
        val reading = OcrReadings.parse(
            json,
            """
            {"text":"Příliš žluťoučký","language":"cs","legibility":"partial","unreadable":["corner"],"subject":"čeština"}
            """.trimIndent(),
        )
        assertEquals("Příliš žluťoučký", reading.text)
        assertEquals("cs", reading.language)
        assertEquals("partial", reading.legibility)
        assertEquals(listOf("corner"), reading.unreadable)
        assertEquals("čeština", reading.subject)
        assertTrue(!reading.toString().contains("žluťoučký"))

        val bad = assertFailsWith<dev.havlicek.studyguide.api.ApiException> {
            OcrReadings.parse(json, """{"text":"x","language":"de","legibility":"good","unreadable":[],"subject":""}""")
        }
        assertEquals(dev.havlicek.studyguide.api.ErrorCode.LLM_BAD_RESPONSE, bad.code)
        assertTrue(!bad.message!!.contains("\"text\""))
    }

    @Test
    fun `the safety identifier hides the user id`() {
        val user = UUID.randomUUID()
        val hash = safetyIdentifier(user, "salt")
        assertEquals(64, hash.length)
        assertTrue(!hash.contains(user.toString()))
    }
}
