package dev.havlicek.studyguide.billing

import dev.havlicek.studyguide.auth.WebhookAwareBearerTokenResolver
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.EntitlementStatus
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RevenueCatRulesTest {
    @Test
    fun `authorization compare is exact and a blank config matches nothing`() {
        assertTrue(SecretEquals.equals("dashboard-value", "dashboard-value"))
        assertFalse(SecretEquals.equals("dashboard-value", "Dashboard-value"))
        assertFalse(SecretEquals.equals("dashboard-value", "dashboard-value "))
        assertFalse(SecretEquals.equals("short", "a-much-longer-presented-value"))
        assertFalse(SecretEquals.equals("", "anything"))
        assertFalse(SecretEquals.equals("", ""))
        assertFalse(SecretEquals.equals("set", null))
    }

    @Test
    fun `hmac matches the documented t dot raw body scheme`() {
        val secret = "test-hmac-secret"
        val body = """{"api_version":"1.0","event":{"id":"evt_vector","type":"TEST"}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val header = RevenueCatSignature.header(secret, body, 1_700_000_000L)
        assertEquals(
            "t=1700000000,v1=ebdc33ec88552963a220912d36e322fbb657202bc007a4043c32531cbd005418",
            header,
        )
        val now = Instant.ofEpochSecond(1_700_000_100L)
        assertTrue(RevenueCatSignature.matches(secret, body, header, now))
        assertFalse(RevenueCatSignature.matches(secret, body, header.replace("ebdc", "ffff"), now))
        assertFalse(RevenueCatSignature.matches(secret, body, null, now))
        assertFalse(RevenueCatSignature.matches(secret, body, header, Instant.ofEpochSecond(1_700_000_000L + 600)))
        assertTrue(RevenueCatSignature.matches("", body, null, now))
    }

    @Test
    fun `pro entitlement id decides the plan and an already expired item does not`() {
        val now = Instant.parse("2026-06-01T00:00:00Z")
        val future = Instant.parse("2031-06-15T12:00:00Z")
        val past = Instant.parse("2020-01-01T00:00:00Z")
        assertEquals(Plan.PRO, RevenueCatPlans.decide(listOf(ActiveEntitlement("pro", future)), "pro", now).plan)
        assertEquals(future, RevenueCatPlans.decide(listOf(ActiveEntitlement("pro", future)), "pro", now).expiresAt)
        assertEquals(EntitlementStatus.ACTIVE, RevenueCatPlans.decide(listOf(ActiveEntitlement("pro", null)), "pro", now).status)
        assertNull(RevenueCatPlans.decide(listOf(ActiveEntitlement("pro", null)), "pro", now).expiresAt)
        val expired = RevenueCatPlans.decide(listOf(ActiveEntitlement("pro", past)), "pro", now)
        assertEquals(Plan.FREE, expired.plan)
        assertEquals(EntitlementStatus.INACTIVE, expired.status)
        val other = RevenueCatPlans.decide(listOf(ActiveEntitlement("entl_other", future)), "pro", now)
        assertEquals(Plan.FREE, other.plan)
        assertEquals("APP_STORE", RevenueCatPlans.storeOf("APP_STORE"))
        assertEquals("PLAY_STORE", RevenueCatPlans.storeOf("play_store"))
        assertNull(RevenueCatPlans.storeOf("STRIPE"))
        assertEquals("SANDBOX", RevenueCatPlans.environmentOf("sandbox"))
        assertNull(RevenueCatPlans.environmentOf("UNKNOWN"))
    }

    @Test
    fun `anonymous ids are recognized and the webhook is not a firebase bearer route`() {
        assertTrue(isRevenueCatAnonymous("\$RCAnonymousID:8069238d6049ce87cc529853916d624c"))
        assertFalse(isRevenueCatAnonymous("firebase-uid"))
        val webhook = MockHttpServletRequest("POST", "/webhooks/revenuecat")
        webhook.addHeader("Authorization", "Bearer not-a-jwt")
        assertNull(WebhookAwareBearerTokenResolver().resolve(webhook))
        val api = MockHttpServletRequest("POST", "/api/v1/billing/sync")
        api.addHeader("Authorization", "Bearer token-body")
        assertEquals("token-body", WebhookAwareBearerTokenResolver().resolve(api))
    }
}
