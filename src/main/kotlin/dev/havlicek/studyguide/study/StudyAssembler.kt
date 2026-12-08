package dev.havlicek.studyguide.study

import java.util.UUID

/**
 * Turns model drafts into a study set whose every quote is an exact slice of a stored page.
 * Items that fail the checks are listed in [ValidationView.dropped] and are not returned.
 */
object StudyAssembler {
    private const val TEXT_LIMIT = 80

    fun assemble(
        studySetId: UUID,
        pages: List<PageSource>,
        chunks: List<StudyChunk>,
        drafts: List<StudyDraft>,
        windows: Int,
        asked: Int,
        quizSize: Int,
        wantQuiz: Boolean,
        wantExplanation: Boolean,
    ): StudyGeneration {
        val dropped = mutableListOf<DroppedView>()
        val concepts = if (wantExplanation) concepts(pages, chunks, drafts, dropped) else emptyList()
        val quiz = if (wantQuiz) quiz(studySetId, pages, chunks, drafts, quizSize, dropped) else emptyList()
        val requested = if (wantQuiz) quizSize else 0
        val title = drafts.firstNotNullOfOrNull { it.title.trim().takeIf(String::isNotEmpty) }
            ?: StudyMaterials.materialTitle(pages).ifBlank { "Study set" }
        val overview = drafts.joinToString("\n\n") { it.overview.trim() }.trim()
        val explanation = if (wantExplanation && (overview.isNotEmpty() || concepts.isNotEmpty())) {
            ExplanationView(text = overview, basis = NOTES, keyConcepts = concepts)
        } else {
            null
        }
        val answerType = if (!wantQuiz || quiz.size == quizSize) GROUNDED else PARTIAL
        return StudyGeneration(
            title = title,
            answerType = answerType,
            explanation = explanation,
            quiz = quiz,
            validation = validation(requested, quiz.size, asked, dropped, windows, chunks.size),
            model = null,
            effort = null,
        )
    }

