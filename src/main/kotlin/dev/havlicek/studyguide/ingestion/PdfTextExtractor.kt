package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.intake.Extraction
import dev.havlicek.studyguide.intake.PageInsert
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Path

/**
 * Digital PDF text, one page at a time, with PDFBox. No model call.
 * A page whose stripped text is blank is stored with [Extraction.TEXT_LAYER] and unreadable code
 * `NO_TEXT_LAYER` so Phase 5 knows that page still needs OCR. The page string is not logged.
 */
@Component
class PdfTextExtractor {
    fun pageCount(path: Path): Int = open(path).use { it.numberOfPages }

    fun extract(path: Path, onPage: (pageNo: Int, pageCount: Int) -> Unit): List<PageInsert> = open(path).use { doc ->
        val total = doc.numberOfPages
        if (total < 1) throw ApiException(ErrorCode.INVALID_REQUEST, "PDF has no pages")
        val stripper = PDFTextStripper()
        (1..total).map { pageNo ->
            onPage(pageNo, total)
            stripper.startPage = pageNo
            stripper.endPage = pageNo
            val text = stripper.getText(doc).trim()
            PageInsert(
                pageNo = pageNo,
                text = text,
                extraction = Extraction.TEXT_LAYER,
                unreadableCode = if (text.isBlank()) "NO_TEXT_LAYER" else null,
            )
        }
    }

    private fun open(path: Path): PDDocument {
        try {
            val doc = Loader.loadPDF(path.toFile())
            if (doc.isEncrypted) {
                doc.close()
                throw ApiException(ErrorCode.INVALID_REQUEST, "Encrypted PDFs are not supported")
            }
            return doc
        } catch (e: ApiException) {
            throw e
        } catch (_: InvalidPasswordException) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "Encrypted PDFs are not supported")
        } catch (_: IOException) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "Could not read the PDF")
        }
    }
}
