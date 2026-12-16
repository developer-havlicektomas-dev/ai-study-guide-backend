package dev.havlicek.studyguide

import dev.havlicek.studyguide.grading.AttemptService
import dev.havlicek.studyguide.grading.AttemptStatus
import dev.havlicek.studyguide.grading.GradeAttemptHandler
import dev.havlicek.studyguide.jobs.ClaimedJob
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobFinalizer
import dev.havlicek.studyguide.jobs.JobStore
import dev.havlicek.studyguide.jobs.WriteOutcome
import dev.havlicek.studyguide.llm.DevBudgetGuardExtension
import dev.havlicek.studyguide.llm.LlmGuard
import dev.havlicek.studyguide.llm.assumeDevBudgetOpen
import dev.havlicek.studyguide.study.CitationView
import dev.havlicek.studyguide.study.StoredContent
import dev.havlicek.studyguide.study.StudyOptionsView
import dev.havlicek.studyguide.study.TestQuestionView
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.context.ActiveProfiles
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One Czech short answer through GRADE on luna. The wrong answer places the light phase in the stroma
 * and names glucose as its product. That must score below 0.3. Excluded from `./gradlew build`.
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
@SpringBootTest
@ActiveProfiles("test")
@ExtendWith(DevBudgetGuardExtension::class)
class GradeAttemptLiveTest(
    @Autowired private val attempts: AttemptService,
    @Autowired private val handler: GradeAttemptHandler,
    @Autowired private val jobs: JobStore,
    @Autowired private val finalizer: JobFinalizer,
    @Autowired private val guard: LlmGuard,
    @Autowired private val users: dev.havlicek.studyguide.auth.AppUserRepository,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val json: JsonMapper,
) {
    @BeforeEach
    fun skipWhenDevBudgetClosed() = assumeDevBudgetOpen(guard)

    @Test
    @Timeout(3, unit = TimeUnit.MINUTES)
    fun `a wrong czech light-phase answer scores below 0_3`() {
        val userId = users.upsertByFirebaseUid("live-attempt-" + UUID.randomUUID(), null)
        try {
            val setId = insertSet(userId)
            val started = attempts.start(userId, setId)
            val questionId = started.questions.single().id
            attempts.answer(userId, started.attemptId, questionId, dev.havlicek.studyguide.grading.AnswerRequest(text = WRONG))
            val request = MockHttpServletRequest()
            val finished = attempts.finish(userId, request, started.attemptId, null)
            val queued = finished as dev.havlicek.studyguide.grading.FinishResult.Accepted
            val jobId = queued.jobId
            val claimed = claim(jobId)
            val ctx = JobContext(claimed.id, claimed.userId, claimed.type, claimed.attempt, claimed.maxAttempts, claimed.payload, claimed.worker, jobs)
            val result = handler.handle(ctx)
            assertEquals(WriteOutcome.APPLIED, jobs.markSucceeded(claimed, result))
            finalizer.run(jobId)
            val view = attempts.get(userId, started.attemptId)
            assertEquals(AttemptStatus.GRADED.name, view.status)
            val score = view.questions.single().score ?: error("missing score")
            assertTrue(score < 0.3, "expected score < 0.3 but was $score; feedback=${view.questions.single().feedback}")
            assertEquals("INCORRECT", view.questions.single().verdict)
            assertEquals("LLM", view.questions.single().gradedBy)
            assertTrue(!view.questions.single().feedback.isNullOrBlank())
        } finally {
            jdbc.sql("DELETE FROM app_user WHERE id = :id").param("id", userId).update()
        }
    }

    private fun insertSet(userId: UUID): UUID {
        val id = UUID.randomUUID()
        val documentId = UUID.randomUUID()
        val quote = "Světelná fáze probíhá na thylakoidech: světlo štěpí vodu, uvolňuje se kyslík a vzniká ATP a NADPH."
        val content = StoredContent(
            title = "Fotosyntéza",
            test = listOf(
                TestQuestionView(
                    number = 1,
                    type = "SHORT_ANSWER",
                    question = QUESTION,
                    citation = CitationView(documentId, 1, NOTE.indexOf(quote), NOTE.indexOf(quote) + quote.length, quote),
                    modelAnswer = "Světelná fáze probíhá na thylakoidech chloroplastu. Štěpením vody vzniká kyslík a tvoří se ATP a NADPH.",
                    rubric = listOf(
                        "probíhá v thylakoidech",
                        "štěpení vody uvolňuje kyslík",
                        "vzniká ATP",
                        "vzniká NADPH",
                    ),
                ),
            ),
        )
        jdbc.sql(
            """
            INSERT INTO study_set (
                id, user_id, document_ids, kinds, options, status, content, language, language_source, answer_type
            ) VALUES (
                :id, :userId, CAST(:documentIds AS uuid[]), CAST(:kinds AS text[]), CAST(:options AS jsonb),
                'READY', CAST(:content AS jsonb), 'cs', 'request', 'grounded'
            )
            """.trimIndent()
        ).param("id", id)
            .param("userId", userId)
            .param("documentIds", "{$documentId}")
            .param("kinds", "{TEST}")
            .param("options", json.writeValueAsString(StudyOptionsView(quizSize = 1, difficulty = "MEDIUM", language = "cs")))
            .param("content", json.writeValueAsString(content))
            .update()
        return id
    }

    private fun claim(jobId: UUID): ClaimedJob {
        val updated = jdbc.sql(
            """
            UPDATE job
            SET status = 'RUNNING', locked_by = 'live-grade', locked_at = now(),
                started_at = COALESCE(started_at, now()), attempts = attempts + 1
            WHERE id = :id AND status = 'QUEUED'
            """.trimIndent()
        ).param("id", jobId).update()
        check(updated == 1) { "could not claim $jobId" }
        val job = jobs.find(jobId) ?: error("missing job")
        return ClaimedJob(job.id, job.userId, job.type, job.payload, job.attempts, job.maxAttempts, "live-grade")
    }

    companion object {
        const val QUESTION = "Co se děje ve světelné fázi fotosyntézy a kde probíhá?"
        const val WRONG = "Probíhá ve stromatu a vzniká tam glukóza a kyslík."
        val NOTE: String = """
            Fotosyntéza probíhá v chloroplastech zelených rostlin.
            Světelná fáze probíhá na thylakoidech: světlo štěpí vodu, uvolňuje se kyslík a vzniká ATP a NADPH.
            Temnostní fáze probíhá ve stromatu. V Calvinově cyklu se z oxidu uhličitého skládá glukóza.
        """.trimIndent()
    }
}
