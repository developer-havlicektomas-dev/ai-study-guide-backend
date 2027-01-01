package dev.havlicek.studyguide.plans

import dev.havlicek.studyguide.jobs.JobFinallyHook
import dev.havlicek.studyguide.jobs.JobRecord
import dev.havlicek.studyguide.jobs.JobStatus
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * Gives the daily slot back when a job ends FAILED or CANCELLED.
 * [dev.havlicek.studyguide.jobs.JobFinalizer] runs this once. A SUCCEEDED job keeps the slot.
 * The payload's `quota` object is the day and amount taken on the request, not "today".
 */
@Component
class QuotaRefundHook(private val quotas: QuotaStore) : JobFinallyHook {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun onFinally(job: JobRecord) {
        if (job.status != JobStatus.FAILED && job.status != JobStatus.CANCELLED) return
        val quota = job.payload.path("quota")
        if (quota.isMissingNode || quota.isNull) return
        val counter = runCatching { QuotaCounter.valueOf(quota.path("counter").asString("")) }.getOrNull() ?: return
        val day = runCatching { LocalDate.parse(quota.path("day").asString("")) }.getOrNull() ?: return
        val amount = quota.path("amount").asInt(0)
        if (amount <= 0) return
        quotas.refund(job.userId, day, counter, amount)
        log.info("refunded quota user={} job={} counter={} day={} amount={}", job.userId, job.id, counter, day, amount)
    }
}
