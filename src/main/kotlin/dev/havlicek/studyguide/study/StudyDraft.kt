package dev.havlicek.studyguide.study

/**
 * Strict JSON the GENERATE call must return. Mutable beans so a mapper without the Kotlin module
 * can bind them. [toString] keeps the note text and the generated sentences out of logs.
 */
class StudyDraft {
    var sufficient: Boolean = false
    var insufficientReason: String = ""
    var title: String = ""
    var overview: String = ""
    var keyConcepts: List<DraftConcept> = emptyList()
    var quiz: List<DraftQuestion> = emptyList()

    override fun toString(): String = "StudyDraft(sufficient=$sufficient, concepts=${keyConcepts.size}, quiz=${quiz.size})"
}

class DraftConcept {
    var term: String = ""
    var definition: String = ""
    var chunkId: String = ""
    var quote: String = ""

    override fun toString(): String = "DraftConcept(termChars=${term.length}, quoteChars=${quote.length})"
}

class DraftQuestion {
    var question: String = ""
    var options: List<String> = emptyList()
    var correctIndex: Int = 0
    var explanation: String = ""
    var chunkId: String = ""
    var quote: String = ""

    override fun toString(): String = "DraftQuestion(options=${options.size}, correctIndex=$correctIndex, quoteChars=${quote.length})"
}
