package dev.havlicek.studyguide.ingestion

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PastedTextPagerTest {
    @Test
    fun `a form feed starts a new page and a blank paste is empty`() {
        assertEquals(listOf("one", "two"), PastedTextPager.split("one\u000Ctwo", 3000))
        assertEquals(listOf("one", "two"), PastedTextPager.split("one\u000C\u000Ctwo", 3000))
        assertEquals(emptyList(), PastedTextPager.split("  \n\t", 3000))
        assertEquals(listOf("Příliš"), PastedTextPager.split("Příliš", 3000))
    }

    @Test
    fun `a long paste breaks on the paragraph boundary near 3000 characters`() {
        val first = "a".repeat(2800)
        val second = "b".repeat(2800)
        val pages = PastedTextPager.split("$first\n\n$second", 3000)
        assertEquals(listOf(first, second), pages)
    }

    @Test
    fun `a single long word is cut at the character limit`() {
        val pages = PastedTextPager.chunk("x".repeat(25), 10)
        assertEquals(listOf("x".repeat(10), "x".repeat(10), "x".repeat(5)), pages)
        assertTrue(pages.all { it.length <= 10 })
    }
}
