package dev.havlicek.studyguide.llm

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.DevUserProperties
import dev.havlicek.studyguide.plans.EntitlementRepository
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

/**
 * The caller's plan for this request. Reads `entitlement` every time, so a downgrade applies on the
 * next call. With `studyguide.dev.plan-override-enabled=true`, `X-Plan` (or an explicit [requested] plan
 * on the dev ping) replaces that row for this request only.
 */
@Component
class PlanResolver(
    private val dev: DevUserProperties,
    private val entitlements: EntitlementRepository,
    private val clock: Clock,
) {
    fun resolve(userId: UUID, request: HttpServletRequest?, requested: Plan? = null): Plan {
        if (dev.planOverrideEnabled) {
            if (requested != null) return requested
            val header = request?.getHeader(HEADER)?.trim()?.takeIf { it.isNotEmpty() }
            if (header != null) {
                return runCatching { Plan.valueOf(header.uppercase()) }.getOrElse {
                    throw ApiException(ErrorCode.INVALID_REQUEST, "$HEADER must be FREE or PRO")
                }
            }
        }
        return entitlements.effectivePlan(userId, clock.instant())
    }

    companion object {
        const val HEADER = "X-Plan"
    }
}
