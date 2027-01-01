package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.jobs.JobPermanentException
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.springframework.stereotype.Component
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Renders one PDF page to a PNG in memory. Nothing is written to disk. Each call opens its own
 * document because PDFBox is not safe to share across the OCR pool.
 */
@Component
class PdfPageRenderer(
    private val ocr: OcrProperties,
    private val uploads: UploadProperties,
) {
    fun render(path: Path, pageNo: Int): ByteArray {
        if (pageNo < 1) throw JobPermanentException("PDF page $pageNo is out of range", "INVALID_REQUEST")
        try {
            Loader.loadPDF(path.toFile()).use { doc ->
                if (doc.isEncrypted) throw ApiException(ErrorCode.INVALID_REQUEST, "Encrypted PDFs are not supported")
                if (pageNo > doc.numberOfPages) {
                    throw JobPermanentException("PDF page $pageNo is out of range", "INVALID_REQUEST")
                }
                val bitmap = PDFRenderer(doc).renderImageWithDPI(pageNo - 1, ocr.renderDpi, ImageType.RGB)
                val scaled = scaleLongEdge(bitmap, uploads.imageLongEdge)
                val out = ByteArrayOutputStream()
                if (!ImageIO.write(scaled, "png", out)) {
                    throw JobPermanentException("Could not encode the PDF page", "INVALID_REQUEST")
                }
                return out.toByteArray()
            }
        } catch (e: JobPermanentException) {
            throw e
        } catch (e: ApiException) {
            throw JobPermanentException(e.message ?: "Could not read the PDF", e.code.name)
        } catch (_: InvalidPasswordException) {
            throw JobPermanentException("Encrypted PDFs are not supported", "INVALID_REQUEST")
        } catch (_: IOException) {
            throw JobPermanentException("Could not read the PDF", "INVALID_REQUEST")
        }
    }
}

/** Long edge at most [longEdge]. A page that is already smaller is returned as-is. */
internal fun scaleLongEdge(image: BufferedImage, longEdge: Int): BufferedImage {
    val longest = max(image.width, image.height)
    if (longest <= longEdge) return image
    val factor = longEdge.toDouble() / longest
    val width = max(1, (image.width * factor).roundToInt())
    val height = max(1, (image.height * factor).roundToInt())
    val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val graphics = out.createGraphics()
    try {
        graphics.drawImage(image, 0, 0, width, height, null)
    } finally {
        graphics.dispose()
    }
    return out
}
