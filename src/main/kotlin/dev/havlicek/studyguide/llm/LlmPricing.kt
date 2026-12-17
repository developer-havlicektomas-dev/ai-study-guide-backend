package dev.havlicek.studyguide.llm

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration

/** Who is paying. [dev.havlicek.studyguide.llm.PlanResolver] reads `entitlement`; no active PRO row is FREE. */
enum class Plan { FREE, PRO }

/** What the model is being asked to do. The routing table is job × plan. */
enum class LlmJob { OCR, GENERATE, GRADE, ASK, EMBED, EXPLAIN }

/** Where this process books its calls. DEV and EVAL share one spend ceiling. */
enum class LlmEnvironment { DEV, EVAL, PROD }

/**
 * One resolved (job × plan) row: which model, how hard it thinks, how long the answer may be, how long we wait.
 * Embeddings have no reasoning effort and no output-token cap.
 */
data class ModelProfile(
    val model: String,
    val effort: String?,
    val maxOutputTokens: Int?,
    val timeout: Duration,
)

/** USD per 1M tokens. Embeddings only have an input price; the other two stay zero. */
data class ModelPrice(
    val inputPerMillion: BigDecimal,
    val cachedInputPerMillion: BigDecimal = BigDecimal.ZERO,
    val outputPerMillion: BigDecimal = BigDecimal.ZERO,
)

/**
 * Built-in routing and prices. `application.yml` overrides individual fields; anything it leaves out keeps these.
 * FREE chat jobs use gpt-6-luna, PRO chat jobs use gpt-6.1-terra, embeddings use text-embedding-3-small for both.
 */
object LlmDefaults {
    const val LUNA = "gpt-6-luna"
    const val TERRA = "gpt-6.1-terra"
    const val EMBEDDING = "text-embedding-3-small"
    const val LONG_CONTEXT_TOKENS = 272_000L

    val prices: Map<String, ModelPrice> = mapOf(
        TERRA to ModelPrice(BigDecimal("1.00"), BigDecimal("0.05"), BigDecimal("5.00")),
        LUNA to ModelPrice(BigDecimal("0.10"), BigDecimal("0.01"), BigDecimal("0.50")),
        EMBEDDING to ModelPrice(BigDecimal("0.02")),
    )

    fun profile(job: LlmJob, plan: Plan): ModelProfile {
        val model = when (job) {
            LlmJob.EMBED -> EMBEDDING
            else -> if (plan == Plan.PRO) TERRA else LUNA
        }
        return when (job) {
            LlmJob.OCR -> ModelProfile(model, "none", 4096, Duration.ofSeconds(120))
            LlmJob.GENERATE -> ModelProfile(model, "low", 8192, Duration.ofSeconds(180))
            LlmJob.GRADE -> ModelProfile(model, "none", 2048, Duration.ofSeconds(60))
            LlmJob.ASK -> ModelProfile(model, "low", 2048, Duration.ofSeconds(90))
            // Effort none so the first token is not held back by reasoning. The live check expects TTFT under 2s.
            LlmJob.EXPLAIN -> ModelProfile(model, "none", 1024, Duration.ofSeconds(90))
            LlmJob.EMBED -> ModelProfile(model, null, null, Duration.ofSeconds(30))
        }
    }
}

/** A partial row from `studyguide.llm.profiles.<JOB>.<PLAN>`. Null fields keep [LlmDefaults]. */
data class ProfileOverride(
    val model: String? = null,
    val effort: String? = null,
    val maxOutputTokens: Int? = null,
    val timeout: Duration? = null,
)

data class LlmCaps(
    /** All users together, UTC day. Default matches the learning project's global cap; override with the env var. */
    val globalDailyUsd: BigDecimal = BigDecimal("5"),
    val freeMonthlyUsd: BigDecimal = BigDecimal("0.50"),
    val proMonthlyUsd: BigDecimal = BigDecimal("15"),
    /** What `devSpend` prints as the ceiling. The guard refuses earlier, at [devRefuseAtUsd]. */
    val devBudgetUsd: BigDecimal = BigDecimal("10"),
    val devRefuseAtUsd: BigDecimal = BigDecimal("8"),
) {
    fun monthly(plan: Plan): BigDecimal = if (plan == Plan.PRO) proMonthlyUsd else freeMonthlyUsd
}

