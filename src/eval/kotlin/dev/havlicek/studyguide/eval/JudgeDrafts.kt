package dev.havlicek.studyguide.eval

/**
 * Strict JSON for the fixed judge. No default parameters and no nullable fields, so the Responses
 * schema lists every property as required. The same shape is used for every answer model.
 */
data class FactJudgeDraft(val facts: List<FactJudgeItem>)

data class FactJudgeItem(val index: Int, val stated: Boolean)

data class QuizJudgeDraft(
    val correctAnswerKey: Int,
    val unambiguous: Int,
    val groundedInNotes: Int,
    val distractorPlausibility: Int,
    val languageLevelFit: Int,
)

data class SupportJudgeDraft(val answers: List<SupportJudgeItem>)

data class SupportJudgeItem(val index: Int, val supported: Boolean)
