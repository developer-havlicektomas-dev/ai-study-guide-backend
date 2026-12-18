package dev.havlicek.studyguide.privacy

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

data class DerivedPurge(
    val documents: Int,
    val studySets: Int,
    val jobs: Int,
    val documentIds: List<UUID>,
)

/**
 * Account delete, export reads, and retention deletes. Note text is selected for the export
 * response only. Nothing in this class is logged.
 */
@Repository
class PrivacyRepository(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) {
    /**
     * Session-scoped to the current transaction. Callers must already be inside one,
     * otherwise the lock is released when this statement ends.
     */
    fun tryLock(): Boolean = jdbc.sql("SELECT pg_try_advisory_xact_lock(14014, 1)")
        .query { rs, _ -> rs.getBoolean(1) }.single()

    /**
     * Cancels the caller's jobs, anonymises the cost ledger and billing events, then deletes the
     * user. Documents, pages, chunks, study sets, attempts, jobs, quotas, entitlement and API keys
     * go with the row (ON DELETE CASCADE). Returns the document ids whose temp directories should
     * be removed, or null when the user was already gone.
     *
     * Billing rows keep their event id so a RevenueCat redelivery stays a no-op. The payload and
     * the app user id are cleared. Pending rows are marked IGNORED so a retry does not sync a
     * deleted account. Ledger rows keep their cost with a null user id.
     */
    @Transactional
    fun deleteAccount(userId: UUID): List<UUID>? {
        val identity = jdbc.sql(
            """
            SELECT firebase_uid FROM app_user
            WHERE id = :id AND deleted_at IS NULL
            FOR UPDATE
            """.trimIndent()
        ).param("id", userId).query { rs, _ -> rs.getString("firebase_uid") }.optional().orElse(null)
            ?: return null
        cancelJobs(userId)
        anonymiseBilling(userId, identity)
        anonymiseLedger(userId)
        val documents = documentIds(userId)
        jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        return documents
    }

    fun exportProfile(userId: UUID): ExportedProfile? = jdbc.sql(
        """
        SELECT id, firebase_uid, email, preferred_language, age_confirmed_15_plus, age_confirmed_at,
               terms_version, privacy_version, consented_at, created_at, last_active_at
        FROM app_user WHERE id = :id AND deleted_at IS NULL
        """.trimIndent()
    ).param("id", userId).query { rs, _ -> rs.toProfile() }.optional().orElse(null)

    fun exportEntitlement(userId: UUID): ExportedEntitlement? = jdbc.sql(
        """
        SELECT plan, source, status, store, environment, expires_at, rc_customer_id, updated_at
        FROM entitlement WHERE user_id = :id
        """.trimIndent()
    ).param("id", userId).query { rs, _ -> rs.toEntitlement() }.optional().orElse(null)

    fun exportDailyUsage(userId: UUID): List<ExportedDailyUsage> = jdbc.sql(
        """
        SELECT usage_day, counter, used
        FROM usage_daily WHERE user_id = :id
        ORDER BY usage_day, counter
        """.trimIndent()
    ).param("id", userId).query { rs, _ ->
        ExportedDailyUsage(rs.getDate("usage_day").toString(), rs.getString("counter"), rs.getInt("used"))
    }.list()

    fun exportUsageTotals(userId: UUID): ExportedUsageTotals = jdbc.sql(
        """
        SELECT COUNT(*)::int,
               COALESCE(SUM(input_tokens), 0),
               COALESCE(SUM(output_tokens), 0),
               COALESCE(SUM(cost_usd), 0)
        FROM llm_usage WHERE user_id = :id
        """.trimIndent()
    ).param("id", userId).query { rs, _ ->
        ExportedUsageTotals(
            rs.getInt(1),
            rs.getLong(2),
            rs.getLong(3),
            rs.getBigDecimal(4).setScale(6, RoundingMode.HALF_UP),
        )
    }.single()

    fun exportDocuments(userId: UUID): List<ExportedDocument> {
        val docs = jdbc.sql(
            """
            SELECT id, title, source_kind, status, language, subject, page_count, mime, size_bytes,
                   sha256, created_at, original_deleted_at, error->>'code' AS error_code
            FROM document WHERE user_id = :id
            ORDER BY created_at, id
            """.trimIndent()
        ).param("id", userId).query { rs, _ -> rs.toDocumentShell() }.list()
        return docs.map { shell ->
            shell.copy(
                pages = pages(shell.id),
                chunkCount = chunkCount(shell.id),
            )
        }
    }

