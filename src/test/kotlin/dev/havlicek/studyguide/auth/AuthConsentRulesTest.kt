package dev.havlicek.studyguide.auth

import dev.havlicek.studyguide.api.ApiMessages
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthConsentRulesTest {
    @Test
    fun `accept-language picks en or cs and keeps the earlier tag when q is equal`() {
        assertNull(ApiMessages.fromAcceptLanguage(null))
        assertNull(ApiMessages.fromAcceptLanguage("fr"))
        assertEquals("en", ApiMessages.fromAcceptLanguage("en"))
        assertEquals("cs", ApiMessages.fromAcceptLanguage("cs-CZ,en;q=0.8"))
        assertEquals("en", ApiMessages.fromAcceptLanguage("en,cs"))
        assertEquals("cs", ApiMessages.fromAcceptLanguage("fr, cs;q=0.9, en;q=0.2"))
        assertEquals("en", ApiMessages.language(null, "en"))
        assertEquals("cs", ApiMessages.language(null, "cs"))
        assertEquals("en", ApiMessages.language("en", "cs"))
        assertEquals("en", ApiMessages.language(null, null))
    }

    @Test
    fun `upload generation ask and attempt writes require consent and reads do not`() {
        val id = UUID.randomUUID()
        val question = UUID.randomUUID()
        assertTrue(ConsentPaths.requires("POST", "/api/v1/documents"))
        assertTrue(ConsentPaths.requires("post", "/api/v1/documents/"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/documents/text"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/documents/$id/explain/stream"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/study-sets"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/ask"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/study-sets/$id/attempts"))
        assertTrue(ConsentPaths.requires("PUT", "/api/v1/attempts/$id/answers/$question"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/attempts/$id/finish"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/dev/llm/ping"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/dev/jobs/dummy"))
        assertTrue(ConsentPaths.requires("POST", "/api/v1/billing/sync"))
        assertFalse(ConsentPaths.exempt("POST", "/api/v1/billing/sync"))
        assertFalse(ConsentPaths.requires("POST", "/webhooks/revenuecat"))
        assertTrue(ConsentPaths.exempt("POST", "/webhooks/revenuecat"))

        assertFalse(ConsentPaths.requires("GET", "/api/v1/documents"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/documents/$id"))
        assertFalse(ConsentPaths.requires("DELETE", "/api/v1/documents/$id"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/me"))
        assertFalse(ConsentPaths.requires("POST", "/api/v1/me/consent"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/usage"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/plans"))
        assertFalse(ConsentPaths.requires("PUT", "/api/v1/dev/entitlements/$id"))
        assertTrue(ConsentPaths.exempt("PUT", "/api/v1/dev/entitlements/$id"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/jobs/$id"))
        assertFalse(ConsentPaths.requires("POST", "/api/v1/jobs/$id/cancel"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/study-sets/$id"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/attempts/$id"))
        assertFalse(ConsentPaths.requires("GET", "/actuator/health"))
    }
}
