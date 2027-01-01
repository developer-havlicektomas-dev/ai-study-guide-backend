package dev.havlicek.studyguide.auth

import dev.havlicek.studyguide.api.ApiMessages
import dev.havlicek.studyguide.api.ErrorCode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.convert.converter.Converter
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.AuthenticationException
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimNames
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.web.AuthenticationEntryPoint
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * `FIREBASE_PROJECT_ID` empty → Firebase JWT authentication is off and API keys are the only credentials.
 * The project id is not a secret. Issuer is `https://securetoken.google.com/<project-id>`, audience is the
 * project id, and the signing keys are Google's securetoken JWKS.
 */
@ConfigurationProperties("studyguide.firebase")
data class FirebaseProperties(
    val projectId: String = "",
    val jwkSetUri: String = DEFAULT_JWKS,
) {
    val enabled: Boolean get() = projectId.isNotBlank()
    val issuer: String get() = "https://securetoken.google.com/$projectId"

    init {
        if (enabled) {
            require(PROJECT_ID.matches(projectId)) { "FIREBASE_PROJECT_ID must be a Firebase project id (lowercase letters, digits, hyphens)" }
            require(jwkSetUri.isNotBlank()) { "FIREBASE_JWK_SET_URI must not be blank" }
        }
    }

    companion object {
        const val DEFAULT_JWKS = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com"
        private val PROJECT_ID = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    }
}

internal object FirebaseTokens {
    private val clock: Clock = Clock.systemUTC()

    fun decoder(props: FirebaseProperties): JwtDecoder {
        val decoder = NimbusJwtDecoder.withJwkSetUri(props.jwkSetUri).build()
        decoder.setJwtValidator(
            DelegatingOAuth2TokenValidator(
                JwtValidators.createDefaultWithIssuer(props.issuer),
                AudienceValidator(props.projectId),
                SubjectValidator(),
                IssuedAtValidator(clock),
            ),
        )
        return decoder
    }
}

/** Firebase ID tokens carry a single string `aud` equal to the project id. */
private class AudienceValidator(private val projectId: String) : OAuth2TokenValidator<Jwt> {
    override fun validate(token: Jwt): OAuth2TokenValidatorResult =
        if (audiencesOf(token) == setOf(projectId)) OAuth2TokenValidatorResult.success()
        else failure("aud must equal the Firebase project id")
}

private class SubjectValidator : OAuth2TokenValidator<Jwt> {
    override fun validate(token: Jwt): OAuth2TokenValidatorResult {
        val sub = token.subject
        return if (!sub.isNullOrBlank() && sub.length <= MAX_UID) OAuth2TokenValidatorResult.success()
        else failure("sub must be a non-empty Firebase uid")
    }

    companion object {
        const val MAX_UID = 128
    }
}

/** `exp` is checked by [org.springframework.security.oauth2.jwt.JwtTimestampValidator]. `iat` is required and not far in the future. */
private class IssuedAtValidator(private val clock: Clock) : OAuth2TokenValidator<Jwt> {
    override fun validate(token: Jwt): OAuth2TokenValidatorResult {
        val iat = token.issuedAt ?: return failure("iat is required")
        if (iat.isAfter(Instant.now(clock).plus(SKEW))) return failure("iat is in the future")
        return OAuth2TokenValidatorResult.success()
    }

    companion object {
        private val SKEW: Duration = Duration.ofSeconds(60)
    }
}

private fun failure(description: String): OAuth2TokenValidatorResult =
    OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", description, null))

internal fun audiencesOf(token: Jwt): Set<String> {
    val declared = token.audience.orEmpty().filter { it.isNotBlank() }.toSet()
    if (declared.isNotEmpty()) return declared
    return when (val raw = token.claims[JwtClaimNames.AUD]) {
        is String -> setOf(raw)
        is Collection<*> -> raw.mapNotNull { it?.toString() }.toSet()
        else -> emptySet()
    }.filter { it.isNotBlank() }.toSet()
}

/**
 * A decoded Firebase ID token becomes the same [CurrentCaller] API keys use.
 * `email_verified` is not an authentication failure: an unverified address is 403 `EMAIL_NOT_VERIFIED`.
 * The first valid token for a uid inserts one `app_user` row.
 */
internal class FirebaseAuthenticationConverter(
    private val users: AppUserRepository,
) : Converter<Jwt, AbstractAuthenticationToken> {
    override fun convert(jwt: Jwt): AbstractAuthenticationToken {
        if (jwt.claims["email_verified"] != true) {
            throw OAuth2AuthenticationException(OAuth2Error("email_not_verified", "Email is not verified", null))
        }
        val email = jwt.getClaimAsString("email")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_EMAIL }
        val uid = jwt.subject?.takeIf { it.isNotBlank() }
            ?: throw OAuth2AuthenticationException(OAuth2Error("invalid_token", "sub must be a non-empty Firebase uid", null))
        val userId = users.upsertByFirebaseUid(uid, email)
        if (users.findActive(userId) == null) {
            throw OAuth2AuthenticationException(OAuth2Error("account_unavailable", "User no longer exists", null))
        }
        return CallerAuthentication(CurrentCaller(userId, CurrentCaller.Via.FIREBASE))
    }

    companion object {
        const val MAX_EMAIL = 320
    }
}

/** Bearer-token failures: unverified email is 403, everything else is 401. The body is ProblemDetail, like API-key errors. */
internal class FirebaseAuthenticationEntryPoint(private val projectId: String) : AuthenticationEntryPoint {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun commence(request: HttpServletRequest, response: HttpServletResponse, authException: AuthenticationException) {
        val codes = oauthErrorCodes(authException)
        log.warn("Firebase authentication failed: {}", codes.firstOrNull() ?: authException.javaClass.simpleName)
        val header = request.getHeader(HttpHeaders.ACCEPT_LANGUAGE)
        when {
            "email_not_verified" in codes -> ProblemResponses.write(
                request, response,
                ErrorCode.EMAIL_NOT_VERIFIED.problem(ApiMessages.of("EMAIL_NOT_VERIFIED", header)),
                mapOf(HttpHeaders.WWW_AUTHENTICATE to "Bearer realm=\"$projectId\", error=\"email_not_verified\""),
            )
            "account_unavailable" in codes -> ProblemResponses.write(
                request, response,
                ErrorCode.UNAUTHENTICATED.problem("User no longer exists"),
                mapOf(HttpHeaders.WWW_AUTHENTICATE to "Bearer realm=\"$projectId\", error=\"invalid_token\""),
            )
            else -> ProblemResponses.write(
                request, response,
                ErrorCode.UNAUTHENTICATED.problem("Invalid or expired Firebase ID token"),
                mapOf(HttpHeaders.WWW_AUTHENTICATE to "Bearer realm=\"$projectId\", error=\"invalid_token\""),
            )
        }
    }
}

internal fun oauthErrorCodes(error: Throwable): List<String> {
    val codes = mutableListOf<String>()
    var current: Throwable? = error
    repeat(8) {
        val item = current ?: return codes
        if (item is OAuth2AuthenticationException) codes += item.error.errorCode
        current = item.cause?.takeIf { cause -> cause !== item }
    }
    return codes
}