    fun exportStudySets(userId: UUID): List<ExportedStudySet> = jdbc.sql(
        """
        SELECT id, document_ids, kinds, options::text AS options, status, content::text AS content,
               language, answer_type, created_at, finished_at, error->>'code' AS error_code
        FROM study_set WHERE user_id = :id
        ORDER BY created_at, id
        """.trimIndent()
    ).param("id", userId).query { rs, _ ->
        ExportedStudySet(
            id = rs.getObject("id", UUID::class.java),
            documentIds = uuidList(rs, "document_ids"),
            kinds = textList(rs, "kinds"),
            options = rs.getString("options")?.let { json.readTree(it) },
            status = rs.getString("status"),
            content = rs.getString("content")?.let { json.readTree(it) },
            language = rs.getString("language"),
            answerType = rs.getString("answer_type"),
            createdAt = rs.instant("created_at"),
            finishedAt = rs.instantOrNull("finished_at"),
            errorCode = rs.getString("error_code"),
        )
    }.list()

    fun exportAttempts(userId: UUID): List<ExportedAttempt> {
        val attempts = jdbc.sql(
            """
            SELECT id, study_set_id, status, score, max_score, questions::text AS questions,
                   started_at, finished_at, graded_at
            FROM quiz_attempt WHERE user_id = :id
            ORDER BY started_at, id
            """.trimIndent()
        ).param("id", userId).query { rs, _ ->
            ExportedAttempt(
                id = rs.getObject("id", UUID::class.java),
                studySetId = rs.getObject("study_set_id", UUID::class.java),
                status = rs.getString("status"),
                score = rs.getBigDecimal("score"),
                maxScore = rs.getBigDecimal("max_score"),
                questions = json.readTree(rs.getString("questions")),
                startedAt = rs.instant("started_at"),
                finishedAt = rs.instantOrNull("finished_at"),
                gradedAt = rs.instantOrNull("graded_at"),
                answers = emptyList(),
            )
        }.list()
        return attempts.map { it.copy(answers = answers(it.id)) }
    }

    fun exportJobs(userId: UUID): List<ExportedJob> = jdbc.sql(
        """
        SELECT id, type, status, progress, attempts, max_attempts, created_at, started_at, finished_at,
               error->>'code' AS error_code
        FROM job WHERE user_id = :id
        ORDER BY created_at, id
        """.trimIndent()
    ).param("id", userId).query { rs, _ ->
        ExportedJob(
            id = rs.getObject("id", UUID::class.java),
            type = rs.getString("type"),
            status = rs.getString("status"),
            progress = rs.getInt("progress"),
            attempts = rs.getInt("attempts"),
            maxAttempts = rs.getInt("max_attempts"),
            createdAt = rs.instant("created_at"),
            startedAt = rs.instantOrNull("started_at"),
            finishedAt = rs.instantOrNull("finished_at"),
            errorCode = rs.getString("error_code"),
        )
    }.list()

    fun inactiveUserIds(cutoff: Instant): List<UUID> = jdbc.sql(
        """
        SELECT id FROM app_user
        WHERE deleted_at IS NULL AND last_active_at < :cutoff
        ORDER BY last_active_at
        """.trimIndent()
    ).param("cutoff", cutoff.atOffset()).query(UUID::class.java).list().filterNotNull()

    /** Documents, study sets and jobs for one inactive account. The account row stays. */
    @Transactional
    fun purgeDerived(userId: UUID): DerivedPurge {
        val documents = documentIds(userId)
        val documentRows = jdbc.sql("DELETE FROM document WHERE user_id = :id").param("id", userId).update()
        val studySets = jdbc.sql("DELETE FROM study_set WHERE user_id = :id").param("id", userId).update()
        val jobs = jdbc.sql("DELETE FROM job WHERE user_id = :id").param("id", userId).update()
        return DerivedPurge(documentRows, studySets, jobs, documents)
    }

    /**
     * FAILED documents, and documents whose extract job FAILED or was CANCELLED, older than [cutoff],
     * that still have something to remove. READY documents are left alone. A row already purged
     * (no pages, no chunks, `page_count` null, original already marked deleted) is not selected again.
     */
    fun failedDocumentIds(cutoff: Instant): List<UUID> = jdbc.sql(
        """
        SELECT d.id
        FROM document d
        WHERE d.deleted_at IS NULL
          AND d.status <> 'READY'
          AND d.created_at < :cutoff
          AND (
            d.status = 'FAILED'
            OR EXISTS (
              SELECT 1 FROM job j
              WHERE j.user_id = d.user_id
                AND j.type = 'EXTRACT_DOCUMENT'
                AND j.status IN ('FAILED', 'CANCELLED')
                AND j.payload->>'documentId' = d.id::text
            )
          )
          AND (
            d.page_count IS NOT NULL
            OR d.original_deleted_at IS NULL
            OR EXISTS (SELECT 1 FROM document_page p WHERE p.document_id = d.id)
            OR EXISTS (SELECT 1 FROM document_chunk c WHERE c.document_id = d.id)
          )
        ORDER BY d.created_at
        """.trimIndent()
    ).param("cutoff", cutoff.atOffset()).query(UUID::class.java).list().filterNotNull()

