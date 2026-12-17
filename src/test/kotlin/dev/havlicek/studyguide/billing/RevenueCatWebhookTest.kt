package dev.havlicek.studyguide.billing

import dev.havlicek.studyguide.auth.API_KEY_HEADER
import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.ApiKeyRepository
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.ConsentProperties
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.EntitlementRepository
import dev.havlicek.studyguide.plans.EntitlementSource
import dev.havlicek.studyguide.plans.EntitlementStatus
import dev.havlicek.studyguide.plans.ManualEntitlement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Fixtures follow the published webhook samples. REST API v2 is a test double.
 * Nothing here calls RevenueCat or needs a secret key.
 */
@SpringBootTest(
    properties = [
        "spring.ai.openai.api-key=test-placeholder",
        "studyguide.revenuecat.webhook-auth=test-webhook-auth",
        "studyguide.revenuecat.webhook-hmac-secret=test-hmac-secret",
        "studyguide.revenuecat.secret-api-key=test-secret-api-key",
        "studyguide.revenuecat.project-id=proj_test",
        "studyguide.revenuecat.api-base-url=http://127.0.0.1:9",
        "studyguide.revenuecat.accept-sandbox=true",
        "studyguide.revenuecat.pro-entitlement-id=pro",
        "studyguide.revenuecat.sync-per-minute=3",
        "studyguide.revenuecat.max-attempts=3",
        "studyguide.revenuecat.retry-base=40ms",
        "studyguide.revenuecat.retry-cap=200ms",
        "studyguide.revenuecat.poll-interval=30ms",
        "studyguide.revenuecat.stale-lock=5s",
        "studyguide.revenuecat.request-timeout=1s",
        "studyguide.consent.exempt-dev-callers=false",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(RevenueCatWebhookTest.FakeClientConfig::class)
class RevenueCatWebhookTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val store: BillingEventStore,
    @Autowired private val entitlements: EntitlementRepository,
    @Autowired private val fake: FakeRevenueCatClient,
    @Autowired private val sandbox: RevenueCatSandboxPolicy,
    @Autowired private val consent: ConsentProperties,
) {
    private lateinit var key: String
    private lateinit var userId: UUID
    private lateinit var firebaseUid: String

    @BeforeEach
    fun userAndClient() {
        fake.calls.clear()
        fake.behavior = { listOf(ActiveEntitlement("pro", REST_EXPIRES)) }
        fake.before = null
        sandbox.acceptSandbox = sandbox.configured
        key = ApiKeyHasher.generate()
        firebaseUid = "rc-" + UUID.randomUUID()
        userId = users.upsertByFirebaseUid(firebaseUid, "billing@example.com")
        keys.register(userId, key, "test")
    }

    @AfterEach
    fun cleanup() {
        fake.before = null
        jdbc.sql("DELETE FROM billing_event WHERE id LIKE 'evt-%'").update()
        jdbc.sql("DELETE FROM app_user WHERE firebase_uid LIKE 'rc-%'").update()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "initial_purchase", "renewal", "cancellation", "expiration", "billing_issue", "product_change",
        ],
    )
    fun `fixture events store the body and take the plan from the REST re-read`(fixture: String) {
        val id = postFixture(fixture, firebaseUid)
        val row = awaitTerminal(id)
        assertEquals(BillingEventStatus.PROCESSED, row.status)
        assertEquals(fixtureType(fixture), row.type)
        assertTrue(row.payload.contains(id))
        val entitlement = entitlements.find(userId)!!
        assertEquals(Plan.PRO, entitlement.plan)
        assertEquals(EntitlementStatus.ACTIVE, entitlement.status)
        assertEquals(EntitlementSource.REVENUECAT, entitlement.source)
        assertEquals(REST_EXPIRES, entitlement.expiresAt)
        assertEquals(firebaseUid, entitlement.rcCustomerId)
        assertEquals(if (fixture == "product_change") "PLAY_STORE" else "APP_STORE", entitlement.store)
        assertEquals("PRODUCTION", entitlement.environment)
        assertEquals(Plan.PRO, entitlement.effectivePlan(Instant.parse("2026-12-15T00:00:00Z")))
    }

    @Test
    fun `expiration before renewal stays PRO when REST still says active`() {
        fake.behavior = { listOf(ActiveEntitlement("pro", REST_EXPIRES)) }
        val expiration = postFixture("expiration", firebaseUid)
        awaitTerminal(expiration)
        val renewal = postFixture("renewal", firebaseUid)
        awaitTerminal(renewal)
        val entitlement = entitlements.find(userId)!!
        assertEquals(Plan.PRO, entitlement.effectivePlan(Instant.parse("2026-12-15T00:00:00Z")))
        assertEquals(2, fake.calls.count { it == firebaseUid })

        fake.behavior = { emptyList() }
        val later = postFixture("expiration", firebaseUid)
        awaitTerminal(later)
        val downgraded = entitlements.find(userId)!!
        assertEquals(Plan.FREE, downgraded.plan)
        assertEquals(EntitlementStatus.INACTIVE, downgraded.status)
        assertEquals(Plan.FREE, downgraded.effectivePlan(Instant.now()))
    }

    @Test
    fun `a duplicate event id is stored once and REST is called once`() {
        val id = postFixture("initial_purchase", firebaseUid)
        awaitTerminal(id)
        val calls = fake.calls.size
        postRaw(fixture("initial_purchase", id, firebaseUid)).andExpect { status { isOk() } }
        Thread.sleep(200)
        assertEquals(calls, fake.calls.size)
        assertEquals(1, jdbc.sql("SELECT count(*) FROM billing_event WHERE id = :id").param("id", id).query(Int::class.java).single())
    }

    @Test
    fun `missing or wrong authorization is 401 and stores nothing`() {
        val body = fixture("initial_purchase", "evt-unauth", firebaseUid)
        postRaw(body, auth = null).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
        }
        postRaw(body, auth = "not-the-dashboard-value").andExpect { status { isUnauthorized() } }
        assertEquals(0, count("evt-unauth"))
        assertEquals(0, fake.calls.size)
    }

    @Test
    fun `a wrong or stale hmac is 401`() {
        val body = fixture("renewal", "evt-bad-hmac", firebaseUid)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val wrong = RevenueCatSignature.header("other-secret", bytes, Instant.now().epochSecond)
        postRaw(body, signature = wrong).andExpect { status { isUnauthorized() } }
        val stale = RevenueCatSignature.header(HMAC_SECRET, bytes, Instant.now().epochSecond - 600)
        postRaw(body, signature = stale).andExpect { status { isUnauthorized() } }
        postRaw(body, signature = null).andExpect { status { isUnauthorized() } }
        assertEquals(0, count("evt-bad-hmac"))
    }

    @Test
    fun `sandbox events are ignored unless the flag is on`() {
        sandbox.acceptSandbox = false
        val ignored = postFixture("initial_purchase", firebaseUid, environment = "SANDBOX")
        val row = awaitTerminal(ignored)
        assertEquals(BillingEventStatus.IGNORED, row.status)
        assertEquals(RevenueCatSync.SANDBOX_DISABLED, row.detail)
        assertEquals(0, fake.calls.size)
        assertEquals(null, entitlements.find(userId))

        val live = postFixture("initial_purchase", firebaseUid, environment = "PRODUCTION")
        awaitTerminal(live)
        assertEquals(Plan.PRO, entitlements.find(userId)!!.plan)

        sandbox.acceptSandbox = true
        fake.behavior = { emptyList() }
        val accepted = postFixture("expiration", firebaseUid, environment = "SANDBOX")
        val sandboxRow = awaitTerminal(accepted)
        assertEquals(BillingEventStatus.PROCESSED, sandboxRow.status)
        assertEquals("SANDBOX", entitlements.find(userId)!!.environment)
        assertEquals(Plan.FREE, entitlements.find(userId)!!.plan)
    }

    @Test
    fun `unknown and anonymous app user ids are stored and not synced`() {
        val unknown = postFixture("initial_purchase", "rc-missing-" + UUID.randomUUID())
        val unknownRow = awaitTerminal(unknown)
        assertEquals(BillingEventStatus.IGNORED, unknownRow.status)
        assertEquals(RevenueCatSync.UNKNOWN_APP_USER_ID, unknownRow.detail)
        assertEquals(0, fake.calls.size)

        val anonymousId = "\$RCAnonymousID:8069238d6049ce87cc529853916d624c"
        val anonymous = postFixture("initial_purchase", anonymousId)
        val anonymousRow = awaitTerminal(anonymous)
        assertEquals(BillingEventStatus.IGNORED, anonymousRow.status)
        assertEquals(RevenueCatSync.ANONYMOUS_APP_USER_ID, anonymousRow.detail)
        assertEquals(anonymousId, anonymousRow.appUserId)
        assertEquals(0, fake.calls.size)
    }

    @Test
    fun `transfer re-syncs the old and new ids and skips an anonymous source`() {
        val from = "rc-" + UUID.randomUUID()
        val to = firebaseUid
        val fromId = users.upsertByFirebaseUid(from, "from@example.com")
        fake.behavior = { uid ->
            if (uid == to) listOf(ActiveEntitlement("pro", REST_EXPIRES)) else emptyList()
        }
        val id = "evt-" + UUID.randomUUID()
        postRaw(fixture("transfer", id, appUserId = "", from = from, to = to)).andExpect { status { isOk() } }
        val row = awaitTerminal(id)
        assertEquals(BillingEventStatus.PROCESSED, row.status)
        assertEquals(to, row.appUserId)
        assertTrue(fake.calls.containsAll(listOf(from, to)))
        assertEquals(Plan.FREE, entitlements.find(fromId)!!.plan)
        assertEquals(Plan.PRO, entitlements.find(userId)!!.plan)

        fake.calls.clear()
        val anon = "\$RCAnonymousID:transfer-source"
        val second = "evt-" + UUID.randomUUID()
        postRaw(fixture("transfer", second, appUserId = "", from = anon, to = to)).andExpect { status { isOk() } }
        awaitTerminal(second)
        assertEquals(listOf(to), fake.calls)
    }

    @Test
    fun `a revenuecat sync does not overwrite a manual entitlement`() {
        entitlements.upsertManual(ManualEntitlement(userId, Plan.PRO, EntitlementStatus.ACTIVE, null))
        fake.behavior = { emptyList() }
        val id = postFixture("expiration", firebaseUid)
        val row = awaitTerminal(id)
        assertEquals(BillingEventStatus.PROCESSED, row.status)
        assertEquals(RevenueCatSync.MANUAL_ENTITLEMENT, row.detail)
        val rowAfter = entitlements.find(userId)!!
        assertEquals(EntitlementSource.MANUAL, rowAfter.source)
        assertEquals(Plan.PRO, rowAfter.plan)
        assertEquals(null, rowAfter.rcCustomerId)
    }

    @Test
    fun `a REST failure keeps the event and marks it failed while the webhook stays 200`() {
        fake.behavior = { throw RevenueCatException("simulated outage") }
        val id = postFixture("initial_purchase", firebaseUid)
        val row = awaitTerminal(id)
        assertEquals(BillingEventStatus.FAILED, row.status)
        assertEquals(3, row.attempts)
        assertEquals("simulated outage", row.lastError)
        assertEquals(null, entitlements.find(userId))
    }

    @Test
    fun `a REST failure is retried and a later success applies the plan`() {
        fake.behavior = {
            if (fake.calls.size < 3) throw RevenueCatException("simulated outage")
            listOf(ActiveEntitlement("pro", REST_EXPIRES))
        }
        val id = postFixture("renewal", firebaseUid)
        val row = awaitTerminal(id)
        assertEquals(BillingEventStatus.PROCESSED, row.status)
        assertTrue(row.attempts >= 2)
        assertEquals(Plan.PRO, entitlements.find(userId)!!.plan)
    }

    @Test
    fun `the webhook returns before the REST call finishes`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fake.before = {
            entered.countDown()
            if (!release.await(3, TimeUnit.SECONDS)) error("test gate was not released")
        }
        val id = "evt-" + UUID.randomUUID()
        val body = fixture("initial_purchase", id, firebaseUid)
        try {
            val started = System.nanoTime()
            postRaw(body).andExpect {
                status { isOk() }
                jsonPath("$.received") { value(true) }
            }
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue(millis < 1_000, "webhook waited ${millis}ms for REST")
            assertTrue(entered.await(2, TimeUnit.SECONDS), "REST call was not started")
            assertEquals(1, release.count)
        } finally {
            release.countDown()
            fake.before = null
        }
        awaitTerminal(id)
    }

    @Test
    fun `billing sync requires consent and flips the plan from the REST re-read`() {
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CONSENT_REQUIRED") }
        }
        assertEquals(0, fake.calls.size)
        users.recordConsent(userId, consent.termsVersion, consent.privacyVersion)
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.applied") { value(true) }
            jsonPath("$.plan") { value("PRO") }
            jsonPath("$.source") { value("REVENUECAT") }
            jsonPath("$.effectivePlan") { value("PRO") }
            jsonPath("$.rcCustomerId") { value(firebaseUid) }
        }
        fake.behavior = { emptyList() }
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.plan") { value("FREE") }
            jsonPath("$.status") { value("INACTIVE") }
            jsonPath("$.effectivePlan") { value("FREE") }
        }
    }

    @Test
    fun `billing sync is rate limited and reports a manual grant without changing it`() {
        users.recordConsent(userId, consent.termsVersion, consent.privacyVersion)
        repeat(3) {
            mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect { status { isOk() } }
        }
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("RATE_LIMITED") }
            header { exists(HttpHeaders.RETRY_AFTER) }
        }

        val otherKey = ApiKeyHasher.generate()
        val otherUid = "rc-" + UUID.randomUUID()
        val otherId = users.upsertByFirebaseUid(otherUid, "other@example.com")
        keys.register(otherId, otherKey, "test")
        users.recordConsent(otherId, consent.termsVersion, consent.privacyVersion)
        entitlements.upsertManual(ManualEntitlement(otherId, Plan.PRO, EntitlementStatus.ACTIVE, null))
        fake.behavior = { emptyList() }
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, otherKey) }.andExpect {
            status { isOk() }
            jsonPath("$.applied") { value(false) }
            jsonPath("$.detail") { value(RevenueCatSync.MANUAL_ENTITLEMENT) }
            jsonPath("$.source") { value("MANUAL") }
            jsonPath("$.plan") { value("PRO") }
        }
    }

    @Test
    fun `billing sync returns 502 when REST fails`() {
        users.recordConsent(userId, consent.termsVersion, consent.privacyVersion)
        fake.behavior = { throw RevenueCatException("simulated outage") }
        mvc.post("/api/v1/billing/sync") { header(API_KEY_HEADER, key) }.andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("BILLING_UNAVAILABLE") }
        }
        assertEquals(null, entitlements.find(userId))
    }

    @Test
    fun `a body that is not an event is 400`() {
        postRaw("""{"api_version":"1.0"}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        postRaw("{").andExpect { status { isBadRequest() } }
    }

    private fun postFixture(name: String, appUserId: String, environment: String = "PRODUCTION"): String {
        val id = "evt-" + UUID.randomUUID()
        postRaw(fixture(name, id, appUserId, environment)).andExpect { status { isOk() } }
        return id
    }

    private fun postRaw(body: String, auth: String? = WEBHOOK_AUTH, signature: String? = sign(body)) =
        mvc.post("/webhooks/revenuecat") {
            if (auth != null) header(HttpHeaders.AUTHORIZATION, auth)
            if (signature != null) header(REVENUECAT_SIGNATURE_HEADER, signature)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun sign(body: String): String =
        RevenueCatSignature.header(HMAC_SECRET, body.toByteArray(Charsets.UTF_8), Instant.now().epochSecond)

    private fun fixture(
        name: String,
        eventId: String,
        appUserId: String,
        environment: String = "PRODUCTION",
        from: String = "",
        to: String = "",
    ): String = javaClass.classLoader.getResource("revenuecat/$name.json")!!.readText()
        .replace("{{EVENT_ID}}", eventId)
        .replace("{{APP_USER_ID}}", appUserId)
        .replace("{{ENVIRONMENT}}", environment)
        .replace("{{FROM_ID}}", from)
        .replace("{{TO_ID}}", to)

    private fun awaitTerminal(id: String): BillingEventRow {
        val deadline = System.nanoTime() + 8_000_000_000L
        var last: BillingEventRow? = null
        while (System.nanoTime() < deadline) {
            val row = store.find(id)
            last = row
            if (row != null && row.status != BillingEventStatus.PENDING && row.status != BillingEventStatus.PROCESSING) {
                return row
            }
            Thread.sleep(20)
        }
        fail("event $id stuck at ${last?.status} attempts=${last?.attempts} error=${last?.lastError}")
    }

    private fun count(id: String): Int =
        jdbc.sql("SELECT count(*) FROM billing_event WHERE id = :id").param("id", id).query(Int::class.java).single()

    private fun fixtureType(name: String) = when (name) {
        "initial_purchase" -> "INITIAL_PURCHASE"
        "billing_issue" -> "BILLING_ISSUE"
        "product_change" -> "PRODUCT_CHANGE"
        else -> name.uppercase()
    }

    @TestConfiguration
    class FakeClientConfig {
        @Bean
        @Primary
        fun revenueCatClient(): FakeRevenueCatClient = FakeRevenueCatClient()
    }

    companion object {
        const val WEBHOOK_AUTH = "test-webhook-auth"
        const val HMAC_SECRET = "test-hmac-secret"
        val REST_EXPIRES: Instant = Instant.parse("2031-06-15T12:00:00Z")
    }
}

class FakeRevenueCatClient : RevenueCatClient {
    val calls = CopyOnWriteArrayList<String>()

    @Volatile
    var behavior: (String) -> List<ActiveEntitlement> = { emptyList() }

    @Volatile
    var before: (() -> Unit)? = null

    override fun activeEntitlements(appUserId: String): List<ActiveEntitlement> {
        calls += appUserId
        before?.invoke()
        return behavior(appUserId)
    }
}