/**
 * `studyguide.llm.*`. Secrets stay in env vars (the safety-identifier salt). Prices and profiles have real defaults
 * because they are not secrets.
 */
@ConfigurationProperties("studyguide.llm")
data class LlmProperties(
    /** Kill switch. false → every gateway call is 503 LLM_DISABLED, before any cap is consulted. */
    val enabled: Boolean = true,
    val environment: LlmEnvironment = LlmEnvironment.DEV,
    /** HMAC-SHA256 key for `safety_identifier`. From `SAFETY_ID_SALT`, with `LLM_SAFETY_IDENTIFIER_SALT` as a fallback. Empty is allowed; the result is still not the raw id. */
    val safetyIdentifierSalt: String = "",
    /** Prompts with more input tokens than this are multiplied by [longContextPriceFactor]. */
    val longContextInputLimit: Long = LlmDefaults.LONG_CONTEXT_TOKENS,
    /**
     * Multiplier applied to the whole price when the prompt is longer than [longContextInputLimit].
     * 1.0 means "no change" — verify the real multiplier on the OpenAI pricing page before raising it.
     */
    val longContextPriceFactor: BigDecimal = BigDecimal.ONE,
    val caps: LlmCaps = LlmCaps(),
    val profiles: Map<LlmJob, Map<Plan, ProfileOverride>> = emptyMap(),
    val prices: Map<String, ModelPrice> = emptyMap(),
)

@Component
class ModelProfiles(private val props: LlmProperties) {
    fun resolve(job: LlmJob, plan: Plan): ModelProfile {
        val base = LlmDefaults.profile(job, plan)
        val override = props.profiles[job]?.get(plan)
        val profile = if (override == null) {
            base
        } else {
            val effort = if (job == LlmJob.EMBED) null else override.effort ?: base.effort
            val maxOutput = if (job == LlmJob.EMBED) null else override.maxOutputTokens ?: base.maxOutputTokens
            ModelProfile(
                model = override.model ?: base.model,
                effort = effort,
                maxOutputTokens = maxOutput,
                timeout = override.timeout ?: base.timeout,
            )
        }
        val pin = EvalModelPin.current()
        if (pin == null || job == LlmJob.EMBED) return profile
        return profile.copy(model = pin)
    }
}

/**
 * cost = ((input − cached) × input + cached × cachedInput + output × output) / 1_000_000,
 * then × [LlmProperties.longContextPriceFactor] when input tokens are strictly above the threshold.
 * Reasoning tokens are already inside output tokens and are not added again.
 * Unknown models price as zero (the call is still recorded) so a typo cannot invent a rate.
 */
@Component
class CostCalculator(private val props: LlmProperties) {
    fun priceOf(model: String): ModelPrice? = props.prices[model] ?: LlmDefaults.prices[model]

    fun costUsd(model: String, inputTokens: Int, cachedTokens: Int, outputTokens: Int): BigDecimal {
        val price = priceOf(model) ?: return BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_UP)
        val input = inputTokens.coerceAtLeast(0)
        val cached = cachedTokens.coerceIn(0, input)
        val output = outputTokens.coerceAtLeast(0)
        var raw = BigDecimal(input - cached).multiply(price.inputPerMillion)
            .add(BigDecimal(cached).multiply(price.cachedInputPerMillion))
            .add(BigDecimal(output).multiply(price.outputPerMillion))
        if (input > props.longContextInputLimit) raw = raw.multiply(props.longContextPriceFactor)
        return raw.divide(MILLION, SCALE, RoundingMode.HALF_UP)
    }

    private companion object {
        const val SCALE = 6
        val MILLION: BigDecimal = BigDecimal("1000000")
    }
}
