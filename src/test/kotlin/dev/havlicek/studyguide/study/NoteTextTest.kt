package dev.havlicek.studyguide.study

import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoteTextTest {
    @Test
    fun `chunks keep offsets and pack into windows`() {
        val text = "Alpha sentence is long enough to stand alone.\n\nBeta sentence is long enough to stand alone."
        val chunks = NoteChunker.chunk(text, 80)
        assertTrue(chunks.size >= 2)
        chunks.forEach { chunk ->
            assertEquals(text.substring(chunk.start, chunk.end), chunk.text)
            assertTrue(chunk.id.startsWith("C"))
        }
        val windows = NoteChunker.windows(chunks, 80)
        assertEquals(chunks.map { it.id }, windows.flatten().map { it.id })
        assertTrue(windows.size >= 2)
        assertTrue(windows.all { window -> window.sumOf { it.text.length } <= 80 || window.size == 1 })
    }

    @Test
    fun `a page chunk id is document page and chunk`() {
        val page = PageSource(UUID.randomUUID(), 1, 2, "Chloroplasts capture light and store it as sugar.", "Notes")
        val chunk = StudyMaterials.chunks(listOf(page), 1_200).single()
        assertEquals("D1-P2-C1", chunk.id)
        assertEquals(page.text, page.text.substring(chunk.start, chunk.end))
    }

    @Test
    fun `locator maps whitespace case quotes and czech diacritics back to the page`() {
        val spaced = "The  Chloroplast   captures light today."
        val spacedRange = QuoteLocator.locate(spaced, "the chloroplast captures light")
        assertNotNull(spacedRange)
        val slice = spaced.substring(spacedRange.first, spacedRange.last + 1)
        assertEquals("the chloroplast captures light", slice.lowercase().replace(Regex("\\s+"), " "))
        assertTrue(slice.contains("  "))

        val markdown = "Mitochondria produce ATP daily."
        val marked = QuoteLocator.locate(markdown, "**Mitochondria produce ATP**...")
        assertNotNull(marked)
        assertEquals("Mitochondria produce ATP", markdown.substring(marked.first, marked.last + 1))

        val czech = "Příliš žluťoučký kůň úpěl ďábelské ódy."
        val czechRange = QuoteLocator.locate(czech, "\u201EPŘÍLIŠ ŽLUŤOUČKÝ kůň\u201C")
        assertNotNull(czechRange)
        assertEquals("Příliš žluťoučký kůň", czech.substring(czechRange.first, czechRange.last + 1))

        assertNull(QuoteLocator.locate(markdown, "ATP"))
        assertNull(QuoteLocator.locate(markdown, "this sentence is not in the note"))
    }
}
