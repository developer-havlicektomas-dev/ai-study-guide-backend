package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.jobs.JobFinallyHook
import dev.havlicek.studyguide.jobs.JobRecord
import dev.havlicek.studyguide.jobs.JobStatus
import dev.havlicek.studyguide.jobs.JobType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** A failed or cancelled GRADE_ATTEMPT leaves the attempt FAILED. A GRADED attempt is not overwritten. */
@Component
class AttemptJobHook(private val attempts: AttemptStore) : JobFinallyHook {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onFinally(job: JobRecord) {
        if (job.type != JobType.GRADE_ATTEMPT) return
        if (job.status != JobStatus.FAILED && job.status != JobStatus.CANCELLED) return
        val id = attemptId(job) ?: return
        attempts.markFailedIfGrading(id)
        log.info("attempt={} job={} closed status={}", id, job.id, job.status)
    }

    private fun attemptId(job: JobRecord): UUID? {
        val raw = job.payload.path("attemptId").asString("")
        if (raw.isBlank()) return null
        return runCatching { UUID.fromString(raw) }.getOrNull()
    }
}
