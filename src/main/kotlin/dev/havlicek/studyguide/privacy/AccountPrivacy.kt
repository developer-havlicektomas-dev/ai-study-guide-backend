package dev.havlicek.studyguide.privacy

import dev.havlicek.studyguide.intake.UploadStorage
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/**
 * Hard-deletes everything the caller owns, in one database transaction, then the temp files.
 * A second call after the API key is gone is 401, because the key was deleted with the user.
 * A Firebase sign-in provisions a new empty user; deleting that user is another 204.
 * Firebase account deletion itself stays on the client (the Admin SDK is not called here).
 * This route is not consent-gated.
 */
@Service
class AccountDeletionService(
    private val privacy: PrivacyRepository,
    private val storage: UploadStorage,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun delete(userId: java.util.UUID) {
        val documents = privacy.deleteAccount(userId) ?: return
        documents.forEach { id ->
            try {
                storage.delete(id)
            } catch (e: Exception) {
                log.error("temp delete failed ({})", e.javaClass.simpleName)
            }
        }
        log.info("deleted account documents={}", documents.size)
    }
}

data class AccountExport(
    val exportedAt: Instant,
    val profile: ExportedProfile,
    val consent: ExportedConsent,
    val entitlement: ExportedEntitlement?,
    val usage: ExportedUsage,
    val documents: List<ExportedDocument>,
    val studySets: List<ExportedStudySet>,
    val attempts: List<ExportedAttempt>,
    val jobs: List<ExportedJob>,
)

data class ExportedConsent(
    val ageConfirmed15Plus: Boolean,
    val ageConfirmedAt: Instant?,
    val termsVersion: String?,
    val privacyVersion: String?,
    val consentedAt: Instant?,
)

data class ExportedUsage(
    val daily: List<ExportedDailyUsage>,
    val totals: ExportedUsageTotals,
)

@Service
class AccountExportService(
    private val privacy: PrivacyRepository,
    private val clock: Clock,
) {
    fun export(userId: java.util.UUID): ResponseEntity<AccountExport>? {
        val profile = privacy.exportProfile(userId) ?: return null
        val body = AccountExport(
            exportedAt = clock.instant(),
            profile = profile,
            consent = ExportedConsent(
                ageConfirmed15Plus = profile.ageConfirmed15Plus,
                ageConfirmedAt = profile.ageConfirmedAt,
                termsVersion = profile.termsVersion,
                privacyVersion = profile.privacyVersion,
                consentedAt = profile.consentedAt,
            ),
            entitlement = privacy.exportEntitlement(userId),
            usage = ExportedUsage(privacy.exportDailyUsage(userId), privacy.exportUsageTotals(userId)),
            documents = privacy.exportDocuments(userId),
            studySets = privacy.exportStudySets(userId),
            attempts = privacy.exportAttempts(userId),
            jobs = privacy.exportJobs(userId),
        )
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"study-guide-export.json\"")
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
    }
}
