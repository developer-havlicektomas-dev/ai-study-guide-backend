package dev.havlicek.studyguide.study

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

data class NewStudySet(
    val id: UUID,
    val userId: UUID,
    val documentIds: List<UUID>,
    val kinds: List<String>,
    val options: StudyOptionsView,
    val language: String,
    val languageSource: String,
    val idempotencyKey: String?,
)

data class StudySetRecord(
    val id: UUID,
    val userId: UUID,
    val jobId: UUID?,
    val documentIds: List<UUID>,
    val kinds: List<String>,
    val options: StudyOptionsView,
    val status: String,
    val content: StoredContent?,
    val validation: ValidationView?,
    val model: String?,
    val effort: String?,
    val language: String,
    val languageSource: String,
    val answerType: String?,
    val error: JsonNode?,
    val createdAt: Instant,
    val finishedAt: Instant?,
)

@Repository
@Transactional
class StudySetStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    /** False when this user already has a row for [NewStudySet.idempotencyKey]. */
    fun insert(row: NewStudySet): Boolean {
        val now = clock.instant().toOffset()
        val updated = jdbc.sql(
            """
            INSERT INTO study_set (
                id, user_id, document_ids, kinds, options, status, language, language_source,
                idempotency_key, created_at, updated_at
            ) VALUES (
                :id, :userId, CAST(:documentIds AS uuid[]), CAST(:kinds AS text[]), CAST(:options AS jsonb),
                'QUEUED', :language, :source, :idempotencyKey, :now, :now
            )
            ON CONFLICT ON CONSTRAINT study_set_user_idempotency_uq DO NOTHING
            """.trimIndent()
        ).param("id", row.id)
            .param("userId", row.userId)
            .param("documentIds", uuidArray(row.documentIds))
            .param("kinds", textArray(row.kinds))
            .param("options", json.writeValueAsString(row.options))
            .param("language", row.language)
            .param("source", row.languageSource)
            .param("idempotencyKey", row.idempotencyKey)
            .param("now", now)
            .update()
        return updated == 1
    }

    fun attachJob(id: UUID, jobId: UUID) {
        val updated = jdbc.sql(
            """
            UPDATE study_set SET job_id = :jobId, updated_at = :now
            WHERE id = :id AND job_id IS NULL
            """.trimIndent()
        ).param("id", id).param("jobId", jobId).param("now", clock.instant().toOffset()).update()
        check(updated == 1) { "study set $id was not waiting for a job" }
    }

    fun findForUser(userId: UUID, id: UUID): StudySetRecord? = jdbc.sql("$SELECT WHERE id = :id AND user_id = :userId")
        .param("id", id).param("userId", userId).query { rs, _ -> rs.toRecord() }.optional().orElse(null)

    fun findByIdempotency(userId: UUID, key: String): StudySetRecord? = jdbc.sql(
        "$SELECT WHERE user_id = :userId AND idempotency_key = :key"
    ).param("userId", userId).param("key", key).query { rs, _ -> rs.toRecord() }.optional().orElse(null)

    fun markRunning(id: UUID, userId: UUID): Boolean = jdbc.sql(
        """
        UPDATE study_set SET status = 'RUNNING', updated_at = :now
        WHERE id = :id AND user_id = :userId AND status IN ('QUEUED', 'RUNNING')
        """.trimIndent()
    ).param("id", id).param("userId", userId).param("now", clock.instant().toOffset()).update() == 1

    /** False when the row was deleted or is no longer open. Does not overwrite a finished set. */
    fun saveReady(id: UUID, userId: UUID, generation: StudyGeneration): Boolean {
        val content = StoredContent(
            title = generation.title,
            explanation = generation.explanation,
            quiz = generation.quiz,
            flashcards = generation.flashcards,
            test = generation.test,
        )
        val now = clock.instant().toOffset()
        return jdbc.sql(
            """
            UPDATE study_set
            SET status = 'READY',
                content = CAST(:content AS jsonb),
                validation = CAST(:validation AS jsonb),
                answer_type = :answerType,
                model = :model,
                effort = :effort,
                error = NULL,
                updated_at = :now,
                finished_at = :now
            WHERE id = :id AND user_id = :userId AND status IN ('QUEUED', 'RUNNING')
            """.trimIndent()
        ).param("id", id)
            .param("userId", userId)
            .param("content", json.writeValueAsString(content))
            .param("validation", json.writeValueAsString(generation.validation))
            .param("answerType", generation.answerType)
            .param("model", generation.model)
            .param("effort", generation.effort)
            .param("now", now)
            .update() == 1
    }

    /** Terminal failure or cancel. A READY row is left as it is. */
    fun markFailedIfOpen(id: UUID, error: JsonNode) {
        jdbc.sql(
            """
            UPDATE study_set
            SET status = 'FAILED', error = CAST(:error AS jsonb), updated_at = :now, finished_at = :now
            WHERE id = :id AND status IN ('QUEUED', 'RUNNING')
            """.trimIndent()
        ).param("id", id).param("error", json.writeValueAsString(error)).param("now", clock.instant().toOffset()).update()
    }

    private fun uuidArray(ids: List<UUID>): String = ids.joinToString(",", "{", "}")

    private fun textArray(values: List<String>): String = values.joinToString(",", "{", "}") { "\"$it\"" }

    private fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private fun ResultSet.toRecord(): StudySetRecord = StudySetRecord(
        id = getObject("id", UUID::class.java),
        userId = getObject("user_id", UUID::class.java),
        jobId = getObject("job_id", UUID::class.java),
        documentIds = uuids("document_ids"),
        kinds = texts("kinds"),
        options = json.readValue(getString("options"), StudyOptionsView::class.java),
        status = getString("status"),
        content = getString("content")?.let { json.readValue(it, StoredContent::class.java) },
        validation = getString("validation")?.let { json.readValue(it, ValidationView::class.java) },
        model = getString("model"),
        effort = getString("effort"),
        language = getString("language"),
        languageSource = getString("language_source"),
        answerType = getString("answer_type"),
        error = getString("error")?.let { json.readTree(it) },
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
        finishedAt = getObject("finished_at", OffsetDateTime::class.java)?.toInstant(),
    )

    private fun ResultSet.uuids(column: String): List<UUID> {
        val array = getArray(column) ?: return emptyList()
        return (array.array as Array<*>).map { value ->
            when (value) {
                is UUID -> value
                else -> UUID.fromString(value.toString())
            }
        }
    }

    private fun ResultSet.texts(column: String): List<String> {
        val array = getArray(column) ?: return emptyList()
        return (array.array as Array<*>).map { it.toString() }
    }

    companion object {
        private val SELECT = """
            SELECT id, user_id, job_id, document_ids, kinds, options::text AS options, status,
                   content::text AS content, validation::text AS validation, model, effort, language,
                   language_source, answer_type, error::text AS error, created_at, finished_at
            FROM study_set
        """.trimIndent()
    }
}
