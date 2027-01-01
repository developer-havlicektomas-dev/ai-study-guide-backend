package dev.havlicek.studyguide.privacy

import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.intake.UploadStorage
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * `studyguide.retention.*`. [inactiveMonths] defaults to 12. That number is a placeholder until
 * Tomas confirms how long an inactive account may keep extracted notes.
 */
@ConfigurationProperties("studyguide.retention")
data class RetentionProperties(
    val enabled: Boolean = true,
    val inactiveMonths: Int = 12,
    val failedHours: Long = 24,
    val cron: String = "0 15 3 * * *",
) {
    init {
        require(inactiveMonths >= 1) { "RETENTION_INACTIVE_MONTHS must be at least 1" }
        require(failedHours >= 1) { "RETENTION_FAILED_HOURS must be at least 1" }
        require(cron.isNotBlank()) { "RETENTION_CRON must not be blank" }
    }
}

data class RetentionReport(
    val skipped: Boolean = false,
    val inactiveAccounts: Int = 0,
    val documents: Int = 0,
    val studySets: Int = 0,
    val jobs: Int = 0,
    val failedDocuments: Int = 0,
    val staleTempFiles: Int = 0,
)

/**
 * One pass: inactive accounts lose documents and derived rows, FAILED/CANCELLED extracts lose
 * partial pages and temp files, and stale upload directories are removed. Counts only are logged.
 * `pg_try_advisory_xact_lock` makes a second overlapping run a no-op. v1 is one instance; the lock
 * still matters if two schedulers share the database.
 */
@Component
class RetentionJob(
    private val privacy: PrivacyRepository,
    private val documents: DocumentStore,
    private val storage: UploadStorage,
    private val uploads: UploadProperties,
    private val props: RetentionProperties,
    private val clock: Clock,
    tx: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(tx)

    fun run(): RetentionReport {
        val now = clock.instant()
        val planned = tx.execute<Planned?> {
            val locked = privacy.tryLock()
            if (!locked) return@execute null
            val inactiveCutoff = now.atZone(ZoneOffset.UTC).minusMonths(props.inactiveMonths.toLong()).toInstant()
            val failedCutoff = now.minusSeconds(props.failedHours * 3600)
            val inactive = privacy.inactiveUserIds(inactiveCutoff)
            var documentsDeleted = 0
            var studySets = 0
            var jobs = 0
            val files = mutableListOf<UUID>()
            for (userId in inactive) {
                val purged = privacy.purgeDerived(userId)
                documentsDeleted += purged.documents
                studySets += purged.studySets
                jobs += purged.jobs
                files += purged.documentIds
            }
            val failed = privacy.failedDocumentIds(failedCutoff)
            failed.forEach { privacy.purgeFailedDocument(it, now) }
            val stale = storage.deleteOlderThan(now.minus(uploads.sweepAge))
            stale.forEach { documents.markOriginalDeleted(it) }
            Planned(inactive.size, documentsDeleted, studySets, jobs, failed, stale.size, files)
        }
        if (planned == null) {
            log.info("retention skipped because another run holds the lock")
            return RetentionReport(skipped = true)
        }
        (planned.files + planned.failed).distinct().forEach { storage.delete(it) }
        val report = RetentionReport(
            inactiveAccounts = planned.inactiveAccounts,
            documents = planned.documents,
            studySets = planned.studySets,
            jobs = planned.jobs,
            failedDocuments = planned.failed.size,
            staleTempFiles = planned.staleTempFiles,
        )
        log.info(
            "retention inactiveAccounts={} documents={} studySets={} jobs={} failedDocuments={} staleTempFiles={}",
            report.inactiveAccounts, report.documents, report.studySets, report.jobs, report.failedDocuments, report.staleTempFiles,
        )
        return report
    }

    private data class Planned(
        val inactiveAccounts: Int,
        val documents: Int,
        val studySets: Int,
        val jobs: Int,
        val failed: List<UUID>,
        val staleTempFiles: Int,
        val files: List<UUID>,
    )
}

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = ["studyguide.retention.enabled"], havingValue = "true", matchIfMissing = true)
class RetentionScheduling(private val job: RetentionJob) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${studyguide.retention.cron:0 15 3 * * *}")
    fun scheduled() {
        try {
            job.run()
        } catch (e: Exception) {
            log.error("retention run failed ({})", e.javaClass.simpleName)
        }
    }
}
