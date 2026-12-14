package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.ingestion.PastedTextPager
import dev.havlicek.studyguide.ingestion.PdfTextExtractor
import dev.havlicek.studyguide.jobs.JobService
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.plans.PlanCatalog
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import dev.havlicek.studyguide.plans.QuotaTicket
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.Part
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.multipart.MultipartHttpServletRequest
import org.springframework.web.util.WebUtils
import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

data class AcceptedDocument(val documentId: UUID, val jobId: UUID)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class DocumentSummary(
    val id: UUID,
    val title: String?,
    val sourceKind: SourceKind,
    val status: DocumentStatus,
    val language: String?,
    val subject: String?,
    val pageCount: Int?,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val originalDeletedAt: java.time.Instant?,
    val error: JsonNode?,
    val createdAt: java.time.Instant,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PageView(
    val pageNo: Int,
    val text: String,
    val extraction: Extraction,
    val language: String?,
    val legibility: String?,
    val unreadable: JsonNode?,
    val model: String?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class DocumentDetail(
    val id: UUID,
    val title: String?,
    val sourceKind: SourceKind,
    val status: DocumentStatus,
    val language: String?,
    val subject: String?,
    val pageCount: Int?,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val originalDeletedAt: java.time.Instant?,
    val error: JsonNode?,
    val createdAt: java.time.Instant,
    val pages: List<PageView>,
)

@Component
class DocumentWriter(
    private val store: DocumentStore,
    private val jobs: JobService,
    private val json: JsonMapper,
) {
    /**
     * Document row and EXTRACT_DOCUMENT job commit together. The temp file is already on disk.
     * [plan] is the plan at upload time, so OCR can route after the request is gone.
     */
    @Transactional
    fun persist(userId: UUID, staged: List<StagedUpload>, plan: Plan, quota: QuotaTicket?): List<AcceptedDocument> = staged.map { item ->
        store.insertReceived(userId, item)
        val payload = json.createObjectNode()
        payload.put("documentId", item.id.toString())
        payload.put("maxPages", item.maxPages)
        payload.put("plan", plan.name)
        quota?.writeOn(payload, item.pageCount)
        val jobId = jobs.enqueue(userId, JobType.EXTRACT_DOCUMENT, payload, null)
        AcceptedDocument(item.id, jobId)
    }
}

@Service
class DocumentService(
    private val props: UploadProperties,
    private val plans: PlanCatalog,
    private val planGuard: PlanGuard,
    private val storage: UploadStorage,
    private val images: ImageNormalizer,
    private val pdfs: PdfTextExtractor,
    private val writer: DocumentWriter,
    private val store: DocumentStore,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun acceptFiles(userId: UUID, request: HttpServletRequest): List<AcceptedDocument> {
        val uploads = uploads(request)
        if (uploads.isEmpty()) throw ApiException(ErrorCode.INVALID_REQUEST, "At least one file part named 'file' is required")
        val plan = planGuard.resolve(userId, request)
        val limits = props.limits(plan)
        val pageCap = plans.limits(plan).maxPagesPerUpload
        if (uploads.size > limits.maxFiles) {
            throw ApiException(
                ErrorCode.TOO_MANY_FILES,
                "At most ${limits.maxFiles} files per request",
                mapOf("maxFiles" to limits.maxFiles),
            )
        }
        val staged = mutableListOf<StagedUpload>()
        var ticket: QuotaTicket? = null
        try {
            for (upload in uploads) {
                val id = UUID.randomUUID()
                var tracked = false
                try {
                    val written = upload.stream.use { storage.writeBounded(id, it, limits.maxBytesPerFile) }
                    val item = inspect(id, written, upload.contentType, upload.filename, pageCap, limits.maxBytesPerFile)
                    planGuard.checkPages(userId, request, plan, item.pageCount)
                    staged += item
                    tracked = true
                } catch (e: Exception) {
                    // writeBounded already deletes its own directory when the copy fails. inspect() can
                    // still fail afterwards (bad type), and that directory is not in staged yet.
                    if (!tracked) storage.delete(id)
                    throw e
                }
            }
            ticket = planGuard.open(userId, request, plan, emptySet(), QuotaCounter.PAGES, staged.sumOf { it.pageCount })
            val accepted = writer.persist(userId, staged, plan, ticket)
            accepted.forEach { item ->
                val file = staged.first { it.id == item.documentId }
                log.info(
                    "accepted document={} job={} bytes={} mime={} kind={}",
                    item.documentId, item.jobId, file.sizeBytes, file.mime, file.sourceKind,
                )
            }
            return accepted
        } catch (e: Exception) {
            ticket?.release()
            staged.forEach { storage.delete(it.id) }
            throw e
        } finally {
            uploads.forEach { runCatching { it.close() } }
        }
    }

    fun acceptText(userId: UUID, request: HttpServletRequest, title: String?, text: String?): AcceptedDocument {
        val body = text ?: throw ApiException(ErrorCode.INVALID_REQUEST, "text is required")
        if (body.isBlank()) throw ApiException(ErrorCode.INVALID_REQUEST, "text is required")
        val cleanTitle = cleanTitle(title)
        val plan = planGuard.resolve(userId, request)
        val limits = props.limits(plan)
        val pageCap = plans.limits(plan).maxPagesPerUpload
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size.toLong() > limits.maxBytesPerFile) {
            throw ApiException(
                ErrorCode.PAYLOAD_TOO_LARGE,
                "Text exceeds the upload limit of ${limits.maxBytesPerFile} bytes",
                mapOf("maxBytes" to limits.maxBytesPerFile),
            )
        }
        val pageCount = PastedTextPager.split(body, props.textPageChars).size
        planGuard.checkPages(userId, request, plan, pageCount)
        val id = UUID.randomUUID()
        val staged = mutableListOf<StagedUpload>()
        var ticket: QuotaTicket? = null
        try {
            val written = storage.writeBounded(id, ByteArrayInputStream(bytes), limits.maxBytesPerFile)
            staged += StagedUpload(id, cleanTitle, SourceKind.TEXT, TEXT_MIME, written.size, written.sha256, pageCap, pageCount)
            ticket = planGuard.open(userId, request, plan, emptySet(), QuotaCounter.PAGES, pageCount)
            val accepted = writer.persist(userId, staged, plan, ticket).single()
            log.info(
                "accepted document={} job={} bytes={} mime={} kind={}",
                accepted.documentId, accepted.jobId, written.size, TEXT_MIME, SourceKind.TEXT,
            )
            return accepted
        } catch (e: Exception) {
            ticket?.release()
            staged.forEach { storage.delete(it.id) }
            if (staged.isEmpty()) storage.delete(id)
            throw e
        }
    }

    fun list(userId: UUID): List<DocumentSummary> = store.listForUser(userId).map { it.toSummary() }

    fun get(userId: UUID, id: UUID): DocumentDetail {
        val document = store.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Document not found")
        val pages = store.pages(id).map {
            PageView(it.pageNo, it.text, it.extraction, it.language, it.legibility, it.unreadable, it.model)
        }
        return document.toDetail(pages)
    }

    fun delete(userId: UUID, id: UUID) {
        if (!store.softDelete(userId, id)) throw ApiException(ErrorCode.NOT_FOUND, "Document not found")
        if (storage.delete(id)) store.markOriginalDeleted(id)
        log.info("deleted document={}", id)
    }

    private fun inspect(
        id: UUID,
        written: WrittenUpload,
        contentType: String?,
        filename: String?,
        maxPages: Int,
        maxBytes: Long,
    ): StagedUpload {
        val sniffed = MimeSniffer.sniff(written.path) ?: throw ApiException(
            ErrorCode.UNSUPPORTED_MEDIA,
            "Only JPEG, PNG and PDF files are accepted",
        )
        if (MimeSniffer.conflicts(sniffed, contentType, filename)) {
            throw ApiException(ErrorCode.UNSUPPORTED_MEDIA, "File content does not match its declared type")
        }
        var pageCount = 1
        when (sniffed) {
            SniffedType.JPEG, SniffedType.PNG -> images.normalize(written.path, sniffed)
            SniffedType.PDF -> {
                val pages = pdfs.pageCount(written.path)
                if (pages < 1) throw ApiException(ErrorCode.INVALID_REQUEST, "PDF has no pages")
                pageCount = pages
            }
        }
        if (written.size > maxBytes) {
            throw ApiException(ErrorCode.PAYLOAD_TOO_LARGE, "File exceeds the upload limit of $maxBytes bytes")
        }
        storage.seal(id)
        return StagedUpload(
            id = id,
            title = titleFrom(filename),
            sourceKind = sniffed.kind,
            mime = sniffed.mime,
            sizeBytes = written.size,
            sha256 = written.sha256,
            maxPages = maxPages,
            pageCount = pageCount,
        )
    }

    /**
     * The security filter wraps the request, so the controller argument is not itself a
     * [MultipartHttpServletRequest]. MockMvc puts bytes on that native request's file map
     * (not on `parts`); the servlet resolver does the same for a real upload.
     */
    private fun uploads(request: HttpServletRequest): List<UploadItem> {
        val contentType = request.contentType?.lowercase().orEmpty()
        if (!contentType.startsWith("multipart/")) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "Send files as multipart/form-data with a part named 'file'")
        }
        val multipart = WebUtils.getNativeRequest(request, MultipartHttpServletRequest::class.java)
        if (multipart != null) {
            return multipart.getFiles("file").map { file ->
                UploadItem(file.contentType, file.originalFilename, file.inputStream)
            }
        }
        val parts = try {
            request.parts
        } catch (e: Exception) {
            log.warn("multipart parse failed ({})", e.javaClass.simpleName)
            throw ApiException(ErrorCode.INVALID_REQUEST, "Could not read the upload")
        }
        return parts.filter { it.name == "file" }.map { part ->
            UploadItem(part.contentType, part.submittedFileName, part.inputStream) { runCatching { part.delete() } }
        }
    }

    private class UploadItem(
        val contentType: String?,
        val filename: String?,
        val stream: InputStream,
        private val cleanup: () -> Unit = {},
    ) : AutoCloseable {
        override fun close() = cleanup()
    }

    private fun titleFrom(filename: String?): String? {
        val base = filename?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        if (base.isEmpty() || base == "." || base == "..") return null
        return base.take(MAX_TITLE)
    }

    private fun cleanTitle(title: String?): String? {
        val trimmed = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.length > MAX_TITLE) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "title must be at most $MAX_TITLE characters")
        }
        return trimmed
    }

    private fun DocumentRecord.toSummary() = DocumentSummary(
        id, title, sourceKind, status, language, subject, pageCount, mime, sizeBytes, sha256, originalDeletedAt, error, createdAt,
    )

    private fun DocumentRecord.toDetail(pages: List<PageView>) = DocumentDetail(
        id, title, sourceKind, status, language, subject, pageCount, mime, sizeBytes, sha256, originalDeletedAt, error, createdAt, pages,
    )

    companion object {
        const val TEXT_MIME = "text/plain"
        const val MAX_TITLE = 200
    }
}
