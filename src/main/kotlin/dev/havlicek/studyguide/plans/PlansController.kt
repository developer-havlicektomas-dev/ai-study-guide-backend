package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.Plan
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class PlanCatalogueEntry(
    val plan: Plan,
    val model: String,
    val dailyGenerations: Int,
    val dailyAsks: Int,
    val dailyGrades: Int,
    val dailyPages: Int,
    val maxPagesPerUpload: Int,
    val monthlyCapUsd: BigDecimal,
    val features: List<String>,
)

data class PlansResponse(val plans: List<PlanCatalogueEntry>)

/** Public catalogue. No API key: the prices and feature flags are not private. */
@RestController
@RequestMapping("/api/v1")
class PlansController(private val catalog: PlanCatalog) {
    @GetMapping("/plans")
    fun plans(): PlansResponse = PlansResponse(
        catalog.entries().map { (plan, limits) ->
            PlanCatalogueEntry(
                plan = plan,
                model = catalog.model(plan),
                dailyGenerations = limits.dailyGenerations,
                dailyAsks = limits.dailyAsks,
                dailyGrades = limits.dailyGrades,
                dailyPages = limits.dailyPages,
                maxPagesPerUpload = limits.maxPagesPerUpload,
                monthlyCapUsd = limits.monthlyUsd.setScale(2, RoundingMode.HALF_UP),
                features = limits.featureSet().map { it.name }.sorted(),
            )
        }
    )
}

data class PutEntitlementRequest(
    val plan: Plan? = null,
    val status: String? = null,
    val expiresAt: Instant? = null,
)

data class EntitlementResponse(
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
)

/**
 * Writes a MANUAL entitlement. The bean exists only when `studyguide.dev.entitlements-enabled=true`.
 * Any authenticated caller may set any existing user; leave the flag off outside local testing.
 */
@RestController
@RequestMapping("/api/v1/dev/entitlements")
@ConditionalOnProperty(prefix = "studyguide.dev", name = ["entitlements-enabled"], havingValue = "true")
class DevEntitlementController(
    private val users: AppUserRepository,
    private val entitlements: EntitlementRepository,
    private val clock: Clock,
) {
    @PutMapping("/{userId}")
    fun put(
        @Suppress("UNUSED_PARAMETER") caller: CurrentCaller,
        @PathVariable userId: UUID,
        @RequestBody body: PutEntitlementRequest,
    ): EntitlementResponse {
        if (users.findActive(userId) == null) throw ApiException(ErrorCode.NOT_FOUND, "User not found")
        val plan = body.plan ?: throw ApiException(ErrorCode.INVALID_REQUEST, "plan must be FREE or PRO")
        val status = parseStatus(body.status)
        val stored = entitlements.upsertManual(ManualEntitlement(userId, plan, status, body.expiresAt))
        return stored.toResponse(clock.instant())
    }

    private fun parseStatus(raw: String?): EntitlementStatus {
        val name = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return EntitlementStatus.ACTIVE
        return runCatching { EntitlementStatus.valueOf(name.uppercase()) }.getOrElse {
            throw ApiException(ErrorCode.INVALID_REQUEST, "status must be ACTIVE or INACTIVE")
        }
    }
}

private fun Entitlement.toResponse(now: Instant) = EntitlementResponse(
    userId, plan, source, status, store, environment, expiresAt, rcCustomerId, updatedAt, effectivePlan(now),
)
