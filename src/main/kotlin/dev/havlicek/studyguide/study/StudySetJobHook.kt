package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.jobs.JobFinallyHook
import dev.havlicek.studyguide.jobs.JobRecord
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.jobs.JobType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * When GENERATE_STUDY_SET ends in FAILED or CANCELLED, the study set leaves QUEUED/RUNNING.
 * The table has no CANCELLED status, so a cancel is stored as FAILED with code CANCELLED.
 * A READY set is not overwritten.
 */
@Component
class StudySetJobHook(
    private val sets: StudySetStore,
    private val json: JsonMapper,
) : JobFinallyHook {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onFinally(job: JobRecord) {
        if (job.type != JobType.GENERATE_STUDY_SET) return
        if (job.status != JobStatus.FAILED && job.status != JobStatus.CANCELLED) return
        val id = studySetId(job) ?: return
        val error = if (job.status == JobStatus.CANCELLED) {
            error("CANCELLED", "Study generation was cancelled")
        } else {
            job.error ?: error("JOB_FAILED", "Study generation failed")
        }
        sets.markFailedIfOpen(id, error)
        log.info("study set={} job={} closed status={}", id, job.id, job.status)
    }

    private fun studySetId(job: JobRecord): UUID? {
        val raw = job.payload.path("studySetId").asString("")
        if (raw.isBlank()) return null
        return runCatching { UUID.fromString(raw) }.getOrNull()
    }

    private fun error(code: String, message: String) = json.createObjectNode().put("code", code).put("message", message)
}
