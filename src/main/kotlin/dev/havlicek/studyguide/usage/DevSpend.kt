package dev.havlicek.studyguide.usage

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.DriverManager

/**
 * `./gradlew devSpend` — prints DEV+EVAL spend against the budget. Reads the database from the environment
 * (`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`) and the ceilings from `LLM_DEV_BUDGET_USD` (default 10) and
 * `LLM_DEV_REFUSE_AT_USD` (default 8), the same numbers [dev.havlicek.studyguide.llm.LlmGuard] enforces.
 * Exit 0 when the query ran; a STOP line means the guard would refuse the next call. Exit 1 when the database
 * cannot be reached.
 */
object DevSpend {
    @JvmStatic
    fun main(args: Array<String>) {
        val url = env("DB_URL") ?: "jdbc:postgresql://localhost:5432/ai_study_guide"
        val user = env("DB_USERNAME") ?: "ai_study_guide"
        val password = env("DB_PASSWORD") ?: ""
        if (password.isEmpty()) {
            System.err.println("DB_PASSWORD is not set")
            kotlin.system.exitProcess(1)
        }
        val budget = decimalEnv("LLM_DEV_BUDGET_USD", "10")
        val refuseAt = decimalEnv("LLM_DEV_REFUSE_AT_USD", "8")
        try {
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.prepareStatement(
                    "SELECT COALESCE(SUM(cost_usd), 0) FROM llm_usage WHERE environment IN ('DEV', 'EVAL')"
                ).use { statement ->
                    statement.executeQuery().use { rs ->
                        rs.next()
                        val spent = rs.getBigDecimal(1).setScale(6, RoundingMode.HALF_UP)
                        val status = if (spent >= refuseAt) "STOP" else "open"
                        println("DEV+EVAL spend: $spent USD")
                        println("budget:         ${budget.setScale(6, RoundingMode.HALF_UP)} USD")
                        println("refuse at:      ${refuseAt.setScale(6, RoundingMode.HALF_UP)} USD")
                        println("status:         $status")
                    }
                }
            }
        } catch (e: Exception) {
            System.err.println("devSpend could not read llm_usage (${e.javaClass.simpleName})")
            kotlin.system.exitProcess(1)
        }
    }

    private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

    private fun decimalEnv(name: String, default: String): BigDecimal =
        env(name)?.let { runCatching { BigDecimal(it) }.getOrNull() } ?: BigDecimal(default)
}
