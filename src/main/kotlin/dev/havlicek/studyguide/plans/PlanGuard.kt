package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ApiMessages
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.privacy.OpsMetrics
import dev.havlicek.studyguide.llm.PlanResolver
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A daily slot that was taken. [release] gives it back. Safe to call twice.
 * [writeOn] records the day and the amount on a job payload so a later failure can refund the same day.
 */
class QuotaTicket(
    val plan: Plan,
    val counter: QuotaCounter,
    val day: LocalDate,
    val used: Int,
    val limit: Int,
    val amount: Int,
    val resetsAt: Instant,
    private val onRelease: () -> Unit,
) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }

    /** [amount] defaults to the whole ticket. A multi-file upload stamps each job with its own page count. */
    fun writeOn(payload: ObjectNode, amount: Int = this.amount) {
        val quota = payload.putObject("quota")
        quota.put("counter", counter.name)
        quota.put("day", day.toString())
        quota.put("amount", amount)
    }
}

/**
 * Plan checks that run before any model call or job is enqueued.
 * Order: feature (402) → monthly cap and the other spend guards (429/503) → daily take (429).
 * The plan argument is the one [PlanResolver] just read for this request. It is not cached here.
 */
@Component
class PlanGuard(
    private val catalog: PlanCatalog,
    private val resolver: PlanResolver,
    private val quotas: QuotaStore,
    private val spend: LlmGuard,
    private val users: AppUserRepository,
    private val clock: Clock,
    private val metrics: OpsMetrics,
) {
    fun resolve(userId: UUID, request: HttpServletRequest?, requested: Plan? = null): Plan =
        resolver.resolve(userId, request, requested)

    /** Missing feature → 402. Does not touch the quota or the ledger. */
    fun checkFeatures(userId: UUID, request: HttpServletRequest?, plan: Plan, features: Set<PlanFeature>) {
        val missing = features.firstOrNull { !catalog.limits(plan).allows(it) } ?: return
        val (header, preferred) = language(userId, request)
        throw ApiException(
            ErrorCode.PLAN_FEATURE_LOCKED,
            ApiMessages.of(
                "PLAN_FEATURE_LOCKED",
                header,
                preferred,
                mapOf("plan" to plan.name, "feature" to missing.name),
            ),
            mapOf("plan" to plan.name, "feature" to missing.name),
        )
    }

    /**
     * Per-upload page cap. Over this plan but inside a higher one is 402.
     * Over every plan is 422 [ErrorCode.TOO_MANY_PAGES], the same code Phase 4 used.
     */
    fun checkPages(userId: UUID, request: HttpServletRequest?, plan: Plan, pages: Int) {
        val limit = catalog.limits(plan).maxPagesPerUpload
        val ceiling = catalog.ceilingPages()
        when (pageAllowance(pages, limit, ceiling)) {
            PageAllowance.ALLOW -> Unit
            PageAllowance.ABSOLUTE -> throw ApiException(
                ErrorCode.TOO_MANY_PAGES,
                "This upload has $pages pages; the limit is $ceiling",
                mapOf("pageCount" to pages, "maxPages" to ceiling),
            )
            PageAllowance.UPGRADE -> {
                val (header, preferred) = language(userId, request)
                throw ApiException(
                    ErrorCode.PLAN_FEATURE_LOCKED,
                    ApiMessages.of(
                        "PLAN_PAGE_LIMIT",
                        header,
                        preferred,
                        mapOf("plan" to plan.name, "limit" to limit.toString(), "requested" to pages.toString()),
                    ),
                    mapOf("plan" to plan.name, "feature" to "PAGES", "limit" to limit, "requested" to pages),
                )
            }
        }
    }

    /**
     * Feature, then the spend guard (monthly cap included), then the daily take.
     * The caller refunds the ticket when the model call or the enqueue fails.
     */
    fun open(
        userId: UUID,
        request: HttpServletRequest?,
        plan: Plan,
        features: Set<PlanFeature>,
        counter: QuotaCounter,
        amount: Int,
    ): QuotaTicket {
        checkFeatures(userId, request, plan, features)
        ensureSpend(userId, request, plan)
        return take(userId, request, plan, counter, amount)
    }

    /** Kill switch, global cap, monthly cap, dev budget. No daily slot is taken. */
    fun ensureSpend(userId: UUID, request: HttpServletRequest?, plan: Plan) {
        val (header, preferred) = language(userId, request)
        spend.check(userId, plan, header, preferred)
    }

    fun take(userId: UUID, request: HttpServletRequest?, plan: Plan, counter: QuotaCounter, amount: Int): QuotaTicket {
        val limit = catalog.limits(plan).daily(counter)
        val day = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val taken = quotas.tryConsume(userId, day, counter, amount, limit)
        val resetsAt = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        if (taken == null) {
            val used = quotas.used(userId, day, counter)
            throw quotaExceeded(userId, request, plan, counter, used, limit, resetsAt)
        }
        return QuotaTicket(plan, counter, day, taken, limit, amount, resetsAt) {
            quotas.refund(userId, day, counter, amount)
        }
    }

    fun quotaView(userId: UUID, plan: Plan, day: LocalDate): List<QuotaView> {
        val limits = catalog.limits(plan)
        val used = quotas.usedToday(userId, day)
        val resetsAt = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        return QuotaCounter.entries.map { counter ->
            val count = used[counter] ?: 0
            val limit = limits.daily(counter)
            QuotaView(counter.name, count, limit, (limit - count).coerceAtLeast(0), resetsAt)
        }
    }

    private fun quotaExceeded(
        userId: UUID,
        request: HttpServletRequest?,
        plan: Plan,
        counter: QuotaCounter,
        used: Int,
        limit: Int,
        resetsAt: Instant,
    ): ApiException {
        val (header, preferred) = language(userId, request)
        val retryAfter = Duration.between(clock.instant(), resetsAt).seconds.coerceAtLeast(1)
        metrics.recordQuotaRejection(counter.name, plan.name)
        return ApiException(
            ErrorCode.QUOTA_EXCEEDED,
            ApiMessages.of(
                "QUOTA_EXCEEDED",
                header,
                preferred,
                mapOf(
                    "plan" to plan.name,
                    "counter" to counter.name,
                    "used" to used.toString(),
                    "limit" to limit.toString(),
                    "resetAt" to resetsAt.toString(),
                ),
            ),
            mapOf(
                "plan" to plan.name,
                "counter" to counter.name,
                "limit" to limit,
                "used" to used,
                "resetAt" to resetsAt,
            ),
            mapOf(HttpHeaders.RETRY_AFTER to retryAfter.toString()),
        )
    }

    private fun language(userId: UUID, request: HttpServletRequest?): Pair<String?, String?> {
        val header = request?.getHeader(HttpHeaders.ACCEPT_LANGUAGE)
        val preferred = users.findActive(userId)?.preferredLanguage
        return header to preferred
    }
}

data class QuotaView(
    val counter: String,
    val used: Int,
    val limit: Int,
    val remaining: Int,
    val resetsAt: Instant,
)
