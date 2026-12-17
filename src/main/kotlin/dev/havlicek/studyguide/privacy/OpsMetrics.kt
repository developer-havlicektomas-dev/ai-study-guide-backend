package dev.havlicek.studyguide.privacy

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Duration

/**
 * Low-cardinality meters. Tags are job, model, plan, direction, type and outcome.
 * Note text, emails and raw user ids are not tags.
 */
@Component
class OpsMetrics(private val registry: MeterRegistry) {
    fun recordLlm(job: String, model: String, plan: String, inputTokens: Int, outputTokens: Int, costUsd: BigDecimal) {
        val tags = Tags.of("job", job, "model", model, "plan", plan)
        registry.counter("llm.tokens", tags.and("direction", "in")).increment(inputTokens.coerceAtLeast(0).toDouble())
        registry.counter("llm.tokens", tags.and("direction", "out")).increment(outputTokens.coerceAtLeast(0).toDouble())
        val cost = if (costUsd.signum() < 0) 0.0 else costUsd.toDouble()
        registry.counter("llm.cost.usd", tags).increment(cost)
    }

    fun recordJob(type: String, outcome: String, latencyMs: Long) {
        val tags = Tags.of("type", type, "outcome", outcome)
        registry.counter("job.outcome", tags).increment()
        registry.timer("job.latency", tags).record(Duration.ofMillis(latencyMs.coerceAtLeast(0)))
    }

    fun recordQuotaRejection(counter: String, plan: String) {
        registry.counter("quota.rejections", "counter", counter, "plan", plan).increment()
    }
}
