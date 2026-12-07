package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.intake.Extraction
import dev.havlicek.studyguide.intake.PageInsert
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.OcrPageRequest
import dev.havlicek.studyguide.llm.Plan
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One page after OCR. [subject] is folded onto the document, not stored per page. */
data class OcrPage(
    val page: PageInsert,
    val subject: String?,
)

/**
 * Reads images and text-less PDF pages through [LlmGateway.ocrPage].
 *
 * The transcription is stored as page text and is not logged. Study generation may quote it later
 * only inside a fenced data block. Pages run on a pool capped by [OcrProperties.concurrency].
 * Progress and warnings are reported from this thread so two pages cannot race the job event sequence.
 */
@Component
class OcrService(
    private val gateway: LlmGateway,
    private val renderer: PdfPageRenderer,
    private val props: OcrProperties,
    private val uploads: UploadProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun readImage(ctx: JobContext, plan: Plan, documentId: UUID, path: Path, mimeType: String): OcrPage {
        if (ctx.isCancelled()) throw JobCancelledException()
        val (bytes, mime) = OcrImages.prepare(path, mimeType, uploads.imageLongEdge)
        val page = transcribe(ctx, plan, documentId, pageNo = 1, bytes = bytes, mimeType = mime)
        ctx.progress(90, "page 1/1")
        if (page.page.legibility == "poor") ctx.warn(poor(page.page.pageNo))
        return page
    }

    fun readPdfPages(ctx: JobContext, plan: Plan, documentId: UUID, path: Path, pageNos: List<Int>): List<OcrPage> {
        if (pageNos.isEmpty()) return emptyList()
        val pool = pool()
        try {
            val futures = pageNos.map { pageNo ->
                pool.submit<OcrPage> {
                    if (ctx.isCancelled()) throw JobCancelledException()
                    val png = renderer.render(path, pageNo)
                    if (ctx.isCancelled()) throw JobCancelledException()
                    transcribe(ctx, plan, documentId, pageNo, png, "image/png")
                }
            }
            val pages = ArrayList<OcrPage>(futures.size)
            for (future in futures) {
                if (ctx.isCancelled()) throw JobCancelledException()
                val page = try {
                    future.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
                pages += page
                ctx.progress(percent(pages.size, futures.size), "page ${pages.size}/${futures.size}")
                if (page.page.legibility == "poor") ctx.warn(poor(page.page.pageNo))
            }
            return pages
        } finally {
            pool.shutdownNow()
            try {
                pool.awaitTermination(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun transcribe(
        ctx: JobContext,
        plan: Plan,
        documentId: UUID,
        pageNo: Int,
        bytes: ByteArray,
        mimeType: String,
    ): OcrPage {
        val result = gateway.ocrPage(
            OcrPageRequest(
                userId = ctx.userId,
                plan = plan,
                jobId = ctx.jobId,
                image = bytes,
                mimeType = mimeType,
            ),
        )
        val reading = result.entity ?: throw JobPermanentException("OCR response was empty", "LLM_BAD_RESPONSE")
        log.info(
            "ocr document={} page={} language={} legibility={} chars={} notes={} model={}",
            documentId, pageNo, reading.language, reading.legibility, reading.text.length, reading.unreadable.size, result.model,
        )
        return OcrPage(
            page = PageInsert(
                pageNo = pageNo,
                text = reading.text,
                extraction = Extraction.OCR,
                language = reading.language,
                legibility = reading.legibility,
                unreadableNotes = reading.unreadable,
                model = result.model,
            ),
            subject = reading.subject.takeIf { it.isNotBlank() },
        )
    }

    private fun pool(): ExecutorService {
        val threads = props.concurrency.coerceAtLeast(1)
        return Executors.newFixedThreadPool(threads) { runnable ->
            Thread(runnable, "ocr-page").apply { isDaemon = true }
        }
    }

    private fun percent(done: Int, total: Int): Int {
        if (total <= 0) return 0
        return (10 + (done * 80 / total)).coerceIn(0, 99)
    }

    private fun poor(pageNo: Int) = "Page $pageNo has poor legibility"
}
