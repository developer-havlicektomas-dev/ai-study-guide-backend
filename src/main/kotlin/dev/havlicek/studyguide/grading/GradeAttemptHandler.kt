package dev.havlicek.studyguide.grading

import com.openai.errors.OpenAIServiceException
import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobHandler
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.study.StudySetStore
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** GRADE_ATTEMPT. One model call for the free-text answers that are not graded yet. */
@Component
class GradeAttemptHandler(
    private val attempts: AttemptStore,
    private val studySets: StudySetStore,
    private val grader: FreeTextGrader,
    private val json: JsonMapper,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override val types = setOf(JobType.GRADE_ATTEMPT)

    override fun handle(ctx: JobContext): JsonNode = try {
        grade(ctx)
    } catch (e: JobCancelledException) {
        throw e
    } catch (e: JobPermanentException) {
        throw e
    } catch (e: Exception) {
        if (!isPermanentProviderRejection(e)) throw e
        log.warn("grade job {} rejected by the provider (HTTP 400); not retrying", ctx.jobId)
        throw JobPermanentException("The AI provider rejected the grade request", "LLM_BAD_RESPONSE")
    }

    private fun grade(ctx: JobContext): JsonNode {
        val id = attemptId(ctx)
        val existing = attempts.find(id) ?: throw JobPermanentException("Attempt not found", "NOT_FOUND")
        if (existing.userId != ctx.userId) throw JobPermanentException("Attempt not found", "NOT_FOUND")
        if (existing.status == AttemptStatus.GRADED) return result(existing, 0)
        if (existing.status != AttemptStatus.GRADING) {
            throw JobPermanentException("Attempt is not waiting to be graded", "CONFLICT")
        }
        if (ctx.isCancelled()) throw JobCancelledException()
        val pending = pending(existing)
        if (pending.isEmpty()) {
            if (!attempts.markGradedFromAnswers(id)) throw IllegalStateException("grade could not be finalized")
            log.info("graded attempt={} job={} freeText=0", id, ctx.jobId)
            return result(attempts.find(id) ?: existing, 0)
        }
        ctx.progress(40, "grading ${pending.size} short answers")
        val language = studySets.findForUser(ctx.userId, existing.studySetId)?.language ?: "en"
        val grades = grader.grade(ctx.userId, plan(ctx), ctx.jobId, language, pending)
        var applied = 0
        for (grade in grades) {
            if (attempts.applyLlmGrade(id, grade)) applied++
        }
        if (!attempts.markGradedFromAnswers(id)) throw IllegalStateException("grade left an answer without a score")
        log.info("graded attempt={} job={} freeText={} applied={}", id, ctx.jobId, pending.size, applied)
        return result(attempts.find(id) ?: existing, pending.size)
    }

    private fun pending(attempt: AttemptRecord): List<PendingAnswer> {
        val answers = attempt.answers.associateBy { it.questionId }
        return attempt.questions.mapNotNull { question ->
            if (question.type != QuestionTypes.SHORT_ANSWER) return@mapNotNull null
            val answer = answers[question.id] ?: return@mapNotNull null
            if (answer.gradedBy != null) return@mapNotNull null
            val text = answer.response?.text?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            PendingAnswer(
                questionId = question.id,
                question = question.question,
                quote = question.quote,
                modelAnswer = question.modelAnswer,
                rubric = question.rubric,
                studentAnswer = text,
            )
        }
    }

    private fun attemptId(ctx: JobContext): UUID {
        val raw = ctx.payload.path("attemptId").asString("")
        if (raw.isBlank()) throw JobPermanentException("GRADE_ATTEMPT payload is missing attemptId")
        return runCatching { UUID.fromString(raw) }.getOrElse {
            throw JobPermanentException("GRADE_ATTEMPT payload has a bad attemptId")
        }
    }

    private fun plan(ctx: JobContext): Plan =
        runCatching { Plan.valueOf(ctx.payload.path("plan").asString("FREE")) }.getOrDefault(Plan.FREE)

    private fun result(attempt: AttemptRecord, freeText: Int): JsonNode = json.createObjectNode().apply {
        put("attemptId", attempt.id.toString())
        put("status", AttemptStatus.GRADED.name)
        put("freeText", freeText)
        attempt.score?.let { put("score", it.toPlainString()) }
    }
}

/** OpenAI 400 is the request, not a blip. Retrying it spends the same call again. */
private fun isPermanentProviderRejection(error: Throwable): Boolean {
    val chain = generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(12)
    return chain.any { it is OpenAIServiceException && it.statusCode() == 400 }
}
