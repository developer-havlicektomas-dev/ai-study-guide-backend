package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.study.StudyLanguage
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/** One GRADE call for every still-ungraded free-text answer. The verdict is applied in code. */
@Component
class FreeTextGrader(
    private val gateway: LlmGateway,
    private val props: GradingProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun grade(userId: UUID, plan: Plan, jobId: UUID?, language: String, pending: List<PendingAnswer>): List<LlmGradeWrite> {
        if (pending.isEmpty()) return emptyList()
        val outputLanguage = StudyLanguage.languageName(language)
        log.info("grade user={} job={} freeText={} language={}", userId, jobId, pending.size, language)
        val result = gateway.structured(
            LlmRequest(
                userId = userId,
                plan = plan,
                job = LlmJob.GRADE,
                userText = GradingPrompts.grade(outputLanguage, GradingPrompts.items(pending), pending.size),
                systemText = GradingPrompts.system(outputLanguage),
                jobId = jobId,
            ),
            GradeDraft::class.java,
        )
        val draft = result.entity ?: error("Model returned no grades")
        val byId = draft.answers.groupBy { it.questionId }
        val missing = pending.filter { byId[it.questionId.toString()].isNullOrEmpty() }
        if (missing.isNotEmpty()) error("Model omitted ${missing.size} grade(s)")
        return pending.map { answer ->
            val raw = byId.getValue(answer.questionId.toString()).first()
            val score = Verdicts.clamp(raw.score)
            LlmGradeWrite(
                questionId = answer.questionId,
                score = score,
                verdict = Verdicts.of(score, props.correctAt, props.partialAt),
                feedback = raw.feedback.trim().take(MAX_FEEDBACK),
                missingPoints = raw.missingPoints.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_POINTS)
                    .map { it.take(MAX_POINT_CHARS) },
            )
        }
    }

    companion object {
        private const val MAX_FEEDBACK = 1_200
        private const val MAX_POINTS = 12
        private const val MAX_POINT_CHARS = 300
    }
}
