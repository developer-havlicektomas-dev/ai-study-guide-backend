package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.llm.LlmDefaults
import dev.havlicek.studyguide.llm.Plan
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlanRulesTest {
    @Test
    fun `kotlin defaults match the published free and pro catalogues`() {
        val free = PlanLimits.free()
        val pro = PlanLimits.pro()
        assertEquals(3, free.dailyGenerations)
        assertEquals(20, free.dailyAsks)
        assertEquals(20, free.dailyGrades)
        assertEquals(20, free.dailyPages)
        assertEquals(10, free.maxPagesPerUpload)
        assertEquals(0, BigDecimal("0.50").compareTo(free.monthlyUsd))
        assertTrue(free.allows(PlanFeature.FLASHCARDS))
        assertTrue(free.allows(PlanFeature.TEST))
        assertTrue(free.allows(PlanFeature.QA))
        assertFalse(free.allows(PlanFeature.HARD))

        assertEquals(50, pro.dailyGenerations)
        assertEquals(200, pro.dailyAsks)
        assertEquals(200, pro.dailyGrades)
        assertEquals(300, pro.dailyPages)
        assertEquals(50, pro.maxPagesPerUpload)
        assertEquals(0, BigDecimal("15").compareTo(pro.monthlyUsd))
        assertTrue(PlanFeature.entries.all { pro.allows(it) })
    }

    @Test
    fun `pages over this plan but under the ceiling are an upgrade, and over both plans stay absolute`() {
        assertEquals(PageAllowance.ALLOW, pageAllowance(10, planLimit = 10, ceiling = 50))
        assertEquals(PageAllowance.UPGRADE, pageAllowance(21, planLimit = 10, ceiling = 50))
        assertEquals(PageAllowance.ABSOLUTE, pageAllowance(51, planLimit = 10, ceiling = 50))
        assertEquals(PageAllowance.ALLOW, pageAllowance(50, planLimit = 50, ceiling = 50))
    }

    @Test
    fun `the catalogue routes free to luna and pro to terra`() {
        val catalog = PlanCatalog(PlanProperties())
        assertEquals(LlmDefaults.LUNA, catalog.model(Plan.FREE))
        assertEquals(LlmDefaults.TERRA, catalog.model(Plan.PRO))
        assertEquals(50, catalog.ceilingPages())
    }
}