    @Transactional
    fun purgeFailedDocument(id: UUID, now: Instant) {
        jdbc.sql("DELETE FROM document_chunk WHERE document_id = :id").param("id", id).update()
        jdbc.sql("DELETE FROM document_page WHERE document_id = :id").param("id", id).update()
        jdbc.sql(
            """
            UPDATE document
            SET status = 'FAILED',
                page_count = NULL,
                original_deleted_at = COALESCE(original_deleted_at, :now)
            WHERE id = :id
            """.trimIndent()
        ).param("id", id).param("now", now.atOffset()).update()
    }

    private fun cancelJobs(userId: UUID) {
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        jdbc.sql(
            """
            UPDATE job
            SET status = 'CANCELLED',
                cancel_requested_at = COALESCE(cancel_requested_at, :now),
                finished_at = COALESCE(finished_at, :now),
                progress_message = 'account deleted',
                locked_by = NULL,
                locked_at = NULL
            WHERE user_id = :id AND status = 'QUEUED'
            """.trimIndent()
        ).param("id", userId).param("now", now).update()
        jdbc.sql(
            """
            UPDATE job
            SET cancel_requested_at = COALESCE(cancel_requested_at, :now),
                progress_message = 'account deleted'
            WHERE user_id = :id AND status = 'RUNNING'
            """.trimIndent()
        ).param("id", userId).param("now", now).update()
    }

    private fun anonymiseBilling(userId: UUID, firebaseUid: String?) {
        jdbc.sql(
            """
            UPDATE billing_event
            SET app_user_id = NULL,
                payload = '{"redacted":true}'::jsonb,
                status = CASE WHEN status IN ('PENDING', 'PROCESSING', 'FAILED') THEN 'IGNORED' ELSE status END,
                detail = CASE WHEN status IN ('PENDING', 'PROCESSING', 'FAILED') THEN 'account deleted' ELSE detail END
            WHERE app_user_id IS NOT NULL
              AND (app_user_id = :userId OR app_user_id = :firebaseUid)
            """.trimIndent()
        ).param("userId", userId.toString()).param("firebaseUid", firebaseUid ?: userId.toString()).update()
    }

    private fun anonymiseLedger(userId: UUID) {
        jdbc.sql(
            """
            UPDATE llm_usage SET user_id = NULL, job_id = NULL WHERE user_id = :id
            """.trimIndent()
        ).param("id", userId).update()
    }

    private fun documentIds(userId: UUID): List<UUID> = jdbc.sql(
        "SELECT id FROM document WHERE user_id = :id"
    ).param("id", userId).query(UUID::class.java).list().filterNotNull()

    private fun pages(documentId: UUID): List<ExportedPage> = jdbc.sql(
        """
        SELECT page_no, text, extraction, language, legibility
        FROM document_page WHERE document_id = :id
        ORDER BY page_no
        """.trimIndent()
    ).param("id", documentId).query { rs, _ ->
        ExportedPage(
            rs.getInt("page_no"),
            rs.getString("text"),
            rs.getString("extraction"),
            rs.getString("language"),
            rs.getString("legibility"),
        )
    }.list()

    private fun chunkCount(documentId: UUID): Int = jdbc.sql(
        "SELECT COUNT(*)::int FROM document_chunk WHERE document_id = :id"
    ).param("id", documentId).query(Int::class.java).single()

    private fun answers(attemptId: UUID): List<ExportedAnswer> = jdbc.sql(
        """
        SELECT question_id, response::text AS response, score, verdict, feedback::text AS feedback, graded_by
        FROM attempt_answer WHERE attempt_id = :id
        ORDER BY question_id
        """.trimIndent()
    ).param("id", attemptId).query { rs, _ ->
        ExportedAnswer(
            questionId = rs.getObject("question_id", UUID::class.java),
            response = rs.getString("response")?.let { json.readTree(it) },
            score = rs.getBigDecimal("score"),
            verdict = rs.getString("verdict"),
            feedback = rs.getString("feedback")?.let { json.readTree(it) },
            gradedBy = rs.getString("graded_by"),
        )
    }.list()

