package dev.havlicek.studyguide.billing

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/**
 * RevenueCat. Every secret is an env var with no default. An empty webhook authorization value
 * rejects every webhook (fail closed) so a missing config cannot accept traffic.
 * [apiBaseUrl] is not a secret: point it at `https://api.revenuecat.com` or at a local mock.
 */
@ConfigurationProperties("studyguide.revenuecat")
data class RevenueCatProperties(
    /** Exact `Authorization` header value configured in the RevenueCat dashboard. */
    val webhookAuth: String = "",
    /** Optional HMAC signing secret. Blank skips signature verification. */
    val webhookHmacSecret: String = "",
    /** Secret API key for REST API v2. Never logged. Blank makes REST calls fail until it is set. */
    val secretApiKey: String = "",
    /** RevenueCat project id (`proj…`). */
    val projectId: String = "",
    /** Origin of REST API v2. No path, no userinfo. */
    val apiBaseUrl: String = "https://api.revenuecat.com",
    /** Sandbox events are stored and ignored unless this is true. */
    val acceptSandbox: Boolean = false,
    /**
     * RevenueCat entitlement id that means PRO. REST API v2 returns this as `entitlement_id`
     * (often `entl…` in a real project). The default `pro` matches the fixtures and a project
     * whose entitlement id is the literal `pro`.
     */
    val proEntitlementId: String = "pro",
    /** `POST /api/v1/billing/sync` budget per user, per rolling minute. */
    val syncPerMinute: Int = 6,
    /** How many times a stored event calls REST before it is marked FAILED. */
    val maxAttempts: Int = 5,
    val retryBase: Duration = Duration.ofSeconds(2),
    val retryCap: Duration = Duration.ofMinutes(2),
    val pollInterval: Duration = Duration.ofSeconds(2),
    /** A PROCESSING row older than this is claimed again (the worker died mid-call). */
    val staleLock: Duration = Duration.ofMinutes(2),
    val requestTimeout: Duration = Duration.ofSeconds(10),
    /** False skips the poller. The eval process sets this so a webhook retry loop does not start. */
    val processorEnabled: Boolean = true,
) {
    init {
        require(syncPerMinute >= 1) { "REVENUECAT_SYNC_PER_MINUTE must be at least 1" }
        require(maxAttempts >= 1) { "REVENUECAT_MAX_ATTEMPTS must be at least 1" }
        require(proEntitlementId.isNotBlank() && proEntitlementId.length <= 255) {
            "REVENUECAT_PRO_ENTITLEMENT_ID must be 1 to 255 characters"
        }
        require(!retryBase.isNegative && !retryCap.isNegative && !pollInterval.isNegative) {
            "RevenueCat durations must not be negative"
        }
        require(!staleLock.isNegative && !staleLock.isZero) { "REVENUECAT_STALE_LOCK must be positive" }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "REVENUECAT_REQUEST_TIMEOUT must be positive" }
        val uri = runCatching { URI.create(apiBaseUrl) }.getOrElse {
            throw IllegalArgumentException("REVENUECAT_API_BASE_URL is not a valid URL")
        }
        require(uri.scheme == "https" || uri.scheme == "http") { "REVENUECAT_API_BASE_URL must be http or https" }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null) {
            "REVENUECAT_API_BASE_URL must be an origin without userinfo"
        }
    }
}
