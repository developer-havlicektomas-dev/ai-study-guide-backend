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
        val asked = if (wantQuiz) request.quizSize + (request.quizSize + 3) / 4 else 0
        if (windows.isEmpty()) {
            return fallback(request, "no study content found", chunks.size, 0, asked, null, null)
        }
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

    private fun callWindows(
        request: StudyGenerationRequest,
        windows: List<List<StudyChunk>>,
        quotas: List<Int>,
        wantExplanation: Boolean,
    ): List<WindowCall> {
        val pool = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("study-window-", 0).factory())
        val limit = Semaphore(props.windowConcurrency)
        try {
            val futures = windows.mapIndexed { index, window ->
                pool.submit<WindowCall> {
                    limit.acquire()
                    try {
                        if (request.progress.cancelled()) throw JobCancelledException()
                        callWindow(request, window, index, windows.size, quotas[index], wantExplanation)
                    } finally {
                        limit.release()
                    }
                }
            }
            val calls = ArrayList<WindowCall>(futures.size)
            for (future in futures) {
                if (request.progress.cancelled()) throw JobCancelledException()
                calls += await(future)
                request.progress.windowDone(calls.size, futures.size)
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

    private fun await(future: java.util.concurrent.Future<WindowCall>): WindowCall = try {
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private data class WindowCall(val draft: StudyDraft, val model: String, val effort: String?)
}
