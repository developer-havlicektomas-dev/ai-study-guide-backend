package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.intake.TestFiles
import dev.havlicek.studyguide.intake.UploadProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.writeBytes
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PdfPageRendererTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `a textless page is rendered at about 150 dpi and then scaled to the long edge in memory`() {
        val pdf = temp.resolve("scan.pdf")
        pdf.writeBytes(TestFiles.pdf(null))
        val full = PdfPageRenderer(OcrProperties(renderDpi = 150f), UploadProperties(imageLongEdge = 4000))
        val raw = ImageIO.read(full.render(pdf, 1).inputStream())
        // Letter is 612 x 792 pt, which is 1275 x 1650 at 150 dpi. PDFBox rounds the height to 1649.
        assertEquals(1275, raw.width)
        assertTrue(raw.height == 1649 || raw.height == 1650, "height ${raw.height}")

        val scaled = PdfPageRenderer(OcrProperties(renderDpi = 150f), UploadProperties())
        val image = ImageIO.read(scaled.render(pdf, 1).inputStream())
        assertEquals(1600, max(image.width, image.height))
        assertTrue(image.width < 1600)
        assertEquals(emptyList(), temp.toFile().list()?.filter { it != "scan.pdf" })
    }
}
