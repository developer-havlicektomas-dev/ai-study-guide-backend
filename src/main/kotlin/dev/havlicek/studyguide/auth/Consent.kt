package dev.havlicek.studyguide.auth

import dev.havlicek.studyguide.api.ApiMessages
import dev.havlicek.studyguide.api.ErrorCode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpHeaders
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor

/**
 * Current terms and privacy versions the client must send to `POST /api/v1/me/consent`.
 * API-key callers are dev/CI users. When [exemptDevCallers] is true they are treated as consented
 * so existing tests and scripts keep working without a stored consent row.
 */
@ConfigurationProperties("studyguide.consent")
data class ConsentProperties(
    val termsVersion: String = "2026-12-01",
    val privacyVersion: String = "2026-12-01",
    val exemptDevCallers: Boolean = true,
) {
    init {
        require(termsVersion.isNotBlank() && termsVersion.length <= 64) { "CONSENT_TERMS_VERSION must be 1 to 64 characters" }
        require(privacyVersion.isNotBlank() && privacyVersion.length <= 64) { "CONSENT_PRIVACY_VERSION must be 1 to 64 characters" }
    }
}

/**
 * Routes that create or send study content to a model. Reads, deletes, `/me` and `/me/consent` stay open
 * so a caller can accept the current policy, inspect what they already have, or delete it.
 *
 * Every POST, PUT, PATCH and DELETE must be in [rules] or [exempt]. `ConsentRouteCoverageTest` fails
 * the build when a new mutating route is in neither list. GET /plans and GET /usage are reads.
 */
object ConsentPaths {
    private val rules = listOf(
        "POST" to Regex("^/api/v1/documents$"),
        "POST" to Regex("^/api/v1/documents/text$"),
        "POST" to Regex("^/api/v1/documents/[^/]+/explain/stream$"),
        "POST" to Regex("^/api/v1/study-sets$"),
        "POST" to Regex("^/api/v1/ask$"),
        "POST" to Regex("^/api/v1/study-sets/[^/]+/attempts$"),
        "PUT" to Regex("^/api/v1/attempts/[^/]+/answers/[^/]+$"),
        "POST" to Regex("^/api/v1/attempts/[^/]+/finish$"),
        "POST" to Regex("^/api/v1/dev/llm/ping$"),
        "POST" to Regex("^/api/v1/dev/jobs/dummy$"),
        "POST" to Regex("^/api/v1/billing/sync$"),
    )

    /**
     * Mutating routes that do not send notes to a model: accepting the policy, cancelling a job,
     * deleting a document, the dev-only entitlement switch (off unless the flag is on),
     * the RevenueCat webhook (it authenticates with its own header, not a user consent row),
     * and account deletion. A person must be able to delete their data without accepting new terms.
     * GET /api/v1/me/export is a read, so it is not in either list.
     */
    private val exempt = listOf(
        "POST" to Regex("^/api/v1/me/consent$"),
        "DELETE" to Regex("^/api/v1/me$"),
        "POST" to Regex("^/api/v1/jobs/[^/]+/cancel$"),
        "DELETE" to Regex("^/api/v1/documents/[^/]+$"),
        "PUT" to Regex("^/api/v1/dev/entitlements/[^/]+$"),
        "POST" to Regex("^/webhooks/revenuecat$"),
    )

    fun requires(method: String, path: String): Boolean = matches(rules, method, path)

    fun exempt(method: String, path: String): Boolean = matches(exempt, method, path)

    private fun matches(table: List<Pair<String, Regex>>, method: String, path: String): Boolean {
        val normalized = normalize(path)
        val verb = method.uppercase()
        return table.any { (expected, pattern) -> expected == verb && pattern.matches(normalized) }
    }

    internal fun normalize(path: String): String {
        val bare = path.substringBefore('?')
        return if (bare.length > 1 && bare.endsWith('/')) bare.dropLast(1) else bare
    }
}

@Component
class ConsentGate(
    private val users: AppUserRepository,
    private val consent: ConsentProperties,
) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath)
        if (!ConsentPaths.requires(request.method, path)) return true
        val caller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller ?: return true
        if (caller.via == CurrentCaller.Via.API_KEY && consent.exemptDevCallers) return true
        val user = users.findActive(caller.userId)
        if (user == null) {
            ProblemResponses.write(request, response, ErrorCode.UNAUTHENTICATED.problem("User no longer exists"))
            return false
        }
        if (user.hasCurrentConsent(consent.termsVersion, consent.privacyVersion)) return true
        val detail = ApiMessages.of(
            "CONSENT_REQUIRED",
            request.getHeader(HttpHeaders.ACCEPT_LANGUAGE),
            user.preferredLanguage,
        )
        ProblemResponses.write(
            request, response,
            ErrorCode.CONSENT_REQUIRED.problem(
                detail,
                mapOf(
                    "requiredTermsVersion" to consent.termsVersion,
                    "requiredPrivacyVersion" to consent.privacyVersion,
                ),
            ),
        )
        return false
    }
}
