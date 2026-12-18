package dev.havlicek.studyguide.billing

import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.EntitlementStatus
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Instant

/** One active entitlement from REST API v2. [expiresAt] null means lifetime access. */
data class ActiveEntitlement(val entitlementId: String, val expiresAt: Instant?)

/** What the re-read means for our `entitlement` row. An expired item is already not active. */
data class PlanDecision(val plan: Plan, val status: EntitlementStatus, val expiresAt: Instant?)

/**
 * The REST re-read is the plan. Webhook `entitlement_ids` are not consulted.
 * [proEntitlementId] is matched against `entitlement_id`. None active, or only an already-expired row, is FREE.
 */
object RevenueCatPlans {
    fun decide(items: List<ActiveEntitlement>, proEntitlementId: String, now: Instant): PlanDecision {
        val match = items
            .filter { it.entitlementId == proEntitlementId }
            .filter { it.expiresAt == null || it.expiresAt.isAfter(now) }
            .maxByOrNull { it.expiresAt ?: Instant.MAX }
        return if (match == null) PlanDecision(Plan.FREE, EntitlementStatus.INACTIVE, null)
        else PlanDecision(Plan.PRO, EntitlementStatus.ACTIVE, match.expiresAt)
    }

    /** V11 only allows these two. Other RevenueCat stores are recorded as null rather than failing the sync. */
    fun storeOf(raw: String?): String? = when (raw?.trim()?.uppercase()) {
        "APP_STORE" -> "APP_STORE"
        "PLAY_STORE" -> "PLAY_STORE"
        else -> null
    }

    fun environmentOf(raw: String?): String? = when (raw?.trim()?.uppercase()) {
        "PRODUCTION" -> "PRODUCTION"
        "SANDBOX" -> "SANDBOX"
        else -> null
    }
}

/** Failure talking to RevenueCat. The message is safe to store: it never includes the API key or a response body. */
class RevenueCatException(message: String) : RuntimeException(message)

/** Reads active entitlements. Tests replace this with a double; production uses [RevenueCatHttpClient]. */
interface RevenueCatClient {
    fun activeEntitlements(appUserId: String): List<ActiveEntitlement>
}

/**
 * `GET /v2/projects/{project_id}/customers/{customer_id}/active_entitlements`.
 * The customer id is the Firebase uid (RevenueCat app user id). A 404 is an empty list.
 * Follows `next_page` only when it stays on [RevenueCatProperties.apiBaseUrl].
 */
@Component
class RevenueCatHttpClient(
    private val props: RevenueCatProperties,
    private val json: JsonMapper,
) : RevenueCatClient {
    private val log = LoggerFactory.getLogger(javaClass)
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(props.requestTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun activeEntitlements(appUserId: String): List<ActiveEntitlement> {
        if (props.secretApiKey.isBlank() || props.projectId.isBlank()) {
            throw RevenueCatException("RevenueCat REST client is not configured")
        }
        val first = origin().resolve(firstPath(appUserId))
        val out = ArrayList<ActiveEntitlement>()
        var next: URI? = first
        var page = 0
        while (next != null && page < MAX_PAGES) {
            page++
            val payload = get(next, firstPage = page == 1)
            if (payload == null) return emptyList()
            val root = parse(payload)
            val items = root.path("items")
            if (items.isArray) {
                for (item in items) out += readItem(item)
            }
            val link = root.path("next_page")
            next = if (link.isMissingNode || link.isNull || link.asString().isBlank()) null else resolveNext(link.asString())
        }
        return out
    }

    /** Null means the customer does not exist (HTTP 404) on the first page. */
    private fun get(uri: URI, firstPage: Boolean): String? {
        val request = HttpRequest.newBuilder(uri)
            .timeout(props.requestTimeout)
            .header("Authorization", "Bearer ${props.secretApiKey}")
            .header("Accept", "application/json")
            .GET()
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RevenueCatException("RevenueCat request was interrupted")
        } catch (e: Exception) {
            log.warn("RevenueCat request failed ({})", e.javaClass.simpleName)
            throw RevenueCatException("RevenueCat request failed")
        }
        if (response.statusCode() == 404 && firstPage) return null
        if (response.statusCode() !in 200..299) {
            throw RevenueCatException("RevenueCat active entitlements failed with HTTP ${response.statusCode()}")
        }
        val body = response.body() ?: ""
        if (body.length > MAX_BODY) throw RevenueCatException("RevenueCat response is too large")
        return body
    }

    private fun parse(body: String): JsonNode = try {
        json.readTree(body)
    } catch (e: Exception) {
        log.warn("RevenueCat response was not JSON ({})", e.javaClass.simpleName)
        throw RevenueCatException("RevenueCat response was not JSON")
    }

    private fun readItem(item: JsonNode): ActiveEntitlement {
        val id = item.path("entitlement_id").asString("")
        val expires = item.get("expires_at")
        val at = when {
            expires == null || expires.isNull || expires.isMissingNode -> null
            expires.isNumber -> Instant.ofEpochMilli(expires.asLong())
            else -> null
        }
        return ActiveEntitlement(id, at)
    }

    private fun firstPath(appUserId: String): String {
        val project = encode(props.projectId)
        val customer = encode(appUserId)
        return "/v2/projects/$project/customers/$customer/active_entitlements?limit=100"
    }

    private fun resolveNext(next: String): URI {
        val resolved = try {
            origin().resolve(next)
        } catch (e: Exception) {
            throw RevenueCatException("RevenueCat next_page could not be read")
        }
        if (!sameOrigin(resolved)) throw RevenueCatException("RevenueCat next_page left the configured API host")
        return resolved
    }

    private fun origin(): URI = URI.create(props.apiBaseUrl.trimEnd('/') + "/")

    private fun sameOrigin(candidate: URI): Boolean {
        val base = URI.create(props.apiBaseUrl)
        if (!candidate.scheme.equals(base.scheme, ignoreCase = true)) return false
        if (!candidate.host.equals(base.host, ignoreCase = true)) return false
        return effectivePort(candidate) == effectivePort(base)
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme.equals("https", true)) 443 else 80
    }

    private fun encode(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        private const val MAX_PAGES = 10
        private const val MAX_BODY = 1_000_000
    }
}
