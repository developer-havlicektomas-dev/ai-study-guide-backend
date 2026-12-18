package dev.havlicek.studyguide.billing

import dev.havlicek.studyguide.auth.AppUser
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.plans.Entitlement
import dev.havlicek.studyguide.plans.EntitlementRepository
import dev.havlicek.studyguide.plans.RevenueCatEntitlement
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock

data class EventOutcome(val status: BillingEventStatus, val detail: String)

data class UserSync(
    val entitlement: Entitlement,
    val applied: Boolean,
    val detail: String,
)

/**
 * Applies a RevenueCat re-read onto `entitlement`. The webhook body only chooses which Firebase uids to ask about.
 * A row with source MANUAL is not overwritten; the dev route is how a local grant is set or cleared.
 */
@Component
class RevenueCatSync(
    private val users: AppUserRepository,
    private val entitlements: EntitlementRepository,
    private val client: RevenueCatClient,
    private val props: RevenueCatProperties,
    private val sandbox: RevenueCatSandboxPolicy,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    fun applyEvent(row: BillingEventRow): EventOutcome {
        val event = json.readTree(row.payload).path("event")
        if (!sandbox.accepts(text(event, "environment"))) {
            return EventOutcome(BillingEventStatus.IGNORED, SANDBOX_DISABLED)
        }
        val targets = targetIds(event)
        if (targets.isEmpty()) return EventOutcome(BillingEventStatus.IGNORED, NO_APP_USER_ID)
        val named = targets.filterNot { isRevenueCatAnonymous(it) }
        if (named.isEmpty()) return EventOutcome(BillingEventStatus.IGNORED, ANONYMOUS_APP_USER_ID)

        val store = RevenueCatPlans.storeOf(text(event, "store"))
        val environment = RevenueCatPlans.environmentOf(text(event, "environment"))
        var applied = 0
        var manual = 0
        var unknown = 0
        for (appUserId in named) {
            if (appUserId.length > MAX_APP_USER_ID) {
                unknown++
                continue
            }
            val user = users.findActiveByFirebaseUid(appUserId)
            if (user == null) {
                unknown++
                continue
            }
            val written = write(user, appUserId, store, environment)
            if (written) applied++ else manual++
        }
        if (applied == 0 && manual == 0) return EventOutcome(BillingEventStatus.IGNORED, UNKNOWN_APP_USER_ID)
        val detail = buildList {
            if (applied > 0) add(APPLIED)
            if (manual > 0) add(MANUAL_ENTITLEMENT)
            if (unknown > 0) add(UNKNOWN_APP_USER_ID)
        }.joinToString(";")
        return EventOutcome(BillingEventStatus.PROCESSED, detail)
    }

    /** Synchronous re-check for the signed-in user. Throws [RevenueCatException] when REST fails. */
    fun syncUser(user: AppUser): UserSync {
        val appUserId = user.firebaseUid?.takeIf { it.isNotBlank() }
            ?: error("User has no Firebase uid")
        val written = write(user, appUserId, store = null, environment = null)
        val current = entitlements.find(user.id) ?: error("entitlement row missing after sync")
        return UserSync(
            entitlement = current,
            applied = written,
            detail = if (written) APPLIED else MANUAL_ENTITLEMENT,
        )
    }

    /** True when a REVENUECAT row was written. False when a MANUAL row blocked it. */
    private fun write(user: AppUser, appUserId: String, store: String?, environment: String?): Boolean {
        val decision = RevenueCatPlans.decide(client.activeEntitlements(appUserId), props.proEntitlementId, clock.instant())
        val stored = entitlements.upsertRevenueCat(
            RevenueCatEntitlement(
                userId = user.id,
                plan = decision.plan,
                status = decision.status,
                store = store,
                environment = environment,
                expiresAt = decision.expiresAt,
                rcCustomerId = appUserId,
            ),
        )
        return stored != null
    }

    companion object {
        const val APPLIED = "APPLIED"
        const val MANUAL_ENTITLEMENT = "MANUAL_ENTITLEMENT"
        const val SANDBOX_DISABLED = "SANDBOX_DISABLED"
        const val ANONYMOUS_APP_USER_ID = "ANONYMOUS_APP_USER_ID"
        const val UNKNOWN_APP_USER_ID = "UNKNOWN_APP_USER_ID"
        const val NO_APP_USER_ID = "NO_APP_USER_ID"
        private const val MAX_APP_USER_ID = 1500

        /**
         * Purchase-like events sync `app_user_id`. TRANSFER syncs every id in `transferred_from` and `transferred_to`
         * plus `app_user_id` when RevenueCat sends one. Aliases are kept in the payload and are not extra targets.
         */
        fun targetIds(event: JsonNode): List<String> {
            val ids = LinkedHashSet<String>()
            if (event.path("type").asString() == "TRANSFER") {
                addAll(ids, event.path("transferred_from"))
                addAll(ids, event.path("transferred_to"))
            }
            val appUserId = text(event, "app_user_id")
            if (appUserId != null) ids += appUserId
            return ids.toList()
        }

        fun storedAppUserId(event: JsonNode): String? {
            if (event.path("type").asString() == "TRANSFER") {
                val to = event.path("transferred_to")
                if (to.isArray) {
                    for (child in to) {
                        val value = child.asString("").trim()
                        if (value.isNotEmpty()) return value.take(MAX_APP_USER_ID)
                    }
                }
            }
            return text(event, "app_user_id")?.take(MAX_APP_USER_ID)
        }

        private fun addAll(into: MutableSet<String>, node: JsonNode) {
            if (!node.isArray) return
            for (child in node) {
                val value = child.asString("").trim()
                if (value.isNotEmpty()) into += value
            }
        }

        private fun text(node: JsonNode, field: String): String? {
            val value = node.path(field)
            if (!value.isString) return null
            return value.asString().trim().ifEmpty { null }
        }
    }
}

/**
 * Mirrors [RevenueCatProperties.acceptSandbox] at startup. Tests flip [acceptSandbox] in one Spring context.
 * There is no HTTP switch.
 */
@Component
class RevenueCatSandboxPolicy(props: RevenueCatProperties) {
    val configured: Boolean = props.acceptSandbox

    @Volatile
    var acceptSandbox: Boolean = props.acceptSandbox

    fun accepts(environment: String?): Boolean {
        if (!environment.equals("SANDBOX", ignoreCase = true)) return true
        return acceptSandbox
    }
}
