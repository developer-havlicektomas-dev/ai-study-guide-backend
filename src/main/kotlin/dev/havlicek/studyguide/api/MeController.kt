package dev.havlicek.studyguide.api

import dev.havlicek.studyguide.auth.AppUser
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.ConsentProperties
import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class ConsentStatus(
    val ageConfirmed15Plus: Boolean,
    val termsVersion: String?,
    val privacyVersion: String?,
    val consentedAt: Instant?,
    /** True when the stored consent matches the current versions, or the caller is an exempt dev API key. */
    val satisfied: Boolean,
    /** True when an API-key dev/CI caller is allowed through without a stored consent row. */
    val devExempt: Boolean,
    val requiredTermsVersion: String,
    val requiredPrivacyVersion: String,
)

data class MeResponse(
    val id: UUID,
    val email: String?,
    val preferredLanguage: String?,
    val ageConfirmedAt: Instant?,
    val createdAt: Instant,
    val authenticatedVia: String,
    /** True for every API-key caller. Those keys are dev/CI credentials, not mobile users. */
    val devUser: Boolean,
    val consent: ConsentStatus,
) {
    companion object {
        fun of(user: AppUser, caller: CurrentCaller, consent: ConsentProperties): MeResponse {
            val devExempt = caller.via == CurrentCaller.Via.API_KEY && consent.exemptDevCallers
            return MeResponse(
                id = user.id,
                email = user.email,
                preferredLanguage = user.preferredLanguage,
                ageConfirmedAt = user.ageConfirmedAt,
                createdAt = user.createdAt,
                authenticatedVia = caller.via.name,
                devUser = caller.via == CurrentCaller.Via.API_KEY,
                consent = ConsentStatus(
                    ageConfirmed15Plus = user.ageConfirmed15Plus,
                    termsVersion = user.termsVersion,
                    privacyVersion = user.privacyVersion,
                    consentedAt = user.consentedAt,
                    satisfied = devExempt || user.hasCurrentConsent(consent.termsVersion, consent.privacyVersion),
                    devExempt = devExempt,
                    requiredTermsVersion = consent.termsVersion,
                    requiredPrivacyVersion = consent.privacyVersion,
                ),
            )
        }
    }
}

data class ConsentRequest(
    val ageConfirmed15Plus: Boolean? = null,
    val termsVersion: String? = null,
    val privacyVersion: String? = null,
)

@RestController
@RequestMapping("/api/v1")
class MeController(
    private val users: AppUserRepository,
    private val consent: ConsentProperties,
) {
    /** The authenticated user's profile. Reachable before consent, so the client can see which versions to accept. */
    @GetMapping("/me")
    fun me(caller: CurrentCaller): MeResponse {
        val user = users.findActive(caller.userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        return MeResponse.of(user, caller, consent)
    }

    /**
     * Records "confirmed 15+" and the terms and privacy versions. [ConsentRequest.ageConfirmed15Plus] must be true
     * and both versions must equal the configured current versions. No date of birth is stored.
     * Reachable before consent. A false confirmation is 422 and does not clear a consent already stored.
     */
    @PostMapping("/me/consent")
    fun grant(caller: CurrentCaller, request: HttpServletRequest, @RequestBody body: ConsentRequest): MeResponse {
        val header = request.getHeader(HttpHeaders.ACCEPT_LANGUAGE)
        val user = users.findActive(caller.userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        if (body.ageConfirmed15Plus != true) {
            throw ApiException(ErrorCode.UNPROCESSABLE, ApiMessages.of("AGE_NOT_CONFIRMED", header, user.preferredLanguage))
        }
        val terms = body.termsVersion?.trim().orEmpty()
        val privacy = body.privacyVersion?.trim().orEmpty()
        if (terms != consent.termsVersion || privacy != consent.privacyVersion) {
            throw ApiException(
                ErrorCode.UNPROCESSABLE,
                ApiMessages.of(
                    "CONSENT_VERSION",
                    header,
                    user.preferredLanguage,
                    mapOf("terms" to consent.termsVersion, "privacy" to consent.privacyVersion),
                ),
                mapOf("requiredTermsVersion" to consent.termsVersion, "requiredPrivacyVersion" to consent.privacyVersion),
            )
        }
        val saved = users.recordConsent(caller.userId, terms, privacy)
            ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        return MeResponse.of(saved, caller, consent)
    }
}
