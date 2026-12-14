package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.intake.Extraction
import dev.havlicek.studyguide.intake.TestFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PdfTextExtractorTest {
    @TempDir
    lateinit var temp: Path

    private val extractor = PdfTextExtractor()

    @Test
    fun `each page's text layer is returned and a blank page is marked for later ocr`() {
        val path = temp.resolve("notes.pdf")
        path.writeBytes(TestFiles.pdf("Alpha page", null, "Gamma page"))
        assertEquals(3, extractor.pageCount(path))
        val seen = mutableListOf<Int>()
        val pages = extractor.extract(path) { pageNo, _ -> seen += pageNo }
        assertEquals(listOf(1, 2, 3), seen)
        assertEquals("Alpha page", pages[0].text)
        assertEquals(Extraction.TEXT_LAYER, pages[0].extraction)
        assertNull(pages[0].unreadableCode)
        assertEquals("", pages[1].text)
        assertEquals("NO_TEXT_LAYER", pages[1].unreadableCode)
        assertEquals("Gamma page", pages[2].text)
    }
}
