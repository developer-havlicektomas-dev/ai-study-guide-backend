package dev.havlicek.studyguide.usage

import dev.havlicek.studyguide.auth.CurrentCaller
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal

data class PingRequest(val job: LlmJob? = null, val plan: Plan? = null)

data class PingResponse(
    val job: LlmJob,
    val plan: Plan,
    val model: String,
    val effort: String?,
    val inputTokens: Int,
    val cachedTokens: Int,
    val outputTokens: Int,
    val reasoningTokens: Int,
    val costUsd: BigDecimal,
    val latencyMs: Int,
)

/**
 * Dev-only connectivity check. The bean (and the route) exist only when `studyguide.dev.llm-ping-enabled=true`.
 * The prompt is a fixed string, not caller content, and it is not logged.
 */
@RestController
@RequestMapping("/api/v1/dev/llm")
@ConditionalOnProperty(prefix = "studyguide.dev", name = ["llm-ping-enabled"], havingValue = "true")
class DevLlmPingController(
    private val gateway: LlmGateway,
    private val planGuard: PlanGuard,
) {
    @PostMapping("/ping")
    fun ping(caller: CurrentCaller, request: HttpServletRequest, @RequestBody(required = false) body: PingRequest?): PingResponse {
        val job = body?.job ?: LlmJob.GRADE
        val plan = planGuard.resolve(caller.userId, request, body?.plan)
        val counter = quotaCounter(job)
        val ticket = if (counter == null) {
            planGuard.ensureSpend(caller.userId, request, plan)
            null
        } else {
            planGuard.open(caller.userId, request, plan, emptySet(), counter, 1)
        }
        val result = try {
            gateway.complete(
                LlmRequest(
                    userId = caller.userId,
                    plan = plan,
                    job = job,
                    systemText = "You reply with exactly one word and nothing else.",
                    userText = PING_PROMPT,
                )
            )
        } catch (e: Exception) {
            ticket?.release()
            throw e
        }
        return PingResponse(
            job = job,
            plan = plan,
            model = result.model,
            effort = result.effort,
            inputTokens = result.usage.inputTokens,
            cachedTokens = result.usage.cachedTokens,
            outputTokens = result.usage.outputTokens,
            reasoningTokens = result.usage.reasoningTokens,
            costUsd = result.costUsd,
            latencyMs = result.latencyMs,
        )
    }

    /** OCR and embeddings are metered by pages or by the ask that triggered them, not by this ping. */
    private fun quotaCounter(job: LlmJob): QuotaCounter? = when (job) {
        LlmJob.ASK -> QuotaCounter.ASK
        LlmJob.GRADE -> QuotaCounter.GRADE
        LlmJob.GENERATE, LlmJob.EXPLAIN -> QuotaCounter.GENERATION
        LlmJob.OCR, LlmJob.EMBED -> null
    }

    companion object {
        const val PING_PROMPT = "Reply with the single word pong."
    }
}
