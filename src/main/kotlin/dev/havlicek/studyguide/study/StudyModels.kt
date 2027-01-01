package dev.havlicek.studyguide.study

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

enum class StudyKind { EXPLANATION, QUIZ, FLASHCARDS, TEST }

enum class DropKind { CONCEPT, QUIZ, FLASHCARD, MCQ, TRUE_FALSE, SHORT_ANSWER }

enum class DropReason { BAD_OPTIONS, QUOTE_NOT_FOUND, INJECTION_LINE, DUPLICATE }

/** How many questions of each TEST type the user asked for. The generator asks about 25% more. */
data class TestCounts(val mcq: Int, val trueFalse: Int, val shortAnswer: Int) {
    val total: Int get() = mcq + trueFalse + shortAnswer

    companion object {
        /** Spread [total] across the three types. The remainder goes to MCQ, then true/false. */
        fun mix(total: Int): TestCounts {
            val base = total / 3
            val rem = total % 3
            return TestCounts(
                mcq = base + if (rem >= 1) 1 else 0,
                trueFalse = base + if (rem >= 2) 1 else 0,
                shortAnswer = base,
            )
        }
    }
}

/** About 25% extra items, rounded up, so a few dropped quotes can still fill the request. */
internal fun withExtra(count: Int): Int = if (count <= 0) 0 else count + (count + 3) / 4

/** One page the generator may quote. [toString] omits [text]. */
data class PageSource(
    val documentId: UUID,
    val documentOrdinal: Int,
    val pageNo: Int,
    val text: String,
    val title: String?,
) {
    override fun toString(): String = "PageSource(documentId=$documentId, pageNo=$pageNo, chars=${text.length})"
}

/** A [NoteChunk] plus the page it was cut from. [start] and [end] are offsets into that page. */
data class StudyChunk(
    val id: String,
    val documentId: UUID,
    val pageNo: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val pageText: String,
) {
    override fun toString(): String = "StudyChunk(id=$id, pageNo=$pageNo, chars=${text.length})"

    fun toNoteChunk(): NoteChunk = NoteChunk(id, start, end, text)
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CitationView(
    val documentId: UUID,
    val pageNo: Int,
    val start: Int,
    val end: Int,
    val quote: String,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ConceptView(
    val term: String,
    val definition: String,
    val citation: CitationView,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ExplanationView(
    val text: String,
    val basis: String,
    val label: String? = null,
    val keyConcepts: List<ConceptView> = emptyList(),
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class QuizView(
    val number: Int,
    val question: String,
    val options: List<String>,
    val correctIndex: Int,
    val explanation: String,
    val citation: CitationView,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class FlashcardView(
    val front: String,
    val back: String,
    val citation: CitationView,
)

/**
 * One TEST question. MCQ reuses the quiz shape (options, correctIndex, explanation). TRUE_FALSE carries
 * [correct]. SHORT_ANSWER carries [modelAnswer] and [rubric]. Unused fields are omitted.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class TestQuestionView(
    val number: Int,
    val type: String,
    val question: String,
    val citation: CitationView,
    val options: List<String>? = null,
    val correctIndex: Int? = null,
    val explanation: String? = null,
    val correct: Boolean? = null,
    val modelAnswer: String? = null,
    val rubric: List<String>? = null,
)

data class DroppedView(
    val kind: String,
    val text: String,
    val reason: String,
)

data class ValidationView(
    val requested: Int,
    val returned: Int,
    val asked: Int,
    val dropped: List<DroppedView>,
    val droppedCount: Int,
    val windows: Int,
    val chunks: Int,
)

data class StoredContent(
    val title: String,
    val explanation: ExplanationView? = null,
    val quiz: List<QuizView> = emptyList(),
    val flashcards: List<FlashcardView> = emptyList(),
    val test: List<TestQuestionView> = emptyList(),
)

data class StudyOptionsView(
    val quizSize: Int,
    val difficulty: String,
    val language: String,
    val flashcardCount: Int = 0,
    val mcqCount: Int = 0,
    val trueFalseCount: Int = 0,
    val shortAnswerCount: Int = 0,
)

/**
 * What one generation produced. [toString] is counts only: the explanation and the quiz stay out of logs.
 */
data class StudyGeneration(
    val title: String,
    val answerType: String,
    val explanation: ExplanationView?,
    val quiz: List<QuizView>,
    val validation: ValidationView,
    val model: String?,
    val effort: String?,
    val flashcards: List<FlashcardView> = emptyList(),
    val test: List<TestQuestionView> = emptyList(),
) {
    override fun toString(): String =
        "StudyGeneration(answerType=$answerType, quiz=${quiz.size}, flashcards=${flashcards.size}, test=${test.size}, concepts=${explanation?.keyConcepts?.size ?: 0}, dropped=${validation.droppedCount})"
}

/**
 * Checked by the generator between windows. [cancelled] is read on the window threads and on the caller thread.
 * [label] is `window`, `flashcards` or `test`, so a progress row says which pass it belongs to.
 */
class StudyProgress(
    private val cancelled: () -> Boolean = { false },
    private val onWindow: (label: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
) {
    fun cancelled(): Boolean = cancelled.invoke()

    fun windowDone(label: String, done: Int, total: Int) = onWindow(label, done, total)
}
