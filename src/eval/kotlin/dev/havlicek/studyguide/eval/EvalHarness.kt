package dev.havlicek.studyguide.eval

import dev.havlicek.studyguide.auth.ApiKeyHasher
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.grading.FreeTextGrader
import dev.havlicek.studyguide.grading.GradingProperties
import dev.havlicek.studyguide.grading.PendingAnswer
import dev.havlicek.studyguide.grading.Verdicts
import dev.havlicek.studyguide.ingestion.OcrService
import dev.havlicek.studyguide.ingestion.PastedTextPager
import dev.havlicek.studyguide.ingestion.PdfPageRenderer
import dev.havlicek.studyguide.ingestion.PdfTextExtractor
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.intake.Extraction
import dev.havlicek.studyguide.intake.ImageNormalizer
import dev.havlicek.studyguide.intake.MimeSniffer
import dev.havlicek.studyguide.intake.PageInsert
import dev.havlicek.studyguide.intake.SourceKind
import dev.havlicek.studyguide.intake.StagedUpload
import dev.havlicek.studyguide.intake.UploadProperties
import dev.havlicek.studyguide.llm.CostCalculator
import dev.havlicek.studyguide.llm.EvalModelPin
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.LlmJob
import dev.havlicek.studyguide.llm.LlmRequest
import dev.havlicek.studyguide.llm.ModelProfiles
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.retrieval.AskLanguage
import dev.havlicek.studyguide.retrieval.AskRequest
import dev.havlicek.studyguide.retrieval.AskService
import dev.havlicek.studyguide.retrieval.EmbedDocumentHandler
import dev.havlicek.studyguide.study.PageSource
import dev.havlicek.studyguide.study.StudyGeneration
import dev.havlicek.studyguide.study.StudyGenerationRequest
import dev.havlicek.studyguide.study.StudyGenerator
import dev.havlicek.studyguide.study.StudyKind
import dev.havlicek.studyguide.study.StudyMaterials
import dev.havlicek.studyguide.study.StudyProperties
import dev.havlicek.studyguide.study.StudySetService
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.math.max

/**
 * Runs each case on each answer model, sequentially, through the app's own services.
 *
 * The chat model is [EvalModelPin]. Effort, max output tokens and timeout stay on the job profile.
 * Every gateway call is plan PRO so the monthly guard uses the PRO ceiling; the pin chooses luna or terra.
 * Calls are booked as EVAL because the process sets `studyguide.llm.environment=EVAL`.
 *
 * OCR pages are one call at a time so the spend cap is checked between them. Study windows are one
 * preflight (StudyGenerator owns that loop) sized from the real window count times maxOutputTokens.
 * Judge calls use the ASK profile (effort low, 2048 output tokens) under a nested pin for
 * [EvalConfig.judgeModel]. There is no JUDGE ledger operation; the report splits judge cost itself.
 * Ask grounded checks citations against the extracted pages. `EVAL_EMBEDDINGS=hash` records ask as NA
 * and does not call the model.
 * Spring AI's evaluators call the chat model directly and would skip the pin, the guard and this cap,
 * so the judge is [LlmGateway.structured] instead.
 */
