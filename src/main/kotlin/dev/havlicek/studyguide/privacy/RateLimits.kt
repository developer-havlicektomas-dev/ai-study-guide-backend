package dev.havlicek.studyguide.privacy

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ApiMessages
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.ConsentPaths
import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpHeaders
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * One in-process limiter for the routes that are easy to hammer.
 * Each bucket has a per-user window and a per-IP window. v1 runs as a single instance:
 * a second process would not share these counters. Put a shared store in front before running more than one.
 */
@ConfigurationProperties("studyguide.rate-limit")
data class RateLimitProperties(
    val enabled: Boolean = true,
    val uploadsPerMinute: Int = 30,
    val uploadsPerIpPerMinute: Int = 120,
    val asksPerMinute: Int = 30,
    val asksPerIpPerMinute: Int = 120,
    val explainPerMinute: Int = 20,
    val explainPerIpPerMinute: Int = 80,
    val exportPerMinute: Int = 2,
    val exportPerIpPerMinute: Int = 10,
    /** Falls back to the RevenueCat sync budget when the env var is unset, so one number configures both. */
    val billingSyncPerMinute: Int = 6,
    val billingSyncPerIpPerMinute: Int = 60,
) {
    init {
        listOf(
            uploadsPerMinute, uploadsPerIpPerMinute,
            asksPerMinute, asksPerIpPerMinute,
            explainPerMinute, explainPerIpPerMinute,
            exportPerMinute, exportPerIpPerMinute,
            billingSyncPerMinute, billingSyncPerIpPerMinute,
        ).forEach { require(it >= 1) { "rate limits must be at least 1 per minute" } }
    }

    fun userLimit(bucket: RateBucket): Int = when (bucket) {
        RateBucket.UPLOAD -> uploadsPerMinute
        RateBucket.ASK -> asksPerMinute
        RateBucket.EXPLAIN -> explainPerMinute
        RateBucket.EXPORT -> exportPerMinute
        RateBucket.BILLING_SYNC -> billingSyncPerMinute
    }

    fun ipLimit(bucket: RateBucket): Int = when (bucket) {
        RateBucket.UPLOAD -> uploadsPerIpPerMinute
        RateBucket.ASK -> asksPerIpPerMinute
        RateBucket.EXPLAIN -> explainPerIpPerMinute
        RateBucket.EXPORT -> exportPerIpPerMinute
        RateBucket.BILLING_SYNC -> billingSyncPerIpPerMinute
    }
}

enum class RateBucket { UPLOAD, ASK, EXPLAIN, EXPORT, BILLING_SYNC }

object RatePaths {
    private val explain = Regex("^/api/v1/documents/[^/]+/explain/stream$")

    fun bucket(method: String, path: String): RateBucket? {
        val verb = method.uppercase()
        val normalized = ConsentPaths.normalize(path)
        return when {
            verb == "POST" && (normalized == "/api/v1/documents" || normalized == "/api/v1/documents/text") -> RateBucket.UPLOAD
            verb == "POST" && normalized == "/api/v1/ask" -> RateBucket.ASK
            verb == "POST" && explain.matches(normalized) -> RateBucket.EXPLAIN
            verb == "GET" && normalized == "/api/v1/me/export" -> RateBucket.EXPORT
            verb == "POST" && normalized == "/api/v1/billing/sync" -> RateBucket.BILLING_SYNC
            else -> null
        }
    }
}

/**
 * The client address is the first `X-Forwarded-For` hop when that header is a single token,
 * otherwise the socket address. v1 assumes one reverse proxy in front of this process.
 */
fun clientIp(request: HttpServletRequest): String {
    val forwarded = request.getHeader("X-Forwarded-For")
        ?.substringBefore(',')
        ?.trim()
        .orEmpty()
    if (forwarded.isNotEmpty() && forwarded.length <= 64 && forwarded.none { it.isWhitespace() }) return forwarded
    return request.remoteAddr?.takeIf { it.isNotBlank() } ?: "unknown"
}

@Component
class RequestRateLimiter(
    private val props: RateLimitProperties,
    private val clock: Clock,
) {
    private val windows = ConcurrentHashMap<String, Window>()

    /**
     * Null when the call is allowed. Otherwise whole seconds until the oldest hit leaves the window.
     * The user window is checked first. A rejection does not take a slot.
     */
    fun retryAfter(bucket: RateBucket, userId: UUID, ip: String): Long? {
        if (!props.enabled) return null
        val now = clock.instant()
        val userKey = key("user", bucket, userId.toString())
        val ipKey = key("ip", bucket, ip)
        wait(userKey, props.userLimit(bucket), now)?.let { return it }
        wait(ipKey, props.ipLimit(bucket), now)?.let { return it }
        record(userKey, now)
        record(ipKey, now)
        return null
    }

    /** Seconds until the window has room, or null when this call may proceed. Does not record the call. */
    private fun wait(key: String, limit: Int, now: Instant): Long? {
        val window = windows.computeIfAbsent(key) { Window() }
        synchronized(window) {
            val cutoff = now.minus(Duration.ofMinutes(1))
            window.hits.removeIf { !it.isAfter(cutoff) }
            if (window.hits.size < limit) return null
            val oldest = window.hits.minOrNull() ?: now
            return Duration.between(now, oldest.plus(Duration.ofMinutes(1))).seconds.coerceAtLeast(1)
        }
    }

    private fun record(key: String, now: Instant) {
        val window = windows.computeIfAbsent(key) { Window() }
        synchronized(window) { window.hits += now }
    }

    private fun key(scope: String, bucket: RateBucket, id: String) = "$scope:${bucket.name}:$id"

    private class Window {
        val hits = ArrayList<Instant>()
    }
}

@Component
class RateLimitInterceptor(
    private val limiter: RequestRateLimiter,
    private val users: AppUserRepository,
) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath)
        val bucket = RatePaths.bucket(request.method, path) ?: return true
        val caller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller ?: return true
        val retryAfter = limiter.retryAfter(bucket, caller.userId, clientIp(request)) ?: return true
        val preferred = users.findActive(caller.userId)?.preferredLanguage
        throw ApiException(
            ErrorCode.RATE_LIMITED,
            ApiMessages.of(
                "RATE_LIMITED",
                request.getHeader(HttpHeaders.ACCEPT_LANGUAGE),
                preferred,
                mapOf("seconds" to retryAfter.toString()),
            ),
            headers = mapOf(HttpHeaders.RETRY_AFTER to retryAfter.toString()),
        )
    }
}
