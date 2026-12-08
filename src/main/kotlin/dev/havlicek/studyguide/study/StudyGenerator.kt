package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.Plan
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** One GENERATE_STUDY_SET run: windows in parallel, then grounding, or one labeled fallback. */
data class StudyGenerationRequest(
    val studySetId: UUID,
    val userId: UUID,
    val plan: Plan,
    val jobId: UUID?,
    val pages: List<PageSource>,
    val kinds: Set<StudyKind>,
    val quizSize: Int,
    val difficulty: String,
    val language: String,
    val flashcardCount: Int = 0,
    val testCounts: TestCounts = TestCounts(0, 0, 0),
    val progress: StudyProgress = StudyProgress(),
)

@Component
class StudyGenerator(
    private val gateway: LlmGateway,
    private val props: StudyProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun generate(request: StudyGenerationRequest): StudyGeneration {
        val chunks = StudyMaterials.chunks(request.pages, props.chunkChars)
        val windows = StudyMaterials.windows(chunks, props.windowChars)
        val wantQuiz = StudyKind.QUIZ in request.kinds
        val wantExplanation = StudyKind.EXPLANATION in request.kinds
        val asked = if (wantQuiz) withExtra(request.quizSize) else 0
        val core = when {
            windows.isEmpty() -> fallback(request, "no study content found", chunks.size, 0, asked, null, null)
            wantExplanation || wantQuiz -> quizPass(request, chunks, windows, asked, wantQuiz, wantExplanation)
            else -> shell(request, chunks.size, windows.size)
        }
        return addFormats(request, core, chunks, windows)
    }

    private fun quizPass(
        request: StudyGenerationRequest,
        chunks: List<StudyChunk>,
        windows: List<List<StudyChunk>>,
        asked: Int,
        wantQuiz: Boolean,
        wantExplanation: Boolean,
    ): StudyGeneration {
        val quotas = StudyShuffle.distribute(asked, windows.map { window -> window.sumOf { it.text.length } })
        val calls = callWindows(request, windows, quotas, wantExplanation)
        val model = calls.firstOrNull()?.model
        val effort = calls.firstOrNull()?.effort
        val usable = calls.map { it.draft }.filter { it.sufficient }
        if (usable.isEmpty()) {
            val reason = calls.map { it.draft.insufficientReason.trim() }.firstOrNull { it.isNotEmpty() }
                ?: "no study content found"
            return fallback(request, reason, chunks.size, windows.size, asked, model, effort)
        }
        val assembled = StudyAssembler.assemble(
            studySetId = request.studySetId,
            pages = request.pages,
            chunks = chunks,
            drafts = usable,
            windows = windows.size,
            asked = asked,
            quizSize = request.quizSize,
            wantQuiz = wantQuiz,
            wantExplanation = wantExplanation,
        )
        log.info(
            "study set={} answerType={} windows={} chunks={} requested={} returned={} dropped={} model={}",
            request.studySetId, assembled.answerType, windows.size, chunks.size,
            assembled.validation.requested, assembled.validation.returned, assembled.validation.droppedCount, model,
        )
        return assembled.copy(model = model, effort = effort)
    }

    /** No explanation and no quiz. Formats, when requested, are filled in by [addFormats]. */
    private fun shell(request: StudyGenerationRequest, chunks: Int, windows: Int): StudyGeneration {
        val title = StudyMaterials.materialTitle(request.pages).ifBlank { "Study set" }
        return StudyGeneration(
            title = title,
            answerType = StudyAssembler.GROUNDED,
            explanation = null,
            quiz = emptyList(),
            validation = ValidationView(0, 0, 0, emptyList(), 0, windows, chunks),
            model = null,
            effort = null,
        )
    }

    private fun callWindows(
        request: StudyGenerationRequest,
        windows: List<List<StudyChunk>>,
        quotas: List<Int>,
        wantExplanation: Boolean,
    ): List<WindowCall> = acrossWindows(request, windows, "window") { window, index, total ->
        callWindow(request, window, index, total, quotas[index], wantExplanation)
    }

    private fun <T> acrossWindows(
        request: StudyGenerationRequest,
        windows: List<List<StudyChunk>>,
        label: String,
        call: (window: List<StudyChunk>, index: Int, total: Int) -> T,
    ): List<T> {
        if (windows.isEmpty()) return emptyList()
        val pool = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("study-window-", 0).factory())
        val limit = Semaphore(props.windowConcurrency)
        try {
            val futures = windows.mapIndexed { index, window ->
                pool.submit<T> {
                    limit.acquire()
                    try {
                        if (request.progress.cancelled()) throw JobCancelledException()
                        call(window, index, windows.size)
                    } finally {
                        limit.release()
                    }
                }
            }
            val calls = ArrayList<T>(futures.size)
            for (future in futures) {
                if (request.progress.cancelled()) throw JobCancelledException()
                calls += await(future)
                request.progress.windowDone(label, calls.size, futures.size)
            }
            return calls
        } finally {
            pool.shutdownNow()
            try {
                pool.awaitTermination(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun callWindow(
        request: StudyGenerationRequest,
        window: List<StudyChunk>,
        index: Int,
        total: Int,
        quizCount: Int,
        wantExplanation: Boolean,
    ): WindowCall {
        val language = StudyLanguage.languageName(request.language)
        val userText = StudyPrompts.generate(
            title = StudyMaterials.materialTitle(request.pages),
            outputLanguage = language,
            part = if (total > 1) "This is part ${index + 1} of $total of a longer note." else "",
            tasks = StudyPrompts.tasks(wantExplanation, quizCount, request.difficulty, total > 1),
            difficulty = request.difficulty,
            chunks = window.joinToString("\n\n") { chunk -> "[${chunk.id}]\n${chunk.text}" },
        )
        val result = gateway.structured(
            LlmRequest(
                userId = request.userId,
                plan = request.plan,
                job = LlmJob.GENERATE,
                userText = userText,
                systemText = StudyPrompts.system(language),
                jobId = request.jobId,
            ),
            StudyDraft::class.java,
        )
        val draft = result.entity ?: error("Model returned no study draft")
        return WindowCall(draft, result.model, result.effort)
    }

    /** Labeled general-knowledge explanation. No quiz: a quiz has to be answerable from the notes. */
    private fun fallback(
        request: StudyGenerationRequest,
        reason: String,
        chunks: Int,
        windows: Int,
        asked: Int,
        model: String?,
        effort: String?,
    ): StudyGeneration {
        val wantExplanation = StudyKind.EXPLANATION in request.kinds
        val requested = if (StudyKind.QUIZ in request.kinds) request.quizSize else 0
        val validation = ValidationView(requested, 0, asked, emptyList(), 0, windows, chunks)
        val title = StudyMaterials.materialTitle(request.pages).ifBlank { "Study set" }
        if (!wantExplanation) {
            log.info("study set={} answerType=fallback windows={} chunks={} model={}", request.studySetId, windows, chunks, model)
            return StudyGeneration(title, StudyAssembler.FALLBACK, null, emptyList(), validation, model, effort)
        }
        if (request.progress.cancelled()) throw JobCancelledException()
        val language = StudyLanguage.languageName(request.language)
        val result = gateway.complete(
            LlmRequest(
                userId = request.userId,
                plan = request.plan,
                job = LlmJob.GENERATE,
                userText = StudyPrompts.fallback(
                    reason = reason,
                    title = title,
                    outputLanguage = language,
                    note = StudyMaterials.excerpt(request.pages),
                ),
                systemText = StudyPrompts.fallbackSystem(),
                jobId = request.jobId,
            ),
        )
        val text = result.text.trim()
        val explanation = if (text.isEmpty()) {
            null
        } else {
            ExplanationView(
                text = text,
                basis = StudyAssembler.GENERAL_KNOWLEDGE,
                label = StudyLanguage.fallbackLabel(request.language),
                keyConcepts = emptyList(),
            )
        }
        log.info(
            "study set={} answerType=fallback windows={} chunks={} calls={} model={}",
            request.studySetId, windows, chunks, if (windows == 0) 1 else windows + 1, result.model,
        )
        return StudyGeneration(title, StudyAssembler.FALLBACK, explanation, emptyList(), validation, result.model, result.effort)
    }

    /**
     * FLASHCARDS and TEST are their own GENERATE calls, after the explanation/quiz pass.
     * An empty note does not call the model again: there is nothing a quote can point at.
     */
    private fun addFormats(
        request: StudyGenerationRequest,
        core: StudyGeneration,
        chunks: List<StudyChunk>,
        windows: List<List<StudyChunk>>,
    ): StudyGeneration {
        val wantCards = StudyKind.FLASHCARDS in request.kinds && request.flashcardCount > 0
        val wantTest = StudyKind.TEST in request.kinds && request.testCounts.total > 0
        if (!wantCards && !wantTest) return core
        val cardRequested = if (wantCards) request.flashcardCount else 0
        val testRequested = if (wantTest) request.testCounts else TestCounts(0, 0, 0)
        val cardAsked = withExtra(cardRequested)
        val testAsked = TestCounts(withExtra(testRequested.mcq), withExtra(testRequested.trueFalse), withExtra(testRequested.shortAnswer))
        if (windows.isEmpty()) {
            return core.copy(
                answerType = StudyAssembler.FALLBACK,
                validation = core.validation.copy(
                    requested = core.validation.requested + cardRequested + testRequested.total,
                    asked = core.validation.asked + cardAsked + testAsked.total,
                ),
            )
        }
        if (request.progress.cancelled()) throw JobCancelledException()
        val weights = windows.map { window -> window.sumOf { it.text.length } }
        val cards = if (wantCards) flashcardPass(request, chunks, windows, weights, cardAsked, cardRequested) else FormatPass()
        if (request.progress.cancelled()) throw JobCancelledException()
        val tests = if (wantTest) testPass(request, chunks, windows, weights, testAsked, testRequested) else FormatPass()
        return mergeFormats(request, core, cards, tests, cardRequested, cardAsked, testRequested, testAsked)
    }

    private fun flashcardPass(
        request: StudyGenerationRequest,
        chunks: List<StudyChunk>,
        windows: List<List<StudyChunk>>,
        weights: List<Int>,
        asked: Int,
        requested: Int,
    ): FormatPass<FlashcardView> {
        val quotas = StudyShuffle.distribute(asked, weights)
        val selected = windows.indices.filter { quotas[it] > 0 }
        val calls = acrossWindows(request, selected.map { windows[it] }, "flashcards") { window, index, _ ->
            val original = selected[index]
            callFlashcards(request, window, original, windows.size, quotas[original])
        }
        val usable = calls.filter { it.draft.sufficient }
        val (items, dropped) = if (usable.isEmpty()) {
            emptyList<FlashcardView>() to emptyList()
        } else {
            StudyAssembler.flashcards(request.pages, chunks, usable.map { it.draft }, requested)
        }
        return FormatPass(items, dropped, calls.firstOrNull()?.model, calls.firstOrNull()?.effort, calls.isNotEmpty() && usable.isEmpty())
    }

    private fun testPass(
        request: StudyGenerationRequest,
        chunks: List<StudyChunk>,
        windows: List<List<StudyChunk>>,
        weights: List<Int>,
        asked: TestCounts,
        requested: TestCounts,
    ): FormatPass<TestQuestionView> {
        val mcqQuotas = StudyShuffle.distribute(asked.mcq, weights)
        val trueFalseQuotas = StudyShuffle.distribute(asked.trueFalse, weights)
        val shortQuotas = StudyShuffle.distribute(asked.shortAnswer, weights)
        val selected = windows.indices.filter { mcqQuotas[it] + trueFalseQuotas[it] + shortQuotas[it] > 0 }
        val calls = acrossWindows(request, selected.map { windows[it] }, "test") { window, index, _ ->
            val original = selected[index]
            callTest(
                request,
                window,
                original,
                windows.size,
                TestCounts(mcqQuotas[original], trueFalseQuotas[original], shortQuotas[original]),
            )
        }
        val usable = calls.filter { it.draft.sufficient }
        val (items, dropped) = if (usable.isEmpty()) {
            emptyList<TestQuestionView>() to emptyList()
        } else {
            StudyAssembler.testQuestions(request.studySetId, request.pages, chunks, usable.map { it.draft }, requested)
        }
        return FormatPass(items, dropped, calls.firstOrNull()?.model, calls.firstOrNull()?.effort, calls.isNotEmpty() && usable.isEmpty())
    }

    private fun callFlashcards(
        request: StudyGenerationRequest,
        window: List<StudyChunk>,
        index: Int,
        total: Int,
        count: Int,
    ): WindowDraft<FlashcardDraft> {
        val language = StudyLanguage.languageName(request.language)
        val result = gateway.structured(
            LlmRequest(
                userId = request.userId,
                plan = request.plan,
                job = LlmJob.GENERATE,
                userText = StudyPrompts.flashcards(
                    title = StudyMaterials.materialTitle(request.pages),
                    outputLanguage = language,
                    part = if (total > 1) "This is part ${index + 1} of $total of a longer note." else "",
                    difficulty = request.difficulty,
                    count = count,
                    chunks = window.joinToString("\n\n") { chunk -> "[${chunk.id}]\n${chunk.text}" },
                ),
                systemText = StudyPrompts.flashcardsSystem(language),
                jobId = request.jobId,
            ),
            FlashcardDraft::class.java,
        )
        val draft = result.entity ?: error("Model returned no flashcards")
        return WindowDraft(draft, result.model, result.effort)
    }

    private fun callTest(
        request: StudyGenerationRequest,
        window: List<StudyChunk>,
        index: Int,
        total: Int,
        counts: TestCounts,
    ): WindowDraft<TestDraft> {
        val language = StudyLanguage.languageName(request.language)
        val result = gateway.structured(
            LlmRequest(
                userId = request.userId,
                plan = request.plan,
                job = LlmJob.GENERATE,
                userText = StudyPrompts.test(
                    title = StudyMaterials.materialTitle(request.pages),
                    outputLanguage = language,
                    part = if (total > 1) "This is part ${index + 1} of $total of a longer note." else "",
                    difficulty = request.difficulty,
                    mcqCount = counts.mcq,
                    trueFalseCount = counts.trueFalse,
                    shortAnswerCount = counts.shortAnswer,
                    chunks = window.joinToString("\n\n") { chunk -> "[${chunk.id}]\n${chunk.text}" },
                ),
                systemText = StudyPrompts.testSystem(language),
                jobId = request.jobId,
            ),
            TestDraft::class.java,
        )
        val draft = result.entity ?: error("Model returned no test")
        return WindowDraft(draft, result.model, result.effort)
    }

    private fun mergeFormats(
        request: StudyGenerationRequest,
        core: StudyGeneration,
        cards: FormatPass<FlashcardView>,
        tests: FormatPass<TestQuestionView>,
        cardRequested: Int,
        cardAsked: Int,
        testRequested: TestCounts,
        testAsked: TestCounts,
    ): StudyGeneration {
        val dropped = core.validation.dropped + cards.dropped + tests.dropped
        val requested = core.validation.requested + cardRequested + testRequested.total
        val returned = core.validation.returned + cards.items.size + tests.items.size
        val asked = core.validation.asked + cardAsked + testAsked.total
        val noItems = cards.items.isEmpty() && tests.items.isEmpty() && core.quiz.isEmpty()
        val formatsEmpty = cards.noContent && tests.noContent && cards.dropped.isEmpty() && tests.dropped.isEmpty()
        val answerType = when {
            returned == requested && requested > 0 && core.answerType != StudyAssembler.FALLBACK -> StudyAssembler.GROUNDED
            returned == requested && requested > 0 && core.quiz.isNotEmpty() -> StudyAssembler.GROUNDED
            returned == requested && requested > 0 && core.answerType == StudyAssembler.FALLBACK && !noItems -> StudyAssembler.PARTIAL
            noItems && (core.answerType == StudyAssembler.FALLBACK || formatsEmpty || cards.noContent || tests.noContent) &&
                cards.dropped.isEmpty() && tests.dropped.isEmpty() -> StudyAssembler.FALLBACK
            returned == requested -> StudyAssembler.GROUNDED
            else -> StudyAssembler.PARTIAL
        }
        val title = core.title.ifBlank { StudyMaterials.materialTitle(request.pages) }.ifBlank { "Study set" }
        log.info(
            "study set={} answerType={} flashcards={}/{} test={}/{} dropped={} model={}",
            request.studySetId, answerType, cards.items.size, cardRequested, tests.items.size, testRequested.total,
            dropped.size, core.model ?: cards.model ?: tests.model,
        )
        return core.copy(
            title = title,
            answerType = answerType,
            flashcards = cards.items,
            test = tests.items,
            validation = core.validation.copy(
                requested = requested,
                returned = returned,
                asked = asked,
                dropped = dropped,
                droppedCount = dropped.size,
            ),
            model = core.model ?: cards.model ?: tests.model,
            effort = core.effort ?: cards.effort ?: tests.effort,
        )
    }

    private fun <T> await(future: java.util.concurrent.Future<T>): T = try {
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private data class WindowCall(val draft: StudyDraft, val model: String, val effort: String?)

    private data class WindowDraft<T>(val draft: T, val model: String, val effort: String?)

    private data class FormatPass<T>(
        val items: List<T> = emptyList(),
        val dropped: List<DroppedView> = emptyList(),
        val model: String? = null,
        val effort: String? = null,
        val noContent: Boolean = false,
    )
}