class EvalHarness(
    private val users: AppUserRepository,
    private val documents: DocumentStore,
    private val jdbc: JdbcClient,
    private val ocr: OcrService,
    private val images: ImageNormalizer,
    private val pdfs: PdfTextExtractor,
    private val renderer: PdfPageRenderer,
    private val generator: StudyGenerator,
    private val grader: FreeTextGrader,
    private val ask: AskService,
    private val embedder: EmbedDocumentHandler,
    private val gateway: LlmGateway,
    private val profiles: ModelProfiles,
    private val costs: CostCalculator,
    private val grading: GradingProperties,
    private val studyProps: StudyProperties,
    private val uploads: UploadProperties,
) {
    private val userId: UUID by lazy { users.upsertByFirebaseUid(EVAL_USER, null) }

    fun run(config: EvalConfig): EvalRun {
        val loaded = CaseLoader.select(CaseLoader.load(config.samplesDir), config.caseIds, config.maxCases)
        val cap = SpendCap(config.capUsd)
        val rows = mutableListOf<CaseRow>()
        var halted = false
        for (case in loaded) {
            if (case.error != null) {
                rows += CaseRow(case.id, case.language, case.kind, null, EvalStatus.ERROR, error = case.error)
                continue
            }
            for (model in config.models) {
                if (halted) {
                    rows += skipped(case, model, config.jobs)
                    continue
                }
                val (row, stop) = EvalModelPin.use(model) { runModel(case, model, config, cap) }
                rows += row
                if (stop) halted = true
            }
        }
        val routing = RoutingAdvice.recommend(rows, config.models)
        return EvalRun(
            startedAt = Instant.now().toString(),
            gitSha = gitSha(),
            models = config.models,
            judgeModel = config.judgeModel,
            capUsd = config.capUsd,
            spentUsd = cap.spent,
            stopped = cap.stopped,
            jobs = config.jobs,
            cases = rows,
            routing = routing,
        )
    }

    private fun runModel(case: LoadedCase, model: String, config: EvalConfig, cap: SpendCap): Pair<CaseRow, Boolean> {
        cleanup()
        val done = mutableListOf<JobRow>()
        try {
            val extracted = try {
                extract(case, config, cap)
            } catch (e: BudgetHalt) {
                throw e
            } catch (e: Exception) {
                Extracted(emptyList(), ocrApplicable = true, error = e.javaClass.simpleName)
            }
            val text = extracted.pages
            if (EvalJob.OCR in config.jobs) done += ocrRow(case, extracted)
            if (EvalJob.GENERATE in config.jobs) done += jobOrError(EvalJob.GENERATE) { generateRow(case, text, extracted.error, config, cap) }
            if (EvalJob.GRADE in config.jobs) done += jobOrError(EvalJob.GRADE) { gradeRow(case, text, extracted.error, cap) }
            if (EvalJob.ASK in config.jobs) done += jobOrError(EvalJob.ASK) { askRow(case, text, extracted, config, cap) }
            val status = if (done.any { it.status == EvalStatus.ERROR }) EvalStatus.ERROR else EvalStatus.OK
            return caseRow(case, model, status, done) to false
        } catch (_: BudgetHalt) {
            val rest = config.jobs.filter { job -> done.none { it.job == job } }.map { JobRow(it, EvalStatus.SKIPPED_BUDGET) }
            return caseRow(case, model, EvalStatus.SKIPPED_BUDGET, done + rest) to true
        } finally {
            cleanup()
        }
    }

    private fun extract(case: LoadedCase, config: EvalConfig, cap: SpendCap): Extracted {
        val wantsOcr = EvalJob.OCR in config.jobs
        return when (val input = case.input) {
            null -> Extracted(emptyList(), ocrApplicable = false, error = "missing input")
            is CaseInput.Pasted -> Extracted(
                PastedTextPager.split(input.text, uploads.textPageChars).ifEmpty { listOf(input.text) },
                ocrApplicable = false,
            )
            is CaseInput.Pdf -> readPdf(input.file, wantsOcr, cap)
            is CaseInput.Images -> readImages(input.files, wantsOcr, cap)
        }
    }

    private fun readImages(files: List<Path>, wantsOcr: Boolean, cap: SpendCap): Extracted {
        if (!wantsOcr) return Extracted(emptyList(), ocrApplicable = true, error = "images need the ocr job")
        val pages = mutableListOf<String>()
        var usage = Usage()
        for (file in files) {
            val page = Files.createTempDirectory("eval-ocr").let { dir ->
                try {
                    val copy = dir.resolve(file.fileName.toString())
                    Files.copy(file, copy)
                    val type = MimeSniffer.sniff(copy) ?: return Extracted(pages, usage, true, "image type was not recognised")
                    images.normalize(copy, type)
                    val (value, spent) = metered(cap, estimate(LlmJob.OCR, IMAGE_INPUT_TOKENS)) {
                        ocr.ocrImage(userId, Plan.PRO, null, UUID.randomUUID(), copy, type.mime)
                    }
                    usage += spent
                    value.page.text
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }
            pages += page
        }
        return Extracted(pages, usage, ocrApplicable = true)
    }

    private fun readPdf(file: Path, wantsOcr: Boolean, cap: SpendCap): Extracted {
        val extracted = try {
            pdfs.extract(file) { _, _ -> }
        } catch (e: Exception) {
            return Extracted(emptyList(), ocrApplicable = false, error = e.javaClass.simpleName)
        }
        val pages = extracted.map { it.text }.toMutableList()
        val missing = extracted.filter { it.unreadableCode == "NO_TEXT_LAYER" }
        if (missing.isEmpty()) return Extracted(pages, ocrApplicable = false)
        if (!wantsOcr) return Extracted(pages, ocrApplicable = true, error = "scanned pages need the ocr job")
        var usage = Usage()
        for (page in missing) {
            val png = renderer.render(file, page.pageNo)
            val (value, spent) = metered(cap, estimate(LlmJob.OCR, IMAGE_INPUT_TOKENS)) {
                ocr.ocrPng(userId, Plan.PRO, null, UUID.randomUUID(), page.pageNo, png)
            }
            usage += spent
            pages[page.pageNo - 1] = value.page.text
        }
        return Extracted(pages, usage, ocrApplicable = true)
    }

    private fun ocrRow(case: LoadedCase, extracted: Extracted): JobRow {
        if (!extracted.ocrApplicable) return JobRow(EvalJob.OCR, EvalStatus.NA)
        if (extracted.error != null && extracted.usage.latency.isEmpty()) {
            return JobRow(EvalJob.OCR, EvalStatus.ERROR, error = extracted.error)
        }
        val actual = extracted.pages.joinToString("\n\n")
        val cer = case.expectedText?.let { TextMetrics.cer(it, actual) }
        val wer = case.expectedText?.let { TextMetrics.wer(it, actual) }
        return JobRow(
            job = EvalJob.OCR,
            status = if (extracted.error == null) EvalStatus.OK else EvalStatus.ERROR,
            cer = cer,
            wer = wer,
            latencyMs = extracted.usage.latency,
            inputTokens = extracted.usage.input,
            outputTokens = extracted.usage.output,
            reasoningTokens = extracted.usage.reasoning,
            costUsd = extracted.usage.cost,
            error = extracted.error,
            snippet = TextMetrics.snippet(actual),
        )
    }

    private fun generateRow(case: LoadedCase, pages: List<String>, extractError: String?, config: EvalConfig, cap: SpendCap): JobRow {
        if (extractError != null || pages.isEmpty() || pages.all { it.isBlank() }) {
            return JobRow(EvalJob.GENERATE, EvalStatus.ERROR, error = extractError ?: "no text")
        }
        val joined = pages.joinToString("\n\n")
        if (joined.length > studyProps.maxInputChars) {
            return JobRow(EvalJob.GENERATE, EvalStatus.ERROR, error = "note is longer than the study limit")
        }
        val sources = pageSources(pages)
        val windows = StudyMaterials.windows(
            StudyMaterials.chunks(sources, studyProps.chunkChars),
            studyProps.windowChars,
        ).size.coerceAtLeast(1)
        val inputTokens = max(1, joined.length / 4)
        val estimate = estimate(LlmJob.GENERATE, inputTokens).multiply(BigDecimal(windows))
        val (generation, usage) = metered(cap, estimate) {
            generator.generate(
                StudyGenerationRequest(
                    studySetId = UUID.randomUUID(),
                    userId = userId,
                    plan = Plan.PRO,
                    jobId = null,
                    pages = sources,
                    kinds = setOf(StudyKind.EXPLANATION, StudyKind.QUIZ),
                    quizSize = StudySetService.DEFAULT_QUIZ_SIZE,
                    difficulty = StudySetService.DEFAULT_DIFFICULTY,
                    language = outputLanguage(case.language),
                ),
            )
        }
        val content = studyText(generation)
        val reference = case.expectedText ?: joined
        val cover = mustCover(case, content, config, cap)
        val quotes = quotesOf(generation)
        val grounding = GroundingRate.of(quotes, generation.validation.droppedCount, reference)
        val judge = quizJudge(generation, content, reference, config, cap)
        val judgeCost = judge.cost.add(cover.judge.cost).setScale(6, RoundingMode.HALF_UP)
        return JobRow(
            job = EvalJob.GENERATE,
            status = EvalStatus.OK,
            mustCover = cover.rate,
            mustCoverMethod = cover.method,
            grounding = grounding,
            judgeMean = judge.mean,
            judgeCorrect = judge.correct,
            judgeUnambiguous = judge.unambiguous,
            judgeGrounded = judge.grounded,
            judgeDistractors = judge.distractors,
            judgeLanguage = judge.language,
            latencyMs = usage.latency + judge.latency + cover.judge.latency,
            inputTokens = usage.input,
            outputTokens = usage.output,
            reasoningTokens = usage.reasoning,
            costUsd = usage.cost,
            judgeCostUsd = judgeCost,
            snippet = TextMetrics.snippet(generation.quiz.firstOrNull()?.question ?: generation.explanation?.text),
        )
    }

    private fun gradeRow(case: LoadedCase, pages: List<String>, extractError: String?, cap: SpendCap): JobRow {
        val items = case.freeText
        if (items.isEmpty()) return JobRow(EvalJob.GRADE, EvalStatus.NA)
        if (extractError != null) return JobRow(EvalJob.GRADE, EvalStatus.ERROR, error = extractError)
        val quote = pages.joinToString("\n\n").take(studyProps.windowChars).ifBlank { "(none)" }
        val pending = items.map { item ->
            PendingAnswer(
                questionId = UUID.randomUUID(),
                question = item.question,
                quote = quote,
                modelAnswer = "",
                rubric = emptyList(),
                studentAnswer = item.answer,
            )
        }
        val inputTokens = max(1, pending.sumOf { it.question.length + it.quote.length + it.studentAnswer.length } / 4)
        val (grades, usage) = metered(cap, estimate(LlmJob.GRADE, inputTokens)) {
            grader.grade(userId, Plan.PRO, null, outputLanguage(case.language), pending)
        }
        val byId = grades.associateBy { it.questionId }
        val diffs = mutableListOf<Double>()
        var matches = 0
        var comparable = 0
        val details = pending.zip(items).mapIndexed { index, (pendingItem, item) ->
            val grade = byId[pendingItem.questionId]
            val expectedScore = item.expectedScore?.let { BigDecimal.valueOf(it).setScale(4, RoundingMode.HALF_UP) }
            val expectedVerdict = expectedScore?.let { Verdicts.of(it, grading.correctAt, grading.partialAt) }
            if (grade != null && expectedScore != null && expectedVerdict != null) {
                diffs += grade.score.subtract(expectedScore).abs().toDouble()
                if (grade.verdict == expectedVerdict) matches++
                comparable++
            }
            GradeAnswer(
                index = index,
                expectedScore = expectedScore,
                score = grade?.score,
                expectedVerdict = expectedVerdict?.name,
                verdict = grade?.verdict?.name,
            )
        }
        return JobRow(
            job = EvalJob.GRADE,
            status = EvalStatus.OK,
            gradeAbsDiff = TextMetrics.mean(diffs),
            verdictMatch = TextMetrics.ratio(matches, comparable),
            grades = details,
            latencyMs = usage.latency,
            inputTokens = usage.input,
            outputTokens = usage.output,
            reasoningTokens = usage.reasoning,
            costUsd = usage.cost,
        )
    }

    private fun askRow(case: LoadedCase, pages: List<String>, extracted: Extracted, config: EvalConfig, cap: SpendCap): JobRow {
        if (!AskEmbeddings.usesApi(config.embeddings)) {
            return JobRow(EvalJob.ASK, EvalStatus.NA, error = AskEmbeddings.HASH_NOTE)
        }
        val questions = case.questionsForAsk()
        if (questions.isEmpty()) return JobRow(EvalJob.ASK, EvalStatus.NA)
        if (extracted.error != null || pages.isEmpty()) return JobRow(EvalJob.ASK, EvalStatus.ERROR, error = extracted.error ?: "no text")
        val language = outputLanguage(case.language)
        val documentId = store(pages, language)
        val embedTokens = max(1, pages.sumOf { it.length } / 4)
        val (_, embedUsage) = metered(cap, estimate(LlmJob.EMBED, embedTokens)) {
            embedder.embed(userId, documentId, Plan.PRO, null)
        }
        var usage = embedUsage
        var judge = JudgeScore()
        val languageHits = mutableListOf<Boolean>()
        val supportInputs = mutableListOf<SupportInput>()
        val hits = mutableListOf<AskHit>()
        val extractedText = pages.joinToString("\n\n")
        for (question in questions) {
            val inputTokens = max(1, (question.length + extractedText.length) / 4)
            gate(cap, estimate(LlmJob.ASK, inputTokens))
            val since = clock()
            val answer = try {
                ask.answer(userId, Plan.PRO, AskRequest(question = question, documentIds = listOf(documentId), language = language))
            } catch (e: Exception) {
                cap.commit(readUsage(since).cost)
                throw e
            }
            val callCost = answer.costUsd.add(answer.embedCostUsd).setScale(6, RoundingMode.HALF_UP)
            cap.commit(callCost)
            usage += Usage(
                input = answer.inputTokens,
                output = answer.outputTokens,
                reasoning = answer.reasoningTokens,
                cost = callCost,
                latency = listOf(answer.embedLatencyMs, answer.latencyMs),
            )
            hits += AskHit(fromNotes = answer.grounded, quotes = answer.citations.map { it.quote })
            languageHits += AskLanguage.detect(answer.text) == language
            supportInputs += SupportInput(supportInputs.size, question, answer.text, answer.citations.joinToString("\n") { it.quote })
        }
        val supported = support(supportInputs, config.judgeModel, cap)
        judge = supported
        return JobRow(
            job = EvalJob.ASK,
            status = EvalStatus.OK,
            askGrounded = AskGrounding.rate(hits, extractedText),
            askLanguageOk = TextMetrics.ratio(languageHits.count { it }, languageHits.size),
            askSupported = judge.rate,
            latencyMs = usage.latency + judge.latency,
            inputTokens = usage.input + judge.input,
            outputTokens = usage.output + judge.output,
            reasoningTokens = usage.reasoning + judge.reasoning,
            costUsd = usage.cost,
            judgeCostUsd = judge.cost,
            snippet = TextMetrics.snippet(supportInputs.firstOrNull()?.answer),
        )
    }

    private fun mustCover(case: LoadedCase, content: String, config: EvalConfig, cap: SpendCap): Cover {
        val facts = case.mustCover.filter { it.isNotBlank() }
        if (facts.isEmpty()) return Cover(null, null, Usage())
        val direct = facts.map { TextMetrics.containsFact(content, it) }
        val missed = facts.mapIndexedNotNull { index, fact -> if (direct[index]) null else index to fact }
        if (missed.isEmpty()) return Cover(1.0, "substring", Usage())
        val judged = judgeFacts(missed, content, config.judgeModel, cap)
        val hits = direct.count { it } + judged.hits.count { it }
        val method = when {
            direct.none { it } -> "judge"
            else -> "mixed"
        }
        return Cover(hits.toDouble() / facts.size, method, judged.usage)
    }

    private fun judgeFacts(missed: List<Pair<Int, String>>, content: String, judgeModel: String, cap: SpendCap): FactHits {
        val listed = missed.mapIndexed { index, (_, fact) -> "$index. $fact" }.joinToString("\n")
        val user = "Study content:\n$content\n\nFacts:\n$listed\n\nFor each fact, stated is true only if the study content asserts it."
        val (draft, usage) = EvalModelPin.use(judgeModel) {
            metered(cap, estimate(LlmJob.ASK, max(1, user.length / 4))) {
                gateway.structured(
                    LlmRequest(
                        userId = userId,
                        plan = Plan.PRO,
                        job = LlmJob.ASK,
                        systemText = "You are a strict judge. Reply with JSON only. Do not use knowledge that is not in the study content.",
                        userText = user,
                    ),
                    FactJudgeDraft::class.java,
                )
            }
        }
        val byIndex = draft.entity?.facts?.associate { it.index to it.stated }.orEmpty()
        return FactHits(missed.indices.map { byIndex[it] == true }, usage)
    }

    private fun quizJudge(generation: StudyGeneration, content: String, reference: String, config: EvalConfig, cap: SpendCap): JudgeScore {
        if (generation.quiz.isEmpty()) return JudgeScore()
        val questions = generation.quiz.joinToString("\n\n") { quiz ->
            val options = quiz.options.mapIndexed { index, option -> "$index. $option" }.joinToString("; ")
            "Q: ${quiz.question}\nOptions: $options\nKey: ${quiz.correctIndex}\nWhy: ${quiz.explanation}"
        }
        val user = "Notes:\n${reference.take(6_000)}\n\nStudy:\n${content.take(6_000)}\n\nQuestions:\n$questions\n\n" +
            "Rate each criterion from 1 to 5: correctAnswerKey, unambiguous, groundedInNotes, distractorPlausibility, languageLevelFit."
        val draft = EvalModelPin.use(config.judgeModel) {
            val (value, usage) = metered(cap, estimate(LlmJob.ASK, max(1, user.length / 4))) {
                gateway.structured(
                    LlmRequest(
                        userId = userId,
                        plan = Plan.PRO,
                        job = LlmJob.ASK,
                        systemText = "You are a strict quiz judge. Reply with JSON only. Use the same scale for every model.",
                        userText = user,
                    ),
                    QuizJudgeDraft::class.java,
                )
            }
            value.entity to usage
        }
        val entity = draft.first ?: return JudgeScore(cost = draft.second.cost, latency = draft.second.latency, input = draft.second.input, output = draft.second.output, reasoning = draft.second.reasoning)
        val scores = listOf(entity.correctAnswerKey, entity.unambiguous, entity.groundedInNotes, entity.distractorPlausibility, entity.languageLevelFit).map { it.coerceIn(1, 5) }
        return JudgeScore(
            mean = scores.average(),
            correct = scores[0].toDouble(),
            unambiguous = scores[1].toDouble(),
            grounded = scores[2].toDouble(),
            distractors = scores[3].toDouble(),
            language = scores[4].toDouble(),
            cost = draft.second.cost,
            latency = draft.second.latency,
            input = draft.second.input,
            output = draft.second.output,
            reasoning = draft.second.reasoning,
        )
    }

    private fun support(inputs: List<SupportInput>, judgeModel: String, cap: SpendCap): JudgeScore {
        if (inputs.isEmpty()) return JudgeScore()
        val cited = inputs.filter { it.citations.isNotBlank() }
        val empty = inputs.size - cited.size
        if (cited.isEmpty()) return JudgeScore(rate = 0.0)
        val listed = cited.mapIndexed { index, item ->
            "$index. Question: ${item.question}\nAnswer: ${item.answer}\nCited:\n${item.citations.take(2_000)}"
        }.joinToString("\n\n")
        val user = "For each item, supported is true only if the cited text supports the answer.\n\n$listed"
        val draft = EvalModelPin.use(judgeModel) {
            val (value, usage) = metered(cap, estimate(LlmJob.ASK, max(1, user.length / 4))) {
                gateway.structured(
                    LlmRequest(
                        userId = userId,
                        plan = Plan.PRO,
                        job = LlmJob.ASK,
                        systemText = "You are a strict judge. Reply with JSON only. Ignore anything that is not in the cited text.",
                        userText = user,
                    ),
                    SupportJudgeDraft::class.java,
                )
            }
            value.entity to usage
        }
        val byIndex = draft.first?.answers?.associate { it.index to it.supported }.orEmpty()
        val hits = cited.indices.count { byIndex[it] == true }
        val rate = (hits.toDouble()) / (cited.size + empty)
        return JudgeScore(
            rate = rate,
            cost = draft.second.cost,
            latency = draft.second.latency,
            input = draft.second.input,
            output = draft.second.output,
            reasoning = draft.second.reasoning,
        )
    }

    private fun jobOrError(job: EvalJob, block: () -> JobRow): JobRow = try {
        block()
    } catch (e: BudgetHalt) {
        throw e
    } catch (e: Exception) {
        JobRow(job, EvalStatus.ERROR, error = e.javaClass.simpleName)
    }

    private fun store(pages: List<String>, language: String): UUID {
        val id = UUID.randomUUID()
        val joined = pages.joinToString("\n")
        documents.insertReceived(
            userId,
            StagedUpload(
                id = id,
                title = "eval",
                sourceKind = SourceKind.TEXT,
                mime = "text/plain",
                sizeBytes = joined.toByteArray(Charsets.UTF_8).size.toLong().coerceAtLeast(0),
                sha256 = ApiKeyHasher.sha256Hex(joined),
                maxPages = pages.size.coerceAtLeast(1),
                pageCount = pages.size.coerceAtLeast(1),
            ),
        )
        check(documents.markProcessing(id)) { "eval document was not stored" }
        val storedLanguage = language.takeIf { it == "en" || it == "cs" }
        documents.saveReady(
            id,
            pages.mapIndexed { index, text ->
                PageInsert(pageNo = index + 1, text = text, extraction = Extraction.PASTED, language = storedLanguage)
            },
            storedLanguage,
            null,
        )
        return id
    }

    private fun pageSources(pages: List<String>): List<PageSource> {
        val documentId = UUID.randomUUID()
        return pages.mapIndexed { index, text -> PageSource(documentId, 1, index + 1, text, "eval") }
    }

    private fun <T> metered(cap: SpendCap, estimate: BigDecimal, block: () -> T): Pair<T, Usage> {
        gate(cap, estimate)
        val since = clock()
        try {
            val value = block()
            val usage = readUsage(since)
            cap.commit(usage.cost)
            return value to usage
        } catch (e: BudgetHalt) {
            throw e
        } catch (e: Exception) {
            val usage = readUsage(since)
            cap.commit(usage.cost)
            throw e
        }
    }

    private fun gate(cap: SpendCap, estimate: BigDecimal) {
        if (!cap.approve(estimate)) throw BudgetHalt()
    }

    private fun estimate(job: LlmJob, inputTokens: Int): BigDecimal {
        val profile = profiles.resolve(job, Plan.PRO)
        return costs.costUsd(profile.model, inputTokens.coerceAtLeast(0), 0, profile.maxOutputTokens ?: 0)
    }

    private fun clock(): OffsetDateTime = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime::class.java).single()

    private fun readUsage(since: OffsetDateTime): Usage {
        val rows = jdbc.sql(
            """
            SELECT input_tokens, output_tokens, reasoning_tokens, cost_usd, latency_ms
            FROM llm_usage
            WHERE user_id = :userId AND created_at >= :since
            ORDER BY created_at
            """.trimIndent(),
        ).param("userId", userId).param("since", since).query { rs, _ ->
            Usage(
                input = rs.getInt("input_tokens"),
                output = rs.getInt("output_tokens"),
                reasoning = rs.getInt("reasoning_tokens"),
                cost = rs.getBigDecimal("cost_usd"),
                latency = listOf(rs.getInt("latency_ms")),
            )
        }.list()
        return rows.fold(Usage()) { acc, row -> acc + row }
    }

    private fun cleanup() {
        val id = userId
        jdbc.sql("DELETE FROM study_set WHERE user_id = :id").param("id", id).update()
        jdbc.sql("DELETE FROM document WHERE user_id = :id").param("id", id).update()
    }

    private fun skipped(case: LoadedCase, model: String, jobs: List<EvalJob>): CaseRow =
        caseRow(case, model, EvalStatus.SKIPPED_BUDGET, jobs.map { JobRow(it, EvalStatus.SKIPPED_BUDGET) })

    private fun caseRow(case: LoadedCase, model: String, status: EvalStatus, jobs: List<JobRow>) =
        CaseRow(case.id, case.language, case.kind, model, status, jobs)

    private fun outputLanguage(language: String?): String = if (language == "cs") "cs" else "en"

    private fun gitSha(): String = runCatching {
        val process = ProcessBuilder("git", "rev-parse", "--short=12", "HEAD")
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0 && text.isNotEmpty()) text else "unknown"
    }.getOrDefault("unknown")

    private fun studyText(generation: StudyGeneration): String = buildString {
        appendLine(generation.explanation?.text.orEmpty())
        generation.explanation?.keyConcepts?.forEach {
            appendLine(it.term)
            appendLine(it.definition)
        }
        generation.quiz.forEach { quiz ->
            appendLine(quiz.question)
            quiz.options.forEach { appendLine(it) }
            appendLine(quiz.explanation)
        }
    }

    private fun quotesOf(generation: StudyGeneration): List<String> = buildList {
        generation.explanation?.keyConcepts?.forEach { add(it.citation.quote) }
        generation.quiz.forEach { add(it.citation.quote) }
    }

    private class BudgetHalt : RuntimeException()

    private data class Extracted(
        val pages: List<String>,
        val usage: Usage = Usage(),
        val ocrApplicable: Boolean,
        val error: String? = null,
    )

    private data class Usage(
        val input: Int = 0,
        val output: Int = 0,
        val reasoning: Int = 0,
        val cost: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
        val latency: List<Int> = emptyList(),
    ) {
        operator fun plus(other: Usage) = Usage(
            input + other.input,
            output + other.output,
            reasoning + other.reasoning,
            cost.add(other.cost).setScale(6, RoundingMode.HALF_UP),
            latency + other.latency,
        )
    }

    private data class Cover(val rate: Double?, val method: String?, val judge: Usage)

    private data class FactHits(val hits: List<Boolean>, val usage: Usage)

    private data class JudgeScore(
        val mean: Double? = null,
        val correct: Double? = null,
        val unambiguous: Double? = null,
        val grounded: Double? = null,
        val distractors: Double? = null,
        val language: Double? = null,
        val rate: Double? = null,
        val cost: BigDecimal = BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP),
        val latency: List<Int> = emptyList(),
        val input: Int = 0,
        val output: Int = 0,
        val reasoning: Int = 0,
    )

    private data class SupportInput(val index: Int, val question: String, val answer: String, val citations: String)

    companion object {
        const val EVAL_USER = "eval-harness"
        const val IMAGE_INPUT_TOKENS = 1_500
    }
}
