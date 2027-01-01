package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.llm.Plan
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Byte and file-count caps. The page cap is [dev.havlicek.studyguide.plans.PlanLimits.maxPagesPerUpload].
 * [maxPages] remains so an old UPLOAD_*_MAX_PAGES setting still binds; intake does not enforce it.
 */
data class PlanUploadLimits(
    val maxBytesPerFile: Long = 10L * 1024 * 1024,
    val maxFiles: Int = 5,
    val maxPages: Int = 10,
)

/**
 * `studyguide.uploads.*`. The temp directory is the only place an original is written, and only until the
 * extract job's onFinally (or the sweeper) deletes it. None of these values are secrets.
 *
 * The servlet multipart ceiling in `application.yml` sits above the larger plan. The plan limit is what
 * [dev.havlicek.studyguide.intake.UploadStorage] enforces while it copies the stream.
 */
@ConfigurationProperties("studyguide.uploads")
data class UploadProperties(
    val tempDir: String = System.getProperty("java.io.tmpdir") + "/ai-study-guide-uploads",
    /** A temp directory older than this is deleted. Covers a process that died before onFinally. */
    val sweepAge: Duration = Duration.ofMinutes(15),
    val sweepInterval: Duration = Duration.ofMinutes(1),
    /** Longest side of a normalized image. Phase 5 OCR reads this derivative, not the camera original. */
    val imageLongEdge: Int = 1600,
    /** Pasted text is split into chunks of about this many characters, on paragraph boundaries. */
    val textPageChars: Int = 3000,
    val free: PlanUploadLimits = PlanUploadLimits(
        maxBytesPerFile = 10L * 1024 * 1024,
        maxFiles = 5,
        maxPages = 10,
    ),
    val pro: PlanUploadLimits = PlanUploadLimits(
        maxBytesPerFile = 25L * 1024 * 1024,
        maxFiles = 20,
        maxPages = 50,
    ),
    /** False skips the startup sweep and the background loop. The eval process sets this. */
    val sweeperEnabled: Boolean = true,
) {
    fun limits(plan: Plan): PlanUploadLimits = if (plan == Plan.PRO) pro else free

    init {
        require(tempDir.isNotBlank()) { "studyguide.uploads.temp-dir is blank" }
        require(!sweepAge.isNegative && !sweepAge.isZero) { "studyguide.uploads.sweep-age must be positive" }
        require(!sweepInterval.isNegative && !sweepInterval.isZero) { "studyguide.uploads.sweep-interval must be positive" }
        require(imageLongEdge in 64..8192) { "studyguide.uploads.image-long-edge must be 64..8192" }
        require(textPageChars in 200..20_000) { "studyguide.uploads.text-page-chars must be 200..20000" }
        listOf("free" to free, "pro" to pro).forEach { (name, limits) ->
            require(limits.maxBytesPerFile in 1..(512L * 1024 * 1024)) { "$name max-bytes-per-file is out of range" }
            require(limits.maxFiles in 1..100) { "$name max-files is out of range" }
            require(limits.maxPages in 1..5_000) { "$name max-pages is out of range" }
        }
    }
}
