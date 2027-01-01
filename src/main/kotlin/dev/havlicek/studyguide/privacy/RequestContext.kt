package dev.havlicek.studyguide.privacy

import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.LlmProperties
import dev.havlicek.studyguide.llm.safetyIdentifier
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerInterceptor
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `LOG_FORMAT=json` selects Spring Boot's ECS console encoder. `logstash` selects the logstash encoder.
 * Anything else (including unset) stays on the plain pattern. The value is not a secret.
 *
 * Boot 4.1 loads this from `META-INF/spring.factories` under
 * `org.springframework.boot.EnvironmentPostProcessor`. The `META-INF/spring/` file used by Boot 3
 * is not read, and the interface lives in `org.springframework.boot`, not `org.springframework.boot.env`.
 * It has to run before [org.springframework.boot.context.logging.LoggingApplicationListener], which this
 * registration does: logging is initialized from the environment after post-processors.
 */
class LogFormatEnvironmentPostProcessor : EnvironmentPostProcessor {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val format = when (environment.getProperty("LOG_FORMAT")?.trim()?.lowercase()) {
            "json", "ecs" -> "ecs"
            "logstash" -> "logstash"
            else -> return
        }
        environment.propertySources.addFirst(
            MapPropertySource("log-format", mapOf("logging.structured.format.console" to format)),
        )
    }
}

/**
 * One id per request, echoed as `X-Request-Id` and stored as `requestId` and `traceId`.
 * An inbound id is kept only when it is a short token. Note text cannot ride in on that header.
 * Structured JSON logs pick these up from the MDC. The user id is never written here; the hash is.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val inbound = request.getHeader(REQUEST_ID)?.trim().orEmpty()
        val id = if (SAFE.matches(inbound)) inbound else UUID.randomUUID().toString()
        MDC.put(REQUEST_ID_KEY, id)
        MDC.put(TRACE_ID_KEY, id)
        response.setHeader(REQUEST_ID, id)
        try {
            chain.doFilter(request, response)
        } finally {
            MDC.remove(REQUEST_ID_KEY)
            MDC.remove(TRACE_ID_KEY)
            MDC.remove(USER_HASH_KEY)
        }
    }

    companion object {
        const val REQUEST_ID = "X-Request-Id"
        const val REQUEST_ID_KEY = "requestId"
        const val TRACE_ID_KEY = "traceId"
        const val USER_HASH_KEY = "userIdHash"
        private val SAFE = Regex("^[A-Za-z0-9._:-]{8,64}$")
    }
}

/**
 * Puts the HMAC of the caller id into the MDC after authentication. Email and the raw id stay out.
 */
@Component
class UserHashInterceptor(private val llm: LlmProperties) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val caller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller
        if (caller != null) {
            MDC.put(RequestIdFilter.USER_HASH_KEY, safetyIdentifier(caller.userId, llm.safetyIdentifierSalt))
        }
        return true
    }
}

/**
 * Stamps `last_active_at` at most once per UTC day per user. The in-memory day skips the update
 * after the first hit in this process. The SQL guard is the same check, so two instances cannot
 * write more than once per day either. A failure here does not fail the request.
 */
@Component
class ActivityTracker(
    private val users: dev.havlicek.studyguide.auth.AppUserRepository,
    private val clock: Clock,
) : HandlerInterceptor {
    private val seen = ConcurrentHashMap<UUID, LocalDate>()

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val caller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller ?: return true
        val today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)
        if (seen[caller.userId] == today) return true
        runCatching { users.touchLastActive(caller.userId, clock.instant()) }
        seen[caller.userId] = today
        if (seen.size > MAX_SEEN) seen.entries.removeIf { it.value != today }
        return true
    }

    companion object {
        private const val MAX_SEEN = 10_000
    }
}

internal fun startOfUtcDay(instant: Instant): Instant =
    instant.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
