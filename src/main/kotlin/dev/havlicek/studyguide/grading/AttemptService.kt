package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import dev.havlicek.studyguide.jobs.JobService
import dev.havlicek.studyguide.jobs.JobStore
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.plans.PlanGuard
import dev.havlicek.studyguide.plans.QuotaCounter
import dev.havlicek.studyguide.study.StudySetStore
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.UUID

sealed class FinishResult {
    data class Accepted(val attemptId: UUID, val jobId: UUID) : FinishResult()
    data class Graded(val view: AttemptView) : FinishResult()
}

@Service
class AttemptService(
    private val attempts: AttemptStore,
    private val studySets: StudySetStore,
    private val jobs: JobService,
    private val jobStore: JobStore,
    private val planGuard: PlanGuard,
    private val props: GradingProperties,
    private val json: JsonMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun start(userId: UUID, studySetId: UUID): StartedAttempt {
        val set = studySets.findForUser(userId, studySetId) ?: throw ApiException(ErrorCode.NOT_FOUND, "Study set not found")
        if (set.status != "READY") throw ApiException(ErrorCode.CONFLICT, "Study set is not ready")
        val content = set.content ?: throw ApiException(ErrorCode.UNPROCESSABLE, "This study set has no questions to attempt")
        val questions = QuestionBank.from(content)
        if (questions.isEmpty()) throw ApiException(ErrorCode.UNPROCESSABLE, "This study set has no questions to attempt")
        val id = UUID.randomUUID()
        val maxScore = BigDecimal(questions.size).setScale(4)
        attempts.insert(NewAttempt(id, userId, studySetId, questions, maxScore))
        log.info("started attempt={} studySet={} questions={}", id, studySetId, questions.size)
        return StartedAttempt(id, questions.map { it.toPrompt() })
    }

    fun get(userId: UUID, id: UUID): AttemptView {
        val row = attempts.findForUser(userId, id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Attempt not found")
        return toView(row)
    }

    @Transactional
    fun answer(userId: UUID, attemptId: UUID, questionId: UUID, body: AnswerRequest): SavedAnswer {
        val attempt = attempts.lockForUser(userId, attemptId) ?: throw ApiException(ErrorCode.NOT_FOUND, "Attempt not found")
        if (attempt.status != AttemptStatus.IN_PROGRESS) {
            throw ApiException(ErrorCode.CONFLICT, "This attempt is already finished")
        }
        val question = attempt.questions.find { it.id == questionId }
            ?: throw ApiException(ErrorCode.NOT_FOUND, "Question not found")
        val response = AnswerChecks.parse(question, body)
        attempts.saveResponse(attempt.id, question.id, response)
        log.info("saved answer attempt={} question={}", attempt.id, question.id)
        return SavedAnswer(question.id, response)
    }

    /**
     * Grades MCQ and true/false immediately. Free-text answers become one GRADE_ATTEMPT job.
     * The same Idempotency-Key returns the original 200 or 202 and does not grade again.
     * A second finish without that key is 409.
     */
    @Transactional
    fun finish(userId: UUID, request: HttpServletRequest, attemptId: UUID, idempotencyKey: String?): FinishResult {
        val key = normalizeKey(idempotencyKey)
        if (key != null) {
            attempts.lockIdempotency(userId, key)
            attempts.findByIdempotency(userId, key)?.let { existing ->
                if (existing.id != attemptId) throw ApiException(ErrorCode.CONFLICT, "Idempotency-Key is already used")
                return resultOf(existing)
            }
            if (jobStore.findIdByIdempotency(userId, key) != null) {
                throw ApiException(ErrorCode.CONFLICT, "Idempotency-Key is already used")
            }
        }
        val attempt = attempts.lockForUser(userId, attemptId) ?: throw ApiException(ErrorCode.NOT_FOUND, "Attempt not found")
        if (attempt.status != AttemptStatus.IN_PROGRESS) {
            if (key != null && attempt.idempotencyKey == key) return resultOf(attempt)
            throw ApiException(ErrorCode.CONFLICT, "This attempt is already finished")
        }
        val set = studySets.findForUser(userId, attempt.studySetId)
        val language = set?.language ?: "en"
        val answersById = attempt.answers.associateBy { it.questionId }
        val writes = ArrayList<AnswerWrite>(attempt.questions.size)
        var freeText = 0
        var deterministicScore = BigDecimal.ZERO.setScale(4)
        for (question in attempt.questions) {
            val response = answersById[question.id]?.response
            if (question.type == QuestionTypes.SHORT_ANSWER && response?.text?.isNotBlank() == true) {
                freeText++
                writes += AnswerWrite(question.id, response, null, null, null, emptyList(), null)
            } else {
                val score = when (question.type) {
                    QuestionTypes.MCQ -> Scores.mcq(response?.selectedOptionIndex, question.correctIndex)
                    QuestionTypes.TRUE_FALSE -> Scores.trueFalse(response?.value, question.correct)
                    else -> Verdicts.ZERO
                }
                val verdict = Verdicts.of(score, props.correctAt, props.partialAt)
                val feedback = feedbackFor(question, response, language)
                writes += AnswerWrite(question.id, response, score, verdict, feedback, emptyList(), GradedBy.DETERMINISTIC)
                deterministicScore = deterministicScore.add(score)
            }
        }
        attempts.writeAnswers(attempt.id, writes)
        if (freeText == 0) {
            val closed = attempts.markGradedNow(attempt.id, userId, deterministicScore, key)
            if (!closed) throw ApiException(ErrorCode.CONFLICT, "This attempt is already finished")
            log.info("finished attempt={} studySet={} status=GRADED questions={} freeText=0", attempt.id, attempt.studySetId, attempt.questions.size)
            val fresh = attempts.findForUser(userId, attempt.id) ?: throw ApiException(ErrorCode.NOT_FOUND, "Attempt not found")
            return FinishResult.Graded(toView(fresh))
        }
        val plan = planGuard.resolve(userId, request)
        val ticket = planGuard.open(userId, request, plan, emptySet(), QuotaCounter.GRADE, 1)
        val payload = json.createObjectNode()
        payload.put("attemptId", attempt.id.toString())
        payload.put("plan", plan.name)
        ticket.writeOn(payload)
        val jobId = try {
            jobs.enqueue(userId, JobType.GRADE_ATTEMPT, payload, key)
        } catch (e: Exception) {
            ticket.release()
            throw e
        }
        val queued = attempts.markGrading(attempt.id, userId, jobId, key)
        if (!queued) {
            ticket.release()
            throw ApiException(ErrorCode.CONFLICT, "This attempt is already finished")
        }
        log.info(
            "finished attempt={} studySet={} status=GRADING questions={} freeText={} job={}",
            attempt.id, attempt.studySetId, attempt.questions.size, freeText, jobId,
        )
        return FinishResult.Accepted(attempt.id, jobId)
    }

    private fun resultOf(attempt: AttemptRecord): FinishResult =
        if (attempt.jobId != null) FinishResult.Accepted(attempt.id, attempt.jobId)
        else FinishResult.Graded(toView(attempt))

    private fun feedbackFor(question: StoredQuestion, response: AnswerBody?, language: String): String {
        if (question.explanation.isNotBlank()) return question.explanation
        if (response == null || (question.type == QuestionTypes.SHORT_ANSWER && response.text.isNullOrBlank())) {
            return if (language == "cs") "Otázka zůstala bez odpovědi." else "No answer was given."
        }
        return ""
    }

    private fun normalizeKey(raw: String?): String? {
        val key = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (key.length > JobService.MAX_IDEMPOTENCY_KEY) {
            throw IllegalArgumentException("Idempotency-Key must be at most ${JobService.MAX_IDEMPOTENCY_KEY} characters")
        }
        return key
    }

    private fun toView(attempt: AttemptRecord): AttemptView {
        val revealed = attempt.status == AttemptStatus.GRADED
        val answers = attempt.answers.associateBy { it.questionId }
        return AttemptView(
            id = attempt.id,
            studySetId = attempt.studySetId,
            status = attempt.status.name,
            score = attempt.score?.takeIf { revealed }?.let(Verdicts::wire),
            maxScore = Verdicts.wire(attempt.maxScore),
            questions = attempt.questions.map { question -> toQuestion(question, answers[question.id], revealed) },
            startedAt = attempt.startedAt,
            finishedAt = attempt.finishedAt,
            gradedAt = attempt.gradedAt,
            jobId = attempt.jobId,
        )
    }

    private fun toQuestion(question: StoredQuestion, answer: StoredAnswer?, revealed: Boolean): AttemptQuestionView {
        val mcq = question.type == QuestionTypes.MCQ
        val trueFalse = question.type == QuestionTypes.TRUE_FALSE
        val shortAnswer = question.type == QuestionTypes.SHORT_ANSWER
        return AttemptQuestionView(
            id = question.id,
            number = question.number,
            type = question.type,
            question = question.question,
            options = question.options.takeIf { mcq && it.isNotEmpty() },
            response = answer?.response,
            correctIndex = question.correctIndex.takeIf { revealed && mcq },
            correct = question.correct.takeIf { revealed && trueFalse },
            explanation = question.explanation.takeIf { revealed && it.isNotBlank() && !shortAnswer },
            modelAnswer = question.modelAnswer.takeIf { revealed && shortAnswer && it.isNotBlank() },
            rubric = question.rubric.takeIf { revealed && shortAnswer },
            score = answer?.score?.takeIf { revealed }?.let(Verdicts::wire),
            verdict = answer?.verdict?.takeIf { revealed }?.name,
            feedback = answer?.feedback?.takeIf { revealed && it.isNotBlank() },
            missingPoints = answer?.missingPoints?.takeIf { revealed },
            gradedBy = answer?.gradedBy?.takeIf { revealed }?.name,
        )
    }

    private fun StoredQuestion.toPrompt() = QuestionPrompt(
        id = id,
        number = number,
        type = type,
        question = question,
        options = options.takeIf { type == QuestionTypes.MCQ && it.isNotEmpty() },
    )
}
