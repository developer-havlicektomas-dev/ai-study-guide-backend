package dev.havlicek.studyguide.billing

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.EntitlementSource
import dev.havlicek.studyguide.plans.EntitlementStatus
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val MAX_WEBHOOK_BODY = 256 * 1024

/**
 * RevenueCat calls this. It is not a Firebase route: the chain permits it and the handler checks
 * the dashboard `Authorization` value plus the optional HMAC. The response does not wait for REST.
 */
@RestController
class RevenueCatWebhookController(
    private val props: RevenueCatProperties,
    private val store: BillingEventStore,
    private val processor: BillingProcessor,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/webhooks/revenuecat")
    fun receive(request: HttpServletRequest): ResponseEntity<Map<String, Boolean>> {
        val body = readBody(request)
        val now = clock.instant()
        val authorized = SecretEquals.equals(props.webhookAuth, request.getHeader(HttpHeaders.AUTHORIZATION))
        if (body.overflow) {
            if (!authorized) throw ApiException(ErrorCode.UNAUTHENTICATED, "Invalid webhook credentials")
            throw ApiException(ErrorCode.PAYLOAD_TOO_LARGE, "Webhook body is too large")
        }
        val signed = RevenueCatSignature.matches(
            props.webhookHmacSecret,
            body.bytes,
            request.getHeader(REVENUECAT_SIGNATURE_HEADER),
            now,
        )
        if (!authorized || !signed) throw ApiException(ErrorCode.UNAUTHENTICATED, "Invalid webhook credentials")
        val event = parseEvent(body.bytes)
        val stored = try {
            store.insertPending(
                NewBillingEvent(
                    id = event.id,
                    type = event.type,
                    appUserId = event.appUserId,
                    environment = event.environment,
                    payload = String(body.bytes, Charsets.UTF_8),
                    receivedAt = now,
                ),
            )
        } catch (e: DataAccessException) {
            log.warn("billing event was not stored ({})", e.javaClass.simpleName)
            throw ApiException(ErrorCode.INVALID_REQUEST, "Webhook payload could not be stored")
        }
        if (stored) processor.dispatch(event.id)
        return ResponseEntity.ok(mapOf("received" to true))
    }

    private fun parseEvent(body: ByteArray): ParsedEvent {
        val root = try {
            json.readTree(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            log.warn("webhook body was not JSON ({})", e.javaClass.simpleName)
            throw ApiException(ErrorCode.INVALID_REQUEST, "Webhook body is not JSON")
        }
        val event = root.path("event")
        if (!event.isObject) throw ApiException(ErrorCode.INVALID_REQUEST, "Webhook event is missing")
        val id = event.path("id").asString("").trim()
        val type = event.path("type").asString("").trim()
        if (id.isEmpty() || id.length > 256 || type.isEmpty() || type.length > 64) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "Webhook event id and type are required")
        }
        val environment = event.path("environment").asString("").trim().take(32).ifEmpty { null }
        return ParsedEvent(id, type, RevenueCatSync.storedAppUserId(event), environment)
    }

    private fun readBody(request: HttpServletRequest): CappedBody {
        if (request.contentLength > MAX_WEBHOOK_BODY) return CappedBody(ByteArray(0), overflow = true)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        val input = request.inputStream
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_WEBHOOK_BODY) return CappedBody(ByteArray(0), overflow = true)
            out.write(buf, 0, n)
        }
        return CappedBody(out.toByteArray(), overflow = false)
    }

    private data class CappedBody(val bytes: ByteArray, val overflow: Boolean)
    private data class ParsedEvent(val id: String, val type: String, val appUserId: String?, val environment: String?)
}

data class BillingSyncResponse(
    val userId: UUID,
    val plan: Plan,
    val source: EntitlementSource,
    val status: EntitlementStatus,
    val store: String?,
    val environment: String?,
    val expiresAt: Instant?,
    val rcCustomerId: String?,
    val updatedAt: Instant,
    val effectivePlan: Plan,
    val applied: Boolean,
    val detail: String,
)

/**
 * The app calls this after a purchase. Consent is required (Phase 10 allowlist). The plan is whatever REST says now.
 */
@RestController
@RequestMapping("/api/v1/billing")
class BillingSyncController(
    private val users: AppUserRepository,
    private val sync: RevenueCatSync,
    private val limiter: SyncRateLimiter,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/sync")
    fun sync(caller: CurrentCaller): BillingSyncResponse {
        val retryAfter = limiter.retryAfter(caller.userId)
        if (retryAfter != null) {
            throw ApiException(
                ErrorCode.RATE_LIMITED,
                "Too many billing sync requests",
                headers = mapOf(HttpHeaders.RETRY_AFTER to retryAfter.toString()),
            )
        }
        val user = users.findActive(caller.userId) ?: throw ApiException(ErrorCode.NOT_FOUND, "User not found")
        if (user.firebaseUid.isNullOrBlank()) {
            throw ApiException(ErrorCode.UNPROCESSABLE, "This user has no Firebase uid to sync")
        }
        val outcome = try {
            sync.syncUser(user)
        } catch (e: RevenueCatException) {
            log.warn("billing sync failed for user {}: {}", user.id, e.message)
            throw ApiException(
                ErrorCode.BILLING_UNAVAILABLE,
                "The billing provider is unavailable. Please retry shortly.",
            )
        }
        val row = outcome.entitlement
        val now = clock.instant()
        return BillingSyncResponse(
            userId = row.userId,
            plan = row.plan,
            source = row.source,
            status = row.status,
            store = row.store,
            environment = row.environment,
            expiresAt = row.expiresAt,
            rcCustomerId = row.rcCustomerId,
            updatedAt = row.updatedAt,
            effectivePlan = row.effectivePlan(now),
            applied = outcome.applied,
            detail = outcome.detail,
        )
    }
}

/** Rolling one-minute window per user. In-process: one app instance, which is what this service runs as. */
@Component
class SyncRateLimiter(
    props: RevenueCatProperties,
    private val clock: Clock,
) {
    private val limit = props.syncPerMinute
    private val windows = ConcurrentHashMap<UUID, Window>()

    /** Null when the call is allowed. Otherwise whole seconds until the oldest hit leaves the window. */
    fun retryAfter(userId: UUID): Long? {
        val window = windows.computeIfAbsent(userId) { Window() }
        val now = clock.instant()
        synchronized(window) {
            val cutoff = now.minus(Duration.ofMinutes(1))
            window.hits.removeIf { !it.isAfter(cutoff) }
            if (window.hits.size >= limit) {
                val oldest = window.hits.minOrNull() ?: now
                return Duration.between(now, oldest.plus(Duration.ofMinutes(1))).seconds.coerceAtLeast(1)
            }
            window.hits += now
            return null
        }
    }

    private class Window {
        val hits = ArrayList<Instant>()
    }
}

