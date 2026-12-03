package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.intake.Extraction
import dev.havlicek.studyguide.intake.PageInsert
import dev.havlicek.studyguide.intake.SourceKind
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.intake.UploadStorage
import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobHandler
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID

/**
 * EXTRACT_DOCUMENT. PDF text and pasted text are stored as pages. The original file is deleted by
 * [OriginalDeletionHook] on the way out, including when this handler fails.
 *
 * Images stop here on purpose. Phase 4 normalizes them (EXIF, orientation, long edge) and then
 * refuses OCR. The refusal is permanent so the job is not retried, the document is FAILED with
 * `OCR_NOT_AVAILABLE`, and onFinally still deletes the temp file. Phase 5 replaces [ocrUnavailable].
 */
@Component
class ExtractDocumentHandler(
    private val documents: DocumentStore,
    private val storage: UploadStorage,
    private val pdfs: PdfTextExtractor,
    private val props: UploadProperties,
    private val json: JsonMapper,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override val types = setOf(JobType.EXTRACT_DOCUMENT)

    override fun handle(ctx: JobContext): JsonNode {
        val documentId = documentId(ctx)
        val maxPages = ctx.payload.path("maxPages").asInt(0)
        if (maxPages < 1) throw JobPermanentException("EXTRACT_DOCUMENT payload is missing maxPages")
        val document = documents.findAny(documentId) ?: throw JobPermanentException("Document not found", "NOT_FOUND")
        if (document.userId != ctx.userId || document.deletedAt != null) {
            throw JobPermanentException("Document not found", "NOT_FOUND")
        }
        if (!documents.markProcessing(documentId)) throw JobPermanentException("Document not found", "NOT_FOUND")
        if (ctx.isCancelled()) throw JobCancelledException()
        val path = storage.location(documentId).resolve(UploadStorage.FILE_NAME)
        if (!Files.isRegularFile(path)) throw JobPermanentException("Upload is no longer available", "UPLOAD_GONE")
        return when (document.sourceKind) {
            SourceKind.IMAGE -> ocrUnavailable(documentId)
            SourceKind.PDF -> store(ctx, documentId, maxPages, document.sizeBytes, extractPdf(ctx, path))
            SourceKind.TEXT -> store(ctx, documentId, maxPages, document.sizeBytes, extractText(ctx, path))
        }
    }

    /**
     * TODO Phase 5: OCR the normalized image at `storage.location(documentId)/original`
     * (EXIF already stripped, orientation applied, long edge about 1600px) and insert pages with
     * extraction OCR. Until that exists the image is not readable and the temp file is still deleted.
     */
    private fun ocrUnavailable(documentId: UUID): Nothing {
        documents.markFailed(documentId, OCR_NOT_AVAILABLE, "Image OCR arrives in Phase 5")
        throw JobPermanentException("Image OCR arrives in Phase 5", OCR_NOT_AVAILABLE)
    }

    private fun extractPdf(ctx: JobContext, path: java.nio.file.Path): List<PageInsert> = try {
        pdfs.extract(path) { pageNo, pageCount ->
            if (ctx.isCancelled()) throw JobCancelledException()
            ctx.progress(percent(pageNo, pageCount), "page $pageNo/$pageCount")
        }
    } catch (e: JobCancelledException) {
        throw e
    } catch (e: ApiException) {
        throw JobPermanentException(e.message ?: "Could not read the PDF", e.code.name)
    }

    private fun extractText(ctx: JobContext, path: java.nio.file.Path): List<PageInsert> {
        if (ctx.isCancelled()) throw JobCancelledException()
        val text = Files.readString(path, StandardCharsets.UTF_8)
        val pages = PastedTextPager.split(text, props.textPageChars)
        ctx.progress(50, "pages ${pages.size}")
        return pages.mapIndexed { index, page ->
            PageInsert(pageNo = index + 1, text = page, extraction = Extraction.PASTED)
        }
    }

    private fun store(ctx: JobContext, documentId: UUID, maxPages: Int, sizeBytes: Long, pages: List<PageInsert>): JsonNode {
        if (pages.isEmpty()) {
            documents.markFailed(documentId, "INVALID_REQUEST", "Nothing to extract")
            throw JobPermanentException("Nothing to extract", "INVALID_REQUEST")
        }
        if (pages.size > maxPages) {
            documents.markFailed(documentId, "TOO_MANY_PAGES", "Document has ${pages.size} pages; the limit is $maxPages")
            throw JobPermanentException("Document has ${pages.size} pages; the limit is $maxPages", "TOO_MANY_PAGES")
        }
        if (ctx.isCancelled()) throw JobCancelledException()
        documents.saveReady(documentId, pages)
        val empty = pages.count { it.unreadableCode == "NO_TEXT_LAYER" }
        log.info("document {} ready pages={} empty={} bytes={}", documentId, pages.size, empty, sizeBytes)
        ctx.progress(100, "pages ${pages.size}")
        val result = json.createObjectNode()
        result.put("pageCount", pages.size)
        result.put("pagesWithoutText", empty)
        return result
    }

    private fun documentId(ctx: JobContext): UUID {
        val raw = ctx.payload.path("documentId")
        if (raw.isMissingNode || raw.isNull) throw JobPermanentException("EXTRACT_DOCUMENT payload is missing documentId")
        return try {
            UUID.fromString(raw.asString())
        } catch (_: IllegalArgumentException) {
            throw JobPermanentException("EXTRACT_DOCUMENT payload has a bad documentId")
        }
    }

    private fun percent(pageNo: Int, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        return (10 + (pageNo * 80 / pageCount)).coerceIn(0, 99)
    }

    companion object {
        const val OCR_NOT_AVAILABLE = "OCR_NOT_AVAILABLE"
    }
}
