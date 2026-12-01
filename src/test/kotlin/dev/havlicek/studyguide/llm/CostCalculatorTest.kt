package dev.havlicek.studyguide.llm

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CostCalculatorTest {
    private val costs = CostCalculator(LlmProperties())

    @Test
    fun `fresh tokens use the input price and cached tokens use the cached price`() {
        // luna: 0.10 / 0.01 / 0.50 per 1M. 800 fresh + 200 cached + 50 output.
        // 800*0.10 + 200*0.01 + 50*0.50 = 80 + 2 + 25 = 107 → 0.000107
        assertEquals(BigDecimal("0.000107"), costs.costUsd(LlmDefaults.LUNA, 1000, 200, 50))
    }

    @Test
    fun `cached tokens above the input count are clamped so the fresh count cannot go negative`() {
        assertEquals(costs.costUsd(LlmDefaults.LUNA, 100, 100, 0), costs.costUsd(LlmDefaults.LUNA, 100, 500, 0))
    }

    @Test
    fun `reasoning tokens are not priced on top of output tokens`() {
        val outputOnly = costs.costUsd(LlmDefaults.TERRA, 0, 0, 100)
        assertEquals(BigDecimal("0.000500"), outputOnly)
    }

    @Test
    fun `the long-context factor applies only strictly above the threshold`() {
        val plain = CostCalculator(LlmProperties())
        val factored = CostCalculator(LlmProperties(longContextPriceFactor = BigDecimal("2")))
        val at = plain.costUsd(LlmDefaults.LUNA, 272_000, 0, 0)
        val justOver = plain.costUsd(LlmDefaults.LUNA, 272_001, 0, 0)
        assertEquals(at, factored.costUsd(LlmDefaults.LUNA, 272_000, 0, 0))
        assertEquals(justOver.multiply(BigDecimal("2")).setScale(6), factored.costUsd(LlmDefaults.LUNA, 272_001, 0, 0))
    }

    @Test
    fun `a long prompt with cached tokens is multiplied as a whole and a factor of 1 changes nothing`() {
        val factored = CostCalculator(LlmProperties(longContextPriceFactor = BigDecimal("2")))
        val plain = CostCalculator(LlmProperties())
        // 299_000 fresh * 0.10 + 1_000 cached * 0.01 + 10 output * 0.50 = 29915; ×2 / 1e6 = 0.059830
        assertEquals(BigDecimal("0.059830"), factored.costUsd(LlmDefaults.LUNA, 300_000, 1_000, 10))
        assertEquals(BigDecimal("0.029915"), plain.costUsd(LlmDefaults.LUNA, 300_000, 1_000, 10))
    }

    @Test
    fun `an unknown model records a zero cost`() {
        val cost = costs.costUsd("not-a-model", 1_000_000, 0, 1_000_000)
        assertEquals(0, cost.compareTo(BigDecimal.ZERO))
        assertEquals(6, cost.scale())
    }

    @Test
    fun `the default long-context factor is 1`() {
        assertEquals(0, BigDecimal.ONE.compareTo(LlmProperties().longContextPriceFactor))
        assertEquals(LlmDefaults.LONG_CONTEXT_TOKENS, LlmProperties().longContextInputLimit)
        assertTrue(costs.priceOf(LlmDefaults.TERRA)!!.inputPerMillion.compareTo(BigDecimal("1.00")) == 0)
        assertTrue(costs.priceOf(LlmDefaults.EMBEDDING)!!.outputPerMillion.compareTo(BigDecimal.ZERO) == 0)
    }
}
