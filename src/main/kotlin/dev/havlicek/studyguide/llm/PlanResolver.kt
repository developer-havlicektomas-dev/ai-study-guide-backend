package dev.havlicek.studyguide.llm

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.auth.DevUserProperties
import jakarta.servlet.http.HttpServletRequest
import org.springframework.stereotype.Component

/**
 * Every user is [Plan.FREE] until Phase 11. For local checks of the PRO row, set
 * `studyguide.dev.plan-override-enabled=true` and send `X-Plan: PRO` (or a plan on the dev ping body).
 */
@Component
class PlanResolver(private val dev: DevUserProperties) {
    fun resolve(request: HttpServletRequest?, requested: Plan? = null): Plan {
        if (!dev.planOverrideEnabled) return Plan.FREE
        if (requested != null) return requested
        val header = request?.getHeader(HEADER)?.trim()?.takeIf { it.isNotEmpty() } ?: return Plan.FREE
        return runCatching { Plan.valueOf(header.uppercase()) }.getOrElse {
            throw ApiException(ErrorCode.INVALID_REQUEST, "$HEADER must be FREE or PRO")
        }
    }

    companion object {
        const val HEADER = "X-Plan"
    }
}
