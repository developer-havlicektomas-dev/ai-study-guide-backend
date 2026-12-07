package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.jobs.JobPermanentException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
@Transactional
class DocumentStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    fun insertReceived(userId: UUID, staged: StagedUpload) {
        jdbc.sql(
            """
            INSERT INTO document (
                id, user_id, title, source_kind, status, mime, size_bytes, sha256, created_at
            ) VALUES (
                :id, :userId, :title, :kind, 'RECEIVED', :mime, :size, :sha256, :now
            )
            """.trimIndent()
        ).param("id", staged.id)
            .param("userId", userId)
            .param("title", staged.title)
            .param("kind", staged.sourceKind.name)
            .param("mime", staged.mime)
            .param("size", staged.sizeBytes)
            .param("sha256", staged.sha256)
            .param("now", clock.instant().toOffset())
            .update()
    }

    /** Active row for this user. A missing row and someone else's row are both null (the API says 404). */
    fun findForUser(userId: UUID, id: UUID): DocumentRecord? = jdbc.sql(
        "$SELECT_DOC WHERE id = :id AND user_id = :userId AND deleted_at IS NULL"
    ).param("id", id).param("userId", userId).query { rs, _ -> rs.toDocument() }.optional().orElse(null)

    fun findAny(id: UUID): DocumentRecord? = jdbc.sql("$SELECT_DOC WHERE id = :id")
        .param("id", id).query { rs, _ -> rs.toDocument() }.optional().orElse(null)

    fun listForUser(userId: UUID): List<DocumentRecord> = jdbc.sql(
        "$SELECT_DOC WHERE user_id = :userId AND deleted_at IS NULL ORDER BY created_at DESC, id DESC"
    ).param("userId", userId).query { rs, _ -> rs.toDocument() }.list()

    fun pages(documentId: UUID): List<PageRecord> = jdbc.sql(
        """
        SELECT page_no, text, extraction, language, legibility, unreadable::text AS unreadable, model
        FROM document_page
        WHERE document_id = :id
        ORDER BY page_no
        """.trimIndent()
    ).param("id", documentId).query { rs, _ -> rs.toPage() }.list()

    /** False when the row is missing, soft-deleted, or already past processing. */
    fun markProcessing(id: UUID): Boolean = jdbc.sql(
        """
        UPDATE document SET status = 'PROCESSING'
        WHERE id = :id AND deleted_at IS NULL AND status IN ('RECEIVED', 'PROCESSING')
        """.trimIndent()
    ).param("id", id).update() == 1

    fun saveReady(id: UUID, pages: List<PageInsert>, language: String?, subject: String?) {
        val open = lockActive(id)
        if (!open) throw JobPermanentException("Document not found", "NOT_FOUND")
        replacePages(id, pages)
        jdbc.sql(
            """
            UPDATE document
            SET status = 'READY', page_count = :count, language = :language, subject = :subject, error = NULL
            WHERE id = :id AND deleted_at IS NULL
            """.trimIndent()
        ).param("id", id)
            .param("count", pages.size)
            .param("language", language)
            .param("subject", subject?.take(MAX_SUBJECT)?.takeIf { it.isNotBlank() })
            .update()
    }

    /** Clears any pages so a failed document does not keep a partial extract. */
    fun markFailed(id: UUID, code: String, message: String) {
        val updated = jdbc.sql(
            """
            UPDATE document
            SET status = 'FAILED', page_count = NULL, error = CAST(:error AS jsonb)
            WHERE id = :id AND deleted_at IS NULL AND status IN ('RECEIVED', 'PROCESSING')
            """.trimIndent()
        ).param("id", id).param("error", errorJson(code, message)).update()
        if (updated == 1) deletePages(id)
    }

    /**
     * Used from onFinally when the handler did not already record a failure (cancel, or an exception
     * before it could). Does not overwrite a code the handler stored, such as OCR_NOT_AVAILABLE.
     */
    fun markFailedIfActive(id: UUID, code: String, message: String) {
        val updated = jdbc.sql(
            """
            UPDATE document
            SET status = 'FAILED', page_count = NULL, error = CAST(:error AS jsonb)
            WHERE id = :id AND deleted_at IS NULL AND status IN ('RECEIVED', 'PROCESSING')
            """.trimIndent()
        ).param("id", id).param("error", errorJson(code, message)).update()
        if (updated == 1) deletePages(id)
    }

    fun markOriginalDeleted(id: UUID) {
        jdbc.sql(
            """
            UPDATE document SET original_deleted_at = COALESCE(original_deleted_at, :now) WHERE id = :id
            """.trimIndent()
        ).param("id", id).param("now", clock.instant().toOffset()).update()
    }

    /** Drops page text and hides the row. A second call matches nothing. */
    fun softDelete(userId: UUID, id: UUID): Boolean {
        val updated = jdbc.sql(
            """
            UPDATE document SET deleted_at = :now
            WHERE id = :id AND user_id = :userId AND deleted_at IS NULL
            """.trimIndent()
        ).param("id", id).param("userId", userId).param("now", clock.instant().toOffset()).update()
        if (updated != 1) return false
        deletePages(id)
        deleteStudySets(userId, id)
        return true
    }

    private fun lockActive(id: UUID): Boolean = jdbc.sql(
        """
        SELECT 1 FROM document
        WHERE id = :id AND deleted_at IS NULL
        FOR UPDATE
        """.trimIndent()
    ).param("id", id).query(Int::class.java).optional().isPresent

    private fun replacePages(documentId: UUID, pages: List<PageInsert>) {
        deletePages(documentId)
        for (page in pages) {
            jdbc.sql(
                """
                INSERT INTO document_page (
                    document_id, page_no, text, extraction, language, legibility, unreadable, model
                ) VALUES (
                    :documentId, :pageNo, :text, :extraction, :language, :legibility, CAST(:unreadable AS jsonb), :model
                )
                """.trimIndent()
            ).param("documentId", documentId)
                .param("pageNo", page.pageNo)
                .param("text", page.text)
                .param("extraction", page.extraction.name)
                .param("language", page.language)
                .param("legibility", page.legibility)
                .param("unreadable", unreadableJson(page))
                .param("model", page.model)
                .update()
        }
    }

    private fun deletePages(documentId: UUID) {
        jdbc.sql("DELETE FROM document_page WHERE document_id = :id").param("id", documentId).update()
    }

    /** A study set cites whole documents. Removing one of them removes the set. */
    private fun deleteStudySets(userId: UUID, documentId: UUID) {
        jdbc.sql(
            """
            DELETE FROM study_set
            WHERE user_id = :userId
              AND document_ids @> ARRAY[CAST(:documentId AS uuid)]
            """.trimIndent()
        ).param("userId", userId).param("documentId", documentId.toString()).update()
    }

    private fun errorJson(code: String, message: String): String {
        val node = json.createObjectNode()
        node.put("code", code)
        node.put("message", message.take(500))
        return json.writeValueAsString(node)
    }

    private fun unreadableJson(page: PageInsert): String? {
        if (page.unreadableNotes.isNotEmpty()) {
            val array = json.createArrayNode()
            page.unreadableNotes.forEach { array.add(it) }
            return json.writeValueAsString(array)
        }
        val code = page.unreadableCode ?: return null
        val message = when (code) {
            "NO_TEXT_LAYER" -> "No text layer on this page"
            else -> code
        }
        return errorJson(code, message)
    }

    private fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private fun ResultSet.toDocument(): DocumentRecord = DocumentRecord(
        id = getObject("id", UUID::class.java),
        userId = getObject("user_id", UUID::class.java),
        title = getString("title"),
        sourceKind = SourceKind.valueOf(getString("source_kind")),
        status = DocumentStatus.valueOf(getString("status")),
        language = getString("language"),
        subject = getString("subject"),
        pageCount = getObject("page_count")?.let { (it as Number).toInt() },
        mime = getString("mime"),
        sizeBytes = getLong("size_bytes"),
        sha256 = getString("sha256"),
        originalDeletedAt = getObject("original_deleted_at", OffsetDateTime::class.java)?.toInstant(),
        error = getString("error")?.let { json.readTree(it) },
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
        deletedAt = getObject("deleted_at", OffsetDateTime::class.java)?.toInstant(),
    )

    private fun ResultSet.toPage(): PageRecord = PageRecord(
        pageNo = getInt("page_no"),
        text = getString("text"),
        extraction = Extraction.valueOf(getString("extraction")),
        language = getString("language"),
        legibility = getString("legibility"),
        unreadable = getString("unreadable")?.let { json.readTree(it) },
        model = getString("model"),
    )

    companion object {
        private const val MAX_SUBJECT = 200
        private val SELECT_DOC = """
            SELECT id, user_id, title, source_kind, status, language, subject, page_count, mime, size_bytes, sha256,
                   original_deleted_at, error::text AS error, created_at, deleted_at
            FROM document
        """.trimIndent()
    }
}
