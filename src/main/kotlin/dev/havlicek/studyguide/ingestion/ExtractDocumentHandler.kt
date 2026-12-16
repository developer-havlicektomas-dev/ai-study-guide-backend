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
import dev.havlicek.studyguide.jobs.JobService
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.Plan
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * EXTRACT_DOCUMENT. A PDF page that already has text is stored as TEXT_LAYER and does not call the
 * model. Images, and PDF pages with no text layer, are OCR'd. The transcription is stored as data
 * and is not logged. Study generation may quote it later only inside a fenced data block.
 *
 * The original is deleted by [OriginalDeletionHook] once the job is terminal. An OCR failure also
 * deletes the temp file before the runner retries, so that retry fails with [UPLOAD_EXPIRED]
 * instead of sending the image again.
 */
@Component
class ExtractDocumentHandler(
    private val documents: DocumentStore,
    private val storage: UploadStorage,
    private val pdfs: PdfTextExtractor,
    private val ocr: OcrService,
    private val props: UploadProperties,
    private val jobs: JobService,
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
        if (!Files.isRegularFile(path)) {
            documents.markFailed(documentId, UPLOAD_EXPIRED, "The upload expired before it could be read")
            throw JobPermanentException("The upload expired before it could be read", UPLOAD_EXPIRED)
        }
        return try {
            when (document.sourceKind) {
                SourceKind.IMAGE -> store(ctx, documentId, maxPages, document.sizeBytes, readImage(ctx, documentId, path, document.mime))
                SourceKind.PDF -> store(ctx, documentId, maxPages, document.sizeBytes, readPdf(ctx, documentId, path, maxPages))
                SourceKind.TEXT -> store(ctx, documentId, maxPages, document.sizeBytes, readText(ctx, path))
            }
        } catch (e: JobCancelledException) {
            throw e
        } catch (e: JobPermanentException) {
            throw e
        } catch (e: Exception) {
            storage.delete(documentId)
            throw e
        }
    }

    private fun readImage(ctx: JobContext, documentId: UUID, path: Path, mime: String): Extracted {
        val page = ocr.readImage(ctx, plan(ctx), documentId, path, mime)
        return Extracted(listOf(page.page), listOf(page), 1)
    }

    private fun readPdf(ctx: JobContext, documentId: UUID, path: Path, maxPages: Int): Extracted {
        val extracted = extractPdf(ctx, path)
        if (extracted.size > maxPages) {
            return Extracted(extracted, emptyList(), 0)
        }
        val missing = extracted.filter { it.unreadableCode == "NO_TEXT_LAYER" }.map { it.pageNo }
        if (missing.isEmpty()) return Extracted(extracted, emptyList(), 0)
        val ocrPages = ocr.readPdfPages(ctx, plan(ctx), documentId, path, missing)
        val byNo = ocrPages.associateBy { it.page.pageNo }
        val pages = extracted.map { page ->
            val read = byNo[page.pageNo]
            if (page.unreadableCode == null) page else read?.page
                ?: throw JobPermanentException("OCR missed page ${page.pageNo}", "JOB_FAILED")
        }
        return Extracted(pages, ocrPages, missing.size)
    }

    private fun readText(ctx: JobContext, path: Path): Extracted {
        if (ctx.isCancelled()) throw JobCancelledException()
        val text = Files.readString(path, StandardCharsets.UTF_8)
        val pages = PastedTextPager.split(text, props.textPageChars)
        ctx.progress(50, "pages ${pages.size}")
        return Extracted(
            pages.mapIndexed { index, page ->
                PageInsert(pageNo = index + 1, text = page, extraction = Extraction.PASTED)
            },
            emptyList(),
            0,
        )
    }

    private fun extractPdf(ctx: JobContext, path: Path): List<PageInsert> = try {
        pdfs.extract(path) { pageNo, pageCount ->
            if (ctx.isCancelled()) throw JobCancelledException()
            ctx.progress(percent(pageNo, pageCount), "page $pageNo/$pageCount")
        }
    } catch (e: JobCancelledException) {
        throw e
    } catch (e: ApiException) {
        throw JobPermanentException(e.message ?: "Could not read the PDF", e.code.name)
    }

    private fun store(ctx: JobContext, documentId: UUID, maxPages: Int, sizeBytes: Long, extracted: Extracted): JsonNode {
        val pages = extracted.pages
        if (pages.isEmpty()) {
            documents.markFailed(documentId, "INVALID_REQUEST", "Nothing to extract")
            throw JobPermanentException("Nothing to extract", "INVALID_REQUEST")
        }
        if (pages.size > maxPages) {
            documents.markFailed(documentId, "TOO_MANY_PAGES", "Document has ${pages.size} pages; the limit is $maxPages")
            throw JobPermanentException("Document has ${pages.size} pages; the limit is $maxPages", "TOO_MANY_PAGES")
        }
        if (ctx.isCancelled()) throw JobCancelledException()
        val language = documentLanguage(pages)
        val subject = extracted.ocrPages.firstNotNullOfOrNull { it.subject }
        documents.saveReady(documentId, pages, language, subject)
        val blank = pages.count { it.text.isBlank() }
        val poor = pages.filter { it.legibility == "poor" }.map { it.pageNo }
        log.info(
            "document {} ready pages={} ocr={} blank={} poor={} bytes={}",
            documentId, pages.size, extracted.ocrPageCount, blank, poor.size, sizeBytes,
        )
        ctx.progress(100, "pages ${pages.size}")
        if (ctx.isCancelled()) throw JobCancelledException()
        // Page text is committed by saveReady. The embed job chunks it and writes vectors.
        // A second attempt of this extract gets its own key, so a retry does not reuse a stale embed.
        val embed = json.createObjectNode()
        embed.put("documentId", documentId.toString())
        embed.put("plan", plan(ctx).name)
        jobs.enqueue(ctx.userId, JobType.EMBED_DOCUMENT, embed, "embed:${ctx.jobId}:${ctx.attempt}")
        val result = json.createObjectNode()
        result.put("pageCount", pages.size)
        result.put("ocrPageCount", extracted.ocrPageCount)
        result.put("pagesWithoutText", blank)
        val warnings = result.putArray("warnings")
        poor.forEach { pageNo ->
            val warning = warnings.addObject()
            warning.put("page", pageNo)
            warning.put("code", "POOR_LEGIBILITY")
        }
        return result
    }

    private fun documentLanguage(pages: List<PageInsert>): String? {
        val languages = pages.mapNotNull { it.language }.toSet()
        return when (languages.size) {
            0 -> null
            1 -> languages.single()
            else -> "other"
        }
    }

    private fun plan(ctx: JobContext): Plan = when (ctx.payload.path("plan").asString("")) {
        Plan.PRO.name -> Plan.PRO
        else -> Plan.FREE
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

    private data class Extracted(val pages: List<PageInsert>, val ocrPages: List<OcrPage>, val ocrPageCount: Int)

    companion object {
        const val UPLOAD_EXPIRED = "UPLOAD_EXPIRED"
    }
}