    private fun ResultSet.toProfile() = ExportedProfile(
        id = getObject("id", UUID::class.java),
        firebaseUid = getString("firebase_uid"),
        email = getString("email"),
        preferredLanguage = getString("preferred_language"),
        ageConfirmed15Plus = getBoolean("age_confirmed_15_plus"),
        ageConfirmedAt = instantOrNull("age_confirmed_at"),
        termsVersion = getString("terms_version"),
        privacyVersion = getString("privacy_version"),
        consentedAt = instantOrNull("consented_at"),
        createdAt = instant("created_at"),
        lastActiveAt = instant("last_active_at"),
    )

    private fun ResultSet.toEntitlement() = ExportedEntitlement(
        plan = getString("plan"),
        source = getString("source"),
        status = getString("status"),
        store = getString("store"),
        environment = getString("environment"),
        expiresAt = instantOrNull("expires_at"),
        rcCustomerId = getString("rc_customer_id"),
        updatedAt = instant("updated_at"),
    )

    private fun ResultSet.toDocumentShell() = ExportedDocument(
        id = getObject("id", UUID::class.java),
        title = getString("title"),
        sourceKind = getString("source_kind"),
        status = getString("status"),
        language = getString("language"),
        subject = getString("subject"),
        pageCount = getObject("page_count")?.let { (it as Number).toInt() },
        mime = getString("mime"),
        sizeBytes = getLong("size_bytes"),
        sha256 = getString("sha256"),
        createdAt = instant("created_at"),
        originalDeletedAt = instantOrNull("original_deleted_at"),
        errorCode = getString("error_code"),
        pages = emptyList(),
        chunkCount = 0,
    )

    private fun ResultSet.instant(column: String): Instant =
        getObject(column, OffsetDateTime::class.java).toInstant()

    private fun ResultSet.instantOrNull(column: String): Instant? =
        getObject(column, OffsetDateTime::class.java)?.toInstant()

    private fun uuidList(rs: ResultSet, column: String): List<UUID> {
        val array = rs.getArray(column) ?: return emptyList()
        return (array.array as Array<*>).map { value ->
            when (value) {
                is UUID -> value
                else -> UUID.fromString(value.toString())
            }
        }
    }

    private fun textList(rs: ResultSet, column: String): List<String> {
        val array = rs.getArray(column) ?: return emptyList()
        return (array.array as Array<*>).map { it.toString() }
    }

    private fun Instant.atOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)
}

data class ExportedProfile(
    val id: UUID,
    val firebaseUid: String?,
    val email: String?,
    val preferredLanguage: String?,
    val ageConfirmed15Plus: Boolean,
    val ageConfirmedAt: Instant?,
    val termsVersion: String?,
    val privacyVersion: String?,
    val consentedAt: Instant?,
    val createdAt: Instant,
    val lastActiveAt: Instant,
)

data class ExportedEntitlement(
    val plan: String,
    val source: String,
    val status: String,
    val store: String?,
    val environment: String?,
    val expiresAt: Instant?,
    val rcCustomerId: String?,
    val updatedAt: Instant,
)

data class ExportedDailyUsage(val day: String, val counter: String, val used: Int)

data class ExportedUsageTotals(
    val calls: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: BigDecimal,
)

data class ExportedPage(
    val pageNo: Int,
    val text: String,
    val extraction: String,
    val language: String?,
    val legibility: String?,
) {
    override fun toString(): String = "ExportedPage(pageNo=$pageNo, extraction=$extraction, chars=${text.length})"
}

data class ExportedDocument(
    val id: UUID,
    val title: String?,
    val sourceKind: String,
    val status: String,
    val language: String?,
    val subject: String?,
    val pageCount: Int?,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val createdAt: Instant,
    val originalDeletedAt: Instant?,
    val errorCode: String?,
    val pages: List<ExportedPage>,
    val chunkCount: Int,
)

data class ExportedStudySet(
    val id: UUID,
    val documentIds: List<UUID>,
    val kinds: List<String>,
    val options: JsonNode?,
    val status: String,
    val content: JsonNode?,
    val language: String,
    val answerType: String?,
    val createdAt: Instant,
    val finishedAt: Instant?,
    val errorCode: String?,
)

data class ExportedAnswer(
    val questionId: UUID,
    val response: JsonNode?,
    val score: BigDecimal?,
    val verdict: String?,
    val feedback: JsonNode?,
    val gradedBy: String?,
)

data class ExportedAttempt(
    val id: UUID,
    val studySetId: UUID,
    val status: String,
    val score: BigDecimal?,
    val maxScore: BigDecimal,
    val questions: JsonNode,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val gradedAt: Instant?,
    val answers: List<ExportedAnswer>,
)

data class ExportedJob(
    val id: UUID,
    val type: String,
    val status: String,
    val progress: Int,
    val attempts: Int,
    val maxAttempts: Int,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val errorCode: String?,
)
