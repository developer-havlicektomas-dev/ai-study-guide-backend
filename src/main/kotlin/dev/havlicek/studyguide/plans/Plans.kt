package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.Plan
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** A capability a plan can turn off. Explanation, quiz and OCR stay available on every plan. */
enum class PlanFeature {
    FLASHCARDS,
    TEST,
    HARD,
    QA,
}

/** One bucket in `usage_daily`. Days are UTC. */
enum class QuotaCounter {
    GENERATION,
    ASK,
    GRADE,
    PAGES,
}

/**
 * What one plan may do. Numbers come from `studyguide.plans.free` / `studyguide.plans.pro`
 * so a pricing change does not need a code change.
 */
data class PlanLimits(
    val dailyGenerations: Int = 3,
    val dailyAsks: Int = 20,
    val dailyGrades: Int = 20,
    val dailyPages: Int = 20,
    val maxPagesPerUpload: Int = 10,
    val monthlyUsd: BigDecimal = BigDecimal("0.50"),
    val features: List<String> = listOf(
        PlanFeature.FLASHCARDS.name,
        PlanFeature.TEST.name,
        PlanFeature.QA.name,
    ),
) {
    fun featureSet(): Set<PlanFeature> = features.map { PlanFeature.valueOf(it.trim().uppercase()) }.toSet()

    fun allows(feature: PlanFeature): Boolean = feature in featureSet()

    fun daily(counter: QuotaCounter): Int = when (counter) {
        QuotaCounter.GENERATION -> dailyGenerations
        QuotaCounter.ASK -> dailyAsks
        QuotaCounter.GRADE -> dailyGrades
        QuotaCounter.PAGES -> dailyPages
    }

    init {
        require(dailyGenerations in 0..100_000) { "daily-generations must be 0..100000" }
        require(dailyAsks in 0..100_000) { "daily-asks must be 0..100000" }
        require(dailyGrades in 0..100_000) { "daily-grades must be 0..100000" }
        require(dailyPages in 0..100_000) { "daily-pages must be 0..100000" }
        require(maxPagesPerUpload in 1..5_000) { "max-pages-per-upload must be 1..5000" }
        require(monthlyUsd.signum() >= 0) { "monthly-usd must be >= 0" }
        featureSet()
    }

    companion object {
        fun free(): PlanLimits = PlanLimits()

        fun pro(): PlanLimits = PlanLimits(
            dailyGenerations = 50,
            dailyAsks = 200,
            dailyGrades = 200,
            dailyPages = 300,
            maxPagesPerUpload = 50,
            monthlyUsd = BigDecimal("15"),
            features = PlanFeature.entries.map { it.name },
        )
    }
}

/** `studyguide.plans.*`. None of these values are secrets. */
@ConfigurationProperties("studyguide.plans")
data class PlanProperties(
    val free: PlanLimits = PlanLimits.free(),
    val pro: PlanLimits = PlanLimits.pro(),
)

@Component
class PlanCatalog(private val props: PlanProperties) {
    fun limits(plan: Plan): PlanLimits = if (plan == Plan.PRO) props.pro else props.free

    fun ceilingPages(): Int = maxOf(props.free.maxPagesPerUpload, props.pro.maxPagesPerUpload)

    fun model(plan: Plan): String = if (plan == Plan.PRO) LlmDefaults.TERRA else LlmDefaults.LUNA

    fun entries(): List<Pair<Plan, PlanLimits>> = listOf(Plan.FREE to props.free, Plan.PRO to props.pro)
}

/** How an upload's page count compares with this plan and with the best plan. */
enum class PageAllowance {
    /** Inside this plan's per-upload cap. */
    ALLOW,
    /** Over this plan, inside a higher plan. Upgrade fixes it (402). */
    UPGRADE,
    /** Over every plan. Upgrade does not fix it (422). */
    ABSOLUTE,
}

fun pageAllowance(pages: Int, planLimit: Int, ceiling: Int): PageAllowance = when {
    pages <= planLimit -> PageAllowance.ALLOW
    pages > ceiling -> PageAllowance.ABSOLUTE
    else -> PageAllowance.UPGRADE
}
