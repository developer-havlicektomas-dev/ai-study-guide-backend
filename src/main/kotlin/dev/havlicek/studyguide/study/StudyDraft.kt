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