    private fun concepts(
        pages: List<PageSource>,
        chunks: List<StudyChunk>,
        drafts: List<StudyDraft>,
        dropped: MutableList<DroppedView>,
    ): List<ConceptView> {
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<ConceptView>()
        for (concept in drafts.flatMap { it.keyConcepts }) {
            val term = concept.term.trim()
            val definition = concept.definition.trim()
            val key = StudyShuffle.normalize(term)
            val located = locate(pages, chunks, concept.chunkId, concept.quote)
            val reason = when {
                term.isEmpty() || definition.isEmpty() -> DropReason.BAD_OPTIONS
                located == null -> DropReason.QUOTE_NOT_FOUND
                InstructionLineDetector.overlaps(located.start, located.end, injectionRanges(pages, located)) -> DropReason.INJECTION_LINE
                key in seen -> DropReason.DUPLICATE
                else -> null
            }
            if (reason != null) {
                dropped += DroppedView(DropKind.CONCEPT.name, term.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            kept += ConceptView(term, definition, located!!.toView())
        }
        return kept
    }

    private fun quiz(
        studySetId: UUID,
        pages: List<PageSource>,
        chunks: List<StudyChunk>,
        drafts: List<StudyDraft>,
        quizSize: Int,
        dropped: MutableList<DroppedView>,
    ): List<QuizView> {
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<Pair<DraftQuestion, LocatedQuote>>()
        for (question in drafts.flatMap { it.quiz }) {
            val text = question.question.trim()
            val key = StudyShuffle.normalize(text)
            val options = question.options.map { it.trim() }
            val optionProblem = options.size != 4 ||
                options.any { it.isEmpty() } ||
                options.map { StudyShuffle.normalize(it) }.toSet().size != options.size ||
                question.correctIndex !in options.indices
            val located = if (optionProblem) null else locate(pages, chunks, question.chunkId, question.quote)
            val reason = when {
                optionProblem -> DropReason.BAD_OPTIONS
                located == null -> DropReason.QUOTE_NOT_FOUND
                InstructionLineDetector.overlaps(located.start, located.end, injectionRanges(pages, located)) -> DropReason.INJECTION_LINE
                key in seen -> DropReason.DUPLICATE
                else -> null
            }
            if (reason != null) {
                dropped += DroppedView(DropKind.QUIZ.name, text.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            kept += question to located!!
        }
        return kept.take(quizSize).mapIndexed { index, (question, located) ->
            val options = question.options.map { it.trim() }
            val (shuffled, correct) = StudyShuffle.shuffled(options, question.correctIndex, studySetId, question.question)
            QuizView(
                number = index + 1,
                question = question.question.trim(),
                options = shuffled,
                correctIndex = correct,
                explanation = question.explanation.trim(),
                citation = located.toView(),
            )
        }
    }

    /** Grounded flashcards, in model order, cut to [count]. Ungrounded cards are listed in the dropped list. */
    fun flashcards(
        pages: List<PageSource>,
        chunks: List<StudyChunk>,
        drafts: List<FlashcardDraft>,
        count: Int,
    ): Pair<List<FlashcardView>, List<DroppedView>> {
        val dropped = mutableListOf<DroppedView>()
        val seen = mutableSetOf<String>()
        val kept = mutableListOf<FlashcardView>()
        for (card in drafts.flatMap { it.cards }) {
            val front = card.front.trim()
            val back = card.back.trim()
            val key = StudyShuffle.normalize(front)
            val blank = front.isEmpty() || back.isEmpty()
            val located = if (blank) null else locate(pages, chunks, card.chunkId, card.quote)
            val reason = quoteReason(pages, located, blank, key in seen)
            if (reason != null) {
                dropped += DroppedView(DropKind.FLASHCARD.name, front.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            kept += FlashcardView(front, back, located!!.toView())
        }
        return kept.take(count) to dropped
    }

    /**
     * MCQ, true/false and short-answer questions, each grounded and cut to its count.
     * MCQ options are shuffled with the same seed as the quiz. Numbers run through the mixed list.
     */
    fun testQuestions(
        studySetId: UUID,
        pages: List<PageSource>,
        chunks: List<StudyChunk>,
        drafts: List<TestDraft>,
        counts: TestCounts,
    ): Pair<List<TestQuestionView>, List<DroppedView>> {
        val dropped = mutableListOf<DroppedView>()
        val seen = mutableSetOf<String>()
        val mcq = mutableListOf<TestQuestionView>()
        for (question in drafts.flatMap { it.mcq }) {
            val text = question.question.trim()
            val key = StudyShuffle.normalize(text)
            val options = question.options.map { it.trim() }
            val optionProblem = options.size != 4 ||
                options.any { it.isEmpty() } ||
                options.map { StudyShuffle.normalize(it) }.toSet().size != options.size ||
                question.correctIndex !in options.indices
            val located = if (optionProblem) null else locate(pages, chunks, question.chunkId, question.quote)
            val reason = quoteReason(pages, located, optionProblem, key in seen)
            if (reason != null) {
                dropped += DroppedView(DropKind.MCQ.name, text.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            val (shuffled, correct) = StudyShuffle.shuffled(options, question.correctIndex, studySetId, question.question)
            mcq += TestQuestionView(
                number = 0,
                type = TYPE_MCQ,
                question = text,
                citation = located!!.toView(),
                options = shuffled,
                correctIndex = correct,
                explanation = question.explanation.trim(),
            )
        }
        val trueFalse = mutableListOf<TestQuestionView>()
        for (question in drafts.flatMap { it.trueFalse }) {
            val text = question.question.trim()
            val key = StudyShuffle.normalize(text)
            val blank = text.isEmpty()
            val located = if (blank) null else locate(pages, chunks, question.chunkId, question.quote)
            val reason = quoteReason(pages, located, blank, key in seen)
            if (reason != null) {
                dropped += DroppedView(DropKind.TRUE_FALSE.name, text.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            val explanation = question.explanation.trim()
            trueFalse += TestQuestionView(
                number = 0,
                type = TYPE_TRUE_FALSE,
                question = text,
                citation = located!!.toView(),
                correct = question.correct,
                explanation = explanation.ifEmpty { null },
            )
        }
        val shortAnswer = mutableListOf<TestQuestionView>()
        for (question in drafts.flatMap { it.shortAnswer }) {
            val text = question.question.trim()
            val key = StudyShuffle.normalize(text)
            val points = question.rubric.map { it.trim() }.filter { it.isNotEmpty() }
            val blank = text.isEmpty() || question.modelAnswer.trim().isEmpty() || points.isEmpty()
            val located = if (blank) null else locate(pages, chunks, question.chunkId, question.quote)
            val reason = quoteReason(pages, located, blank, key in seen)
            if (reason != null) {
                dropped += DroppedView(DropKind.SHORT_ANSWER.name, text.take(TEXT_LIMIT), reason.name)
                continue
            }
            seen += key
            shortAnswer += TestQuestionView(
                number = 0,
                type = TYPE_SHORT_ANSWER,
                question = text,
                citation = located!!.toView(),
                modelAnswer = question.modelAnswer.trim(),
                rubric = points,
            )
        }
        val mixed = (mcq.take(counts.mcq) + trueFalse.take(counts.trueFalse) + shortAnswer.take(counts.shortAnswer))
            .mapIndexed { index, item -> item.copy(number = index + 1) }
        return mixed to dropped
    }

    private fun quoteReason(pages: List<PageSource>, located: LocatedQuote?, blank: Boolean, duplicate: Boolean): DropReason? = when {
        blank -> DropReason.BAD_OPTIONS
        located == null -> DropReason.QUOTE_NOT_FOUND
        InstructionLineDetector.overlaps(located.start, located.end, injectionRanges(pages, located)) -> DropReason.INJECTION_LINE
        duplicate -> DropReason.DUPLICATE
        else -> null
    }

    /**
     * The cited chunk is searched first. Any page of any requested document is the fallback:
     * the quote is what gets trusted, not the chunk id the model printed.
     */
    private fun locate(pages: List<PageSource>, chunks: List<StudyChunk>, chunkId: String, quote: String): LocatedQuote? {
        val id = chunkId.trim().removePrefix("[").removeSuffix("]")
        val cited = chunks.firstOrNull { it.id == id }
        if (cited != null) {
            QuoteLocator.locate(cited.text, quote)?.let { range ->
                val start = cited.start + range.first
                val end = cited.start + range.last + 1
                if (start in 0..cited.pageText.length && end in start..cited.pageText.length) {
                    return LocatedQuote(cited.documentId, cited.pageNo, start, end, cited.pageText.substring(start, end))
                }
            }
        }
        for (page in pages) {
            val range = QuoteLocator.locate(page.text, quote) ?: continue
            val start = range.first
            val end = range.last + 1
            if (start < 0 || end > page.text.length || end < start) continue
            return LocatedQuote(page.documentId, page.pageNo, start, end, page.text.substring(start, end))
        }
        return null
    }

    private fun injectionRanges(pages: List<PageSource>, located: LocatedQuote): List<IntRange> {
        val page = pages.firstOrNull { it.documentId == located.documentId && it.pageNo == located.pageNo } ?: return emptyList()
        return InstructionLineDetector.ranges(page.text)
    }

    private fun validation(
        requested: Int,
        returned: Int,
        asked: Int,
        dropped: List<DroppedView>,
        windows: Int,
        chunks: Int,
    ) = ValidationView(requested, returned, asked, dropped, dropped.size, windows, chunks)

    private data class LocatedQuote(
        val documentId: UUID,
        val pageNo: Int,
        val start: Int,
        val end: Int,
        val quote: String,
    ) {
        fun toView() = CitationView(documentId, pageNo, start, end, quote)
    }

    const val GROUNDED = "grounded"
    const val PARTIAL = "partial"
    const val FALLBACK = "fallback"
    const val NOTES = "notes"
    const val GENERAL_KNOWLEDGE = "general_knowledge"
    const val TYPE_MCQ = "MCQ"
    const val TYPE_TRUE_FALSE = "TRUE_FALSE"
    const val TYPE_SHORT_ANSWER = "SHORT_ANSWER"
}
