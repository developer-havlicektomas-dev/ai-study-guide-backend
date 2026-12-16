package dev.havlicek.studyguide.grading

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

data class NewAttempt(
    val id: UUID,
    val userId: UUID,
    val studySetId: UUID,
    val questions: List<StoredQuestion>,
    val maxScore: BigDecimal,
)

/** One answer row written when the student finishes. Null score means the LLM still has to grade it. */
data class AnswerWrite(
    val questionId: UUID,
    val response: AnswerBody?,
    val score: BigDecimal?,
    val verdict: Verdict?,
    val feedback: String?,
    val missingPoints: List<String>,
    val gradedBy: GradedBy?,
)

data class LlmGradeWrite(
    val questionId: UUID,
    val score: BigDecimal,
    val verdict: Verdict,
    val feedback: String,
    val missingPoints: List<String>,
)

@Repository
@Transactional
class AttemptStore(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    fun insert(row: NewAttempt) {
        jdbc.sql(
            """
            INSERT INTO quiz_attempt (id, user_id, study_set_id, status, max_score, questions, started_at)
            VALUES (:id, :userId, :studySetId, 'IN_PROGRESS', :maxScore, CAST(:questions AS jsonb), :now)
            """.trimIndent()
        ).param("id", row.id)
            .param("userId", row.userId)
            .param("studySetId", row.studySetId)
            .param("maxScore", row.maxScore)
            .param("questions", json.writeValueAsString(QuestionSnapshot(row.questions)))
            .param("now", clock.instant().toOffset())
            .update()
    }

    fun findForUser(userId: UUID, id: UUID): AttemptRecord? = load("$SELECT WHERE id = :id AND user_id = :userId") {
        it.param("id", id).param("userId", userId)
    }

    fun find(id: UUID): AttemptRecord? = load("$SELECT WHERE id = :id") { it.param("id", id) }

    fun findByIdempotency(userId: UUID, key: String): AttemptRecord? =
        load("$SELECT WHERE user_id = :userId AND idempotency_key = :key") {
            it.param("userId", userId).param("key", key)
        }

    /**
     * Serializes two finishes that share an Idempotency-Key until this transaction ends.
     * The second caller then sees the row the first one committed.
     */
    fun lockIdempotency(userId: UUID, key: String) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:userId), hashtext(:key)) IS NULL")
            .param("userId", userId.toString())
            .param("key", key)
            .query()
            .listOfRows()
    }

    /** Row lock. The caller must already be inside a transaction, or the lock ends with this statement. */
    fun lockForUser(userId: UUID, id: UUID): AttemptRecord? = load(
        "$SELECT WHERE id = :id AND user_id = :userId FOR UPDATE"
    ) { it.param("id", id).param("userId", userId) }

    fun saveResponse(attemptId: UUID, questionId: UUID, response: AnswerBody) {
        jdbc.sql(
            """
            INSERT INTO attempt_answer (id, attempt_id, question_id, response)
            VALUES (:id, :attemptId, :questionId, CAST(:response AS jsonb))
            ON CONFLICT ON CONSTRAINT attempt_answer_attempt_question_uq
            DO UPDATE SET response = EXCLUDED.response
            """.trimIndent()
        ).param("id", UUID.randomUUID())
            .param("attemptId", attemptId)
            .param("questionId", questionId)
            .param("response", json.writeValueAsString(response))
            .update()
    }

    fun writeAnswers(attemptId: UUID, rows: List<AnswerWrite>) {
        for (row in rows) {
            jdbc.sql(
                """
                INSERT INTO attempt_answer (
                    id, attempt_id, question_id, response, score, verdict, feedback, graded_by
                ) VALUES (
                    :id, :attemptId, :questionId, CAST(:response AS jsonb), :score, :verdict,
                    CAST(:feedback AS jsonb), :gradedBy
                )
                ON CONFLICT ON CONSTRAINT attempt_answer_attempt_question_uq
                DO UPDATE SET
                    response = EXCLUDED.response,
                    score = EXCLUDED.score,
                    verdict = EXCLUDED.verdict,
                    feedback = EXCLUDED.feedback,
                    graded_by = EXCLUDED.graded_by
                """.trimIndent()
            ).param("id", UUID.randomUUID())
                .param("attemptId", attemptId)
                .param("questionId", row.questionId)
                .param("response", row.response?.let { json.writeValueAsString(it) })
                .param("score", row.score)
                .param("verdict", row.verdict?.name)
                .param("feedback", feedbackJson(row.feedback, row.missingPoints))
                .param("gradedBy", row.gradedBy?.name)
                .update()
        }
    }

    /** False when this answer was already graded. A retry must not overwrite it. */
    fun applyLlmGrade(attemptId: UUID, grade: LlmGradeWrite): Boolean = jdbc.sql(
        """
        UPDATE attempt_answer
        SET score = :score, verdict = :verdict, feedback = CAST(:feedback AS jsonb), graded_by = 'LLM'
        WHERE attempt_id = :attemptId AND question_id = :questionId AND graded_by IS NULL
        """.trimIndent()
    ).param("attemptId", attemptId)
        .param("questionId", grade.questionId)
        .param("score", grade.score)
        .param("verdict", grade.verdict.name)
        .param("feedback", feedbackJson(grade.feedback, grade.missingPoints))
        .update() == 1

    /** False when the row was not IN_PROGRESS. The job insert in the same transaction rolls back with it. */
    fun markGrading(id: UUID, userId: UUID, jobId: UUID, idempotencyKey: String?): Boolean = jdbc.sql(
        """
        UPDATE quiz_attempt
        SET status = 'GRADING', finished_at = :now, job_id = :jobId, idempotency_key = :key
        WHERE id = :id AND user_id = :userId AND status = 'IN_PROGRESS'
        """.trimIndent()
    ).param("id", id)
        .param("userId", userId)
        .param("jobId", jobId)
        .param("key", idempotencyKey)
        .param("now", clock.instant().toOffset())
        .update() == 1

    fun markGradedNow(id: UUID, userId: UUID, score: BigDecimal, idempotencyKey: String?): Boolean {
        val now = clock.instant().toOffset()
        return jdbc.sql(
            """
            UPDATE quiz_attempt
            SET status = 'GRADED', score = :score, finished_at = :now, graded_at = :now, idempotency_key = :key
            WHERE id = :id AND user_id = :userId AND status = 'IN_PROGRESS'
            """.trimIndent()
        ).param("id", id)
            .param("userId", userId)
            .param("score", score)
            .param("key", idempotencyKey)
            .param("now", now)
            .update() == 1
    }

    /**
     * Sums the answer scores. Stays GRADING when any answer still has a null score,
     * so a partial write cannot publish a total.
     */
    fun markGradedFromAnswers(id: UUID): Boolean {
        val now = clock.instant().toOffset()
        return jdbc.sql(
            """
            UPDATE quiz_attempt
            SET status = 'GRADED',
                score = (
                    SELECT COALESCE(SUM(score), 0) FROM attempt_answer WHERE attempt_id = quiz_attempt.id
                ),
                graded_at = :now
            WHERE id = :id
              AND status = 'GRADING'
              AND NOT EXISTS (
                  SELECT 1 FROM attempt_answer WHERE attempt_id = quiz_attempt.id AND score IS NULL
              )
            """.trimIndent()
        ).param("id", id).param("now", now).update() == 1
    }

    /** A failed or cancelled grade job. A GRADED row is left as it is. */
    fun markFailedIfGrading(id: UUID) {
        jdbc.sql(
            """
            UPDATE quiz_attempt SET status = 'FAILED'
            WHERE id = :id AND status = 'GRADING'
            """.trimIndent()
        ).param("id", id).update()
    }

    private fun feedbackJson(text: String?, missingPoints: List<String>): String? {
        if (text == null && missingPoints.isEmpty()) return null
        return json.writeValueAsString(FeedbackDoc(text.orEmpty(), missingPoints))
    }

    private fun load(sql: String, bind: (org.springframework.jdbc.core.simple.JdbcClient.StatementSpec) -> Unit): AttemptRecord? {
        val spec = jdbc.sql(sql)
        bind(spec)
        val header = spec.query { rs, _ -> rs.toHeader() }.optional().orElse(null) ?: return null
        return header.copy(answers = answers(header.id))
    }

    private fun ResultSet.toHeader(): AttemptRecord {
        val snapshot = json.readValue(getString("questions"), QuestionSnapshot::class.java)
        return AttemptRecord(
            id = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            studySetId = getObject("study_set_id", UUID::class.java),
            status = AttemptStatus.valueOf(getString("status")),
            score = getBigDecimal("score"),
            maxScore = getBigDecimal("max_score"),
            questions = snapshot.questions,
            answers = emptyList(),
            jobId = getObject("job_id", UUID::class.java),
            startedAt = getObject("started_at", OffsetDateTime::class.java).toInstant(),
            finishedAt = getObject("finished_at", OffsetDateTime::class.java)?.toInstant(),
            gradedAt = getObject("graded_at", OffsetDateTime::class.java)?.toInstant(),
            idempotencyKey = getString("idempotency_key"),
        )
    }

    private fun answers(attemptId: UUID): List<StoredAnswer> = jdbc.sql(
        """
        SELECT question_id, response::text AS response, score, verdict, feedback::text AS feedback, graded_by
        FROM attempt_answer WHERE attempt_id = :id
        """.trimIndent()
    ).param("id", attemptId).query { rs, _ ->
        val feedback = rs.getString("feedback")?.let { json.readValue(it, FeedbackDoc::class.java) }
        StoredAnswer(
            questionId = rs.getObject("question_id", UUID::class.java),
            response = rs.getString("response")?.let { json.readValue(it, AnswerBody::class.java) },
            score = rs.getBigDecimal("score"),
            verdict = rs.getString("verdict")?.let { Verdict.valueOf(it) },
            feedback = feedback?.text,
            missingPoints = feedback?.missingPoints.orEmpty(),
            gradedBy = rs.getString("graded_by")?.let { GradedBy.valueOf(it) },
        )
    }.list()

    private fun Instant.toOffset(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    companion object {
        private val SELECT = """
            SELECT id, user_id, study_set_id, status, score, max_score, questions::text AS questions,
                   job_id, started_at, finished_at, graded_at, idempotency_key
            FROM quiz_attempt
        """.trimIndent()
    }
}
