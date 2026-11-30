package dev.havlicek.studyguide

import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.ApiKeyHasher
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ApiKeyHasherTest {
    @Test
    fun `generated keys are long, random and match only their own hash`() {
        val a = ApiKeyHasher.generate()
        val b = ApiKeyHasher.generate()
        assertNotEquals(a, b)
        assertEquals(3 + 64, a.length)
        assertTrue(ApiKeyHasher.matches(ApiKeyHasher.sha256(a), a))
        assertFalse(ApiKeyHasher.matches(ApiKeyHasher.sha256(a), b))
        assertEquals(64, ApiKeyHasher.sha256Hex(a).length)
    }

    @Test
    fun `problem details carry type, title, status, detail and code`() {
        val p = ErrorCode.FORBIDDEN.problem("nope", mapOf("extra" to 1, "skipped" to null))
        assertEquals("urn:studyguide:error:forbidden", p.type.toString())
        assertEquals("Forbidden", p.title)
        assertEquals(403, p.status)
        assertEquals("nope", p.detail)
        assertEquals<Map<String, Any?>?>(mapOf("code" to "FORBIDDEN", "extra" to 1), p.properties)
    }
}
