package dev.havlicek.studyguide.auth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import dev.havlicek.studyguide.auth.ApiKeyHasher
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.net.InetSocketAddress
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.sun.net.httpserver.HttpServer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Firebase ID tokens are signed here with a key generated at runtime. The resource server is pointed at a
 * local JWKS stub. Nothing in this file is a real token, a Google key, or a service-account file.
 */
@SpringBootTest(properties = ["spring.ai.openai.api-key=test-placeholder"])
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FirebaseAuthConsentTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val users: AppUserRepository,
    @Autowired private val keys: ApiKeyRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val consent: ConsentProperties,
) {
    @AfterEach
    fun cleanup() {
        jdbc.sql("DELETE FROM app_user WHERE firebase_uid LIKE 'p10-%'").update()
    }

    @Test
    fun `a valid token provisions the user and me is reachable before consent`() {
        val uid = uid()
        val token = tokens.sign(subject = uid, email = "student@example.com")
        mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect { status { isOk() } }
        val id = userId(uid)
        mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect {
            status { isOk() }
            jsonPath("$.id") { value(id.toString()) }
                jsonPath("$.email") { value("student@example.com") }
                jsonPath("$.authenticatedVia") { value("FIREBASE") }
                jsonPath("$.devUser") { value(false) }
                jsonPath("$.consent.satisfied") { value(false) }
                jsonPath("$.consent.devExempt") { value(false) }
                jsonPath("$.consent.ageConfirmed15Plus") { value(false) }
            jsonPath("$.consent.requiredTermsVersion") { value(consent.termsVersion) }
            jsonPath("$.consent.requiredPrivacyVersion") { value(consent.privacyVersion) }
        }
        assertEquals(1, countUsers(uid))
    }

    @Test
    fun `a token without an email still provisions one user`() {
        val uid = uid()
        val token = tokens.sign(subject = uid, email = null)
        mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect {
            status { isOk() }
            jsonPath("$.email") { value(nullValue()) }
        }
        assertEquals(1, countUsers(uid))
    }

    @Test
    fun `expired wrong issuer wrong audience missing sub and a bad signature are 401`() {
        val uid = uid()
        val cases = listOf(
            tokens.sign(subject = uid, email = "a@example.com", expiresAt = Instant.now().minus(1, ChronoUnit.HOURS), issuedAt = Instant.now().minus(2, ChronoUnit.HOURS)),
            tokens.sign(subject = uid, email = "a@example.com", issuer = "https://securetoken.google.com/other-project"),
            tokens.sign(subject = uid, email = "a@example.com", audience = "other-project"),
            tokens.sign(subject = null, email = "a@example.com"),
            tokens.sign(subject = uid, email = "a@example.com", key = tokens.other),
        )
        cases.forEach { token ->
            mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect {
                status { isUnauthorized() }
                content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
                jsonPath("$.code") { value("UNAUTHENTICATED") }
                jsonPath("$.detail") { value("Invalid or expired Firebase ID token") }
            }
        }
        assertEquals(0, countUsers(uid))
    }

    @Test
    fun `an unverified email is 403 and does not provision a user`() {
        val uid = uid()
        val token = tokens.sign(subject = uid, email = "new@example.com", emailVerified = false)
        mvc.get("/api/v1/me") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            header(HttpHeaders.ACCEPT_LANGUAGE, "cs")
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("EMAIL_NOT_VERIFIED") }
            jsonPath("$.type") { value("urn:studyguide:error:email-not-verified") }
            jsonPath("$.detail") { value("Před použitím API ověřte svou e-mailovou adresu.") }
        }
        mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Verify your email address before using the API.") }
        }
        assertEquals(0, countUsers(uid))
    }

    @Test
    fun `missing credentials mention both schemes and an api key still works beside firebase`() {
        mvc.get("/api/v1/me").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
            jsonPath("$.detail") { value("Send a Firebase ID token in the Authorization header, or an API key in the X-API-Key header") }
            header { string(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"$PROJECT_ID\", ApiKey header=\"X-API-Key\"") }
        }
        mvc.get("/actuator/health").andExpect { status { isOk() } }

        val key = ApiKeyHasher.generate()
        val userId = users.upsertByFirebaseUid(uid(), "dev@example.com")
        keys.register(userId, key, "test")
        mvc.get("/api/v1/me") { header(API_KEY_HEADER, key) }.andExpect {
            status { isOk() }
            jsonPath("$.id") { value(userId.toString()) }
            jsonPath("$.authenticatedVia") { value("API_KEY") }
            jsonPath("$.devUser") { value(true) }
            jsonPath("$.consent.devExempt") { value(true) }
            jsonPath("$.consent.satisfied") { value(true) }
        }
        mvc.post("/api/v1/documents/text") {
            header(API_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Dev","text":"API key callers are treated as consented."}"""
        }.andExpect { status { isAccepted() } }
    }

    @Test
    fun `an invalid bearer token is rejected even when an api key is also sent`() {
        val key = ApiKeyHasher.generate()
        val userId = users.upsertByFirebaseUid(uid(), "dev@example.com")
        keys.register(userId, key, "test")
        val bad = tokens.sign(subject = uid(), email = "a@example.com", audience = "other-project")
        mvc.get("/api/v1/me") {
            header(API_KEY_HEADER, key)
            header(HttpHeaders.AUTHORIZATION, "Bearer $bad")
        }.andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("UNAUTHENTICATED") }
        }
    }

    @Test
    fun `concurrent first logins provision one user`() {
        val uid = uid()
        val email = "race@example.com"
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val ids = ConcurrentHashMap.newKeySet<UUID>()
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) {
            pool.submit {
                try {
                    start.await()
                    ids.add(users.upsertByFirebaseUid(uid, email))
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(1, ids.size)
        assertEquals(1, countUsers(uid))

        val token = tokens.sign(subject = uid, email = email)
        val httpStart = CountDownLatch(1)
        val httpDone = CountDownLatch(2)
        val statuses = ConcurrentHashMap.newKeySet<Int>()
        repeat(2) {
            Thread {
                httpStart.await()
                val result = mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andReturn()
                statuses.add(result.response.status)
                httpDone.countDown()
            }.start()
        }
        httpStart.countDown()
        assertTrue(httpDone.await(15, TimeUnit.SECONDS))
        assertEquals(setOf(200), statuses)
        assertEquals(1, countUsers(uid))
    }

    @Test
    fun `no consent blocks upload and a false age or a wrong version is 422`() {
        val uid = uid()
        val token = tokens.sign(subject = uid, email = "student@example.com")
        mvc.post("/api/v1/documents/text") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Notes","text":"Mitosis copies a cell."}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CONSENT_REQUIRED") }
            jsonPath("$.type") { value("urn:studyguide:error:consent-required") }
            jsonPath("$.detail") { value("Confirm that you are at least 15 and accept the current terms and privacy policy before uploading notes or using AI features.") }
            jsonPath("$.requiredTermsVersion") { value(consent.termsVersion) }
            jsonPath("$.instance") { value("/api/v1/documents/text") }
        }

        val id = userId(uid)
        jdbc.sql("UPDATE app_user SET preferred_language = 'cs' WHERE id = :id").param("id", id).update()
        mvc.post("/api/v1/documents/text") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Notes","text":"Mitosis copies a cell."}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Před nahráním poznámek nebo použitím AI funkcí potvrďte, že je vám alespoň 15 let, a přijměte aktuální podmínky a zásady ochrany soukromí.") }
        }
        mvc.post("/api/v1/documents/text") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            header(HttpHeaders.ACCEPT_LANGUAGE, "en")
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Notes","text":"Mitosis copies a cell."}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Confirm that you are at least 15 and accept the current terms and privacy policy before uploading notes or using AI features.") }
        }

        mvc.get("/api/v1/me") { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }.andExpect { status { isOk() } }
        mvc.post("/api/v1/me/consent") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            header(HttpHeaders.ACCEPT_LANGUAGE, "en")
            contentType = MediaType.APPLICATION_JSON
            content = """{"ageConfirmed15Plus":false,"termsVersion":"${consent.termsVersion}","privacyVersion":"${consent.privacyVersion}"}"""
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNPROCESSABLE") }
            jsonPath("$.detail") { value("You must confirm that you are at least 15.") }
        }
        mvc.post("/api/v1/me/consent") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            header(HttpHeaders.ACCEPT_LANGUAGE, "cs")
            contentType = MediaType.APPLICATION_JSON
            content = """{"ageConfirmed15Plus":false,"termsVersion":"${consent.termsVersion}","privacyVersion":"${consent.privacyVersion}"}"""
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.detail") { value("Musíte potvrdit, že je vám alespoň 15 let.") }
        }
        mvc.post("/api/v1/me/consent") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            header(HttpHeaders.ACCEPT_LANGUAGE, "en")
            contentType = MediaType.APPLICATION_JSON
            content = """{"ageConfirmed15Plus":true,"termsVersion":"1999-01-01","privacyVersion":"${consent.privacyVersion}"}"""
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNPROCESSABLE") }
            jsonPath("$.requiredTermsVersion") { value(consent.termsVersion) }
            jsonPath("$.detail") {
                value("termsVersion and privacyVersion must be the current versions (${consent.termsVersion}, ${consent.privacyVersion}).")
            }
        }
        assertEquals(false, flag(id))
    }

    @Test
    fun `consent then upload works and an outdated terms or privacy version blocks again`() {
        val uid = uid()
        val other = uid()
        val token = tokens.sign(subject = uid, email = "owner@example.com")
        val otherToken = tokens.sign(subject = other, email = "other@example.com")
        consent(token)
        val raw = mvc.post("/api/v1/documents/text") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Mine","text":"Chloroplasts capture light."}"""
        }.andExpect {
            status { isAccepted() }
            jsonPath("$.documentId") { isNotEmpty() }
        }.andReturn().response.contentAsString
        val documentId = Regex(""""documentId"\s*:\s*"([^"]+)"""").find(raw)!!.groupValues[1]

        mvc.get("/api/v1/documents/$documentId") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $otherToken")
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        mvc.get("/api/v1/documents/$documentId") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        }.andExpect {
            status { isOk() }
            jsonPath("$.title") { value("Mine") }
        }

        val id = userId(uid)
        jdbc.sql("UPDATE app_user SET terms_version = '1999-01-01' WHERE id = :id").param("id", id).update()
        mvc.post("/api/v1/ask") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"question":"What captures light?"}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CONSENT_REQUIRED") }
        }
        consent(token)
        jdbc.sql("UPDATE app_user SET privacy_version = '1999-01-01' WHERE id = :id").param("id", id).update()
        mvc.post("/api/v1/study-sets") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"documentIds":["$documentId"]}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CONSENT_REQUIRED") }
        }
        consent(token)
        mvc.post("/api/v1/documents/text") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"title":"Again","text":"After a fresh consent the upload is accepted."}"""
        }.andExpect { status { isAccepted() } }
    }

    private fun consent(token: String) {
        mvc.post("/api/v1/me/consent") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"ageConfirmed15Plus":true,"termsVersion":"${consent.termsVersion}","privacyVersion":"${consent.privacyVersion}"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.consent.satisfied") { value(true) }
            jsonPath("$.consent.ageConfirmed15Plus") { value(true) }
            jsonPath("$.consent.termsVersion") { value(consent.termsVersion) }
            jsonPath("$.consent.privacyVersion") { value(consent.privacyVersion) }
            jsonPath("$.consent.consentedAt") { isNotEmpty() }
            jsonPath("$.ageConfirmedAt") { isNotEmpty() }
            jsonPath("$.devUser") { value(false) }
        }
    }

    private fun userId(uid: String): UUID =
        jdbc.sql("SELECT id FROM app_user WHERE firebase_uid = :uid").param("uid", uid).query(UUID::class.java).single()

    private fun countUsers(uid: String): Int =
        jdbc.sql("SELECT count(*) FROM app_user WHERE firebase_uid = :uid").param("uid", uid).query(Int::class.java).single()

    private fun flag(id: UUID): Boolean =
        jdbc.sql("SELECT age_confirmed_15_plus FROM app_user WHERE id = :id").param("id", id).query(Boolean::class.java).single()

    companion object {
        private const val PROJECT_ID = "ai-study-guide-ddcc5"
        private val tokens = LocalFirebaseJwks(PROJECT_ID)

        @DynamicPropertySource
        @JvmStatic
        fun firebase(registry: DynamicPropertyRegistry) {
            registry.add("studyguide.firebase.project-id") { PROJECT_ID }
            registry.add("studyguide.firebase.jwk-set-uri") { tokens.jwkSetUri }
        }

        private fun uid(): String = "p10-" + UUID.randomUUID()
    }
}

/** RSA key and JWKS stub created when the test class loads. The private key never leaves this process. */
private class LocalFirebaseJwks(private val projectId: String) {
    val rsa: RSAKey = RSAKeyGenerator(2048)
        .keyID("phase10-test")
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.RS256)
        .generate()
    val other: RSAKey = RSAKeyGenerator(2048)
        .keyID("phase10-other")
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.RS256)
        .generate()
    val jwkSetUri: String

    init {
        val json = JWKSet(rsa.toPublicJWK()).toString().toByteArray(Charsets.UTF_8)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/jwks") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", "public, max-age=3600")
            exchange.sendResponseHeaders(200, json.size.toLong())
            exchange.responseBody.use { it.write(json) }
        }
        server.executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "phase10-jwks").apply { isDaemon = true }
        }
        server.start()
        jwkSetUri = "http://127.0.0.1:${server.address.port}/jwks"
    }

    fun sign(
        subject: String?,
        email: String?,
        emailVerified: Boolean = true,
        issuer: String = "https://securetoken.google.com/$projectId",
        audience: String? = projectId,
        issuedAt: Instant = Instant.now().minusSeconds(30),
        expiresAt: Instant = Instant.now().plusSeconds(3600),
        key: RSAKey = rsa,
    ): String {
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).type(JOSEObjectType.JWT).build()
        val claims = JWTClaimsSet.Builder()
            .issuer(issuer)
            .issueTime(Date.from(issuedAt))
            .expirationTime(Date.from(expiresAt))
            .claim("email_verified", emailVerified)
        if (subject != null) claims.subject(subject)
        if (audience != null) claims.audience(audience)
        if (email != null) claims.claim("email", email)
        val jwt = SignedJWT(header, claims.build())
        jwt.sign(RSASSASigner(key.toPrivateKey()))
        return jwt.serialize()
    }
}
