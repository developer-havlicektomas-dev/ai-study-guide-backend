package dev.havlicek.studyguide.ingestion

import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.intake.UploadStorage
import dev.havlicek.studyguide.jobs.JobFinallyHook
import dev.havlicek.studyguide.jobs.JobRecord
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.jobs.JobType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The once-only finally hook from Phase 3. Deletes the temp directory for an EXTRACT_DOCUMENT job
 * whether it succeeded, failed or was cancelled, then stamps `document.original_deleted_at`.
 * A cancel (or a crash before the handler recorded an error) also moves a still-active document to FAILED.
 */
@Component
class OriginalDeletionHook(
    private val storage: UploadStorage,
    private val documents: DocumentStore,
) : JobFinallyHook {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onFinally(job: JobRecord) {
        if (job.type != JobType.EXTRACT_DOCUMENT) return
        val documentId = documentId(job) ?: return
        if (job.status == JobStatus.CANCELLED || job.status == JobStatus.FAILED) {
            val (code, message) = failure(job)
            documents.markFailedIfActive(documentId, code, message)
        }
        val gone = storage.delete(documentId)
        if (gone) {
            documents.markOriginalDeleted(documentId)
            log.info("deleted original for document={} job={} status={}", documentId, job.id, job.status)
        } else {
            log.warn("original for document={} job={} is still on disk", documentId, job.id)
        }
    }

    private fun documentId(job: JobRecord): UUID? {
        val node = job.payload.path("documentId")
        if (node.isMissingNode || node.isNull) return null
        return runCatching { UUID.fromString(node.asString()) }.getOrNull()
    }

    private fun failure(job: JobRecord): Pair<String, String> {
        if (job.status == JobStatus.CANCELLED) return "CANCELLED" to "Extraction was cancelled"
        val code = job.error?.path("code")?.asString()?.takeIf { it.isNotBlank() } ?: "JOB_FAILED"
        val message = job.error?.path("message")?.asString()?.takeIf { it.isNotBlank() } ?: "Extraction failed"
        return code to message.take(500)
    }
}
