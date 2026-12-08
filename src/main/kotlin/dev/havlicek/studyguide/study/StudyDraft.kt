package dev.havlicek.studyguide.study

/**
 * Strict JSON the GENERATE call must return. Non-null constructor parameters with no defaults, so
 * Spring AI's schema generator lists every property in `required` (OpenAI strict mode rejects a
 * schema that omits one). [toString] keeps the note text and the generated sentences out of logs.
 */
data class StudyDraft(
    val sufficient: Boolean,
    val insufficientReason: String,
    val title: String,
    val overview: String,
    val keyConcepts: List<DraftConcept>,
    val quiz: List<DraftQuestion>,
) {
    override fun toString(): String = "StudyDraft(sufficient=$sufficient, concepts=${keyConcepts.size}, quiz=${quiz.size})"
}

data class DraftConcept(
    val term: String,
    val definition: String,
    val chunkId: String,
    val quote: String,
) {
    override fun toString(): String = "DraftConcept(termChars=${term.length}, quoteChars=${quote.length})"
}

data class DraftQuestion(
    val question: String,
    val options: List<String>,
    val correctIndex: Int,
    val explanation: String,
    val chunkId: String,
    val quote: String,
) {
    override fun toString(): String = "DraftQuestion(options=${options.size}, correctIndex=$correctIndex, quoteChars=${quote.length})"
}

/** Strict JSON for a FLASHCARDS window. No default parameters: OpenAI strict mode requires every property. */
data class FlashcardDraft(
    val sufficient: Boolean,
    val insufficientReason: String,
    val title: String,
    val cards: List<FlashcardDraftCard>,
) {
    override fun toString(): String = "FlashcardDraft(sufficient=$sufficient, cards=${cards.size})"
}

data class FlashcardDraftCard(
    val front: String,
    val back: String,
    val chunkId: String,
    val quote: String,
) {
    override fun toString(): String = "FlashcardDraftCard(frontChars=${front.length}, quoteChars=${quote.length})"
}

/** Strict JSON for a TEST window. Each question type is its own object schema, and every property is required. */
data class TestDraft(
    val sufficient: Boolean,
    val insufficientReason: String,
    val title: String,
    val mcq: List<DraftQuestion>,
    val trueFalse: List<TrueFalseDraft>,
    val shortAnswer: List<ShortAnswerDraft>,
) {
    override fun toString(): String =
        "TestDraft(sufficient=$sufficient, mcq=${mcq.size}, trueFalse=${trueFalse.size}, shortAnswer=${shortAnswer.size})"
}

data class TrueFalseDraft(
    val question: String,
    val correct: Boolean,
    val explanation: String,
    val chunkId: String,
    val quote: String,
) {
    override fun toString(): String = "TrueFalseDraft(correct=$correct, quoteChars=${quote.length})"
}

data class ShortAnswerDraft(
    val question: String,
    val modelAnswer: String,
    val rubric: List<String>,
    val chunkId: String,
    val quote: String,
) {
    override fun toString(): String = "ShortAnswerDraft(rubric=${rubric.size}, quoteChars=${quote.length})"
}
