package dev.havlicek.studyguide.study

import com.openai.errors.OpenAIServiceException
import dev.havlicek.studyguide.intake.DocumentStatus
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobHandler
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.Plan
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** GENERATE_STUDY_SET. Quotes are checked against stored page text. The note itself is not logged. */
@Component
class GenerateStudySetHandler(
    private val sets: StudySetStore,
    private val documents: DocumentStore,
    private val generator: StudyGenerator,
    private val json: JsonMapper,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override val types = setOf(JobType.GENERATE_STUDY_SET)

    override fun handle(ctx: JobContext): JsonNode = try {
        generate(ctx)
    } catch (e: JobCancelledException) {
        throw e
    } catch (e: JobPermanentException) {
        throw e
    } catch (e: Exception) {
        if (!isPermanentProviderRejection(e)) throw e
        // A 400 is the request, not a blip. Retrying it spends the same call again.
        log.warn("study job {} rejected by the provider (HTTP 400); not retrying", ctx.jobId)
        throw JobPermanentException("The AI provider rejected the study request", "LLM_BAD_RESPONSE")
    }

    private fun generate(ctx: JobContext): JsonNode {
        val id = studySetId(ctx)
        val existing = sets.findForUser(ctx.userId, id) ?: throw JobPermanentException("Study set not found", "NOT_FOUND")
        if (existing.status == "READY" && existing.answerType != null) return result(existing)
        if (!sets.markRunning(id, ctx.userId)) throw JobPermanentException("Study set not found", "NOT_FOUND")
        if (ctx.isCancelled()) throw JobCancelledException()
        val pages = pages(ctx, existing.documentIds)
        val generation = generator.generate(
            StudyGenerationRequest(
                studySetId = id,
                userId = ctx.userId,
                plan = plan(ctx),
                jobId = ctx.jobId,
                pages = pages,
                kinds = existing.kinds.map { StudyKind.valueOf(it) }.toSet(),
                quizSize = existing.options.quizSize,
                difficulty = existing.options.difficulty,
                language = existing.language,
                flashcardCount = existing.options.flashcardCount,
                testCounts = TestCounts(
                    existing.options.mcqCount,
                    existing.options.trueFalseCount,
                    existing.options.shortAnswerCount,
                ),
                progress = StudyProgress(
                    cancelled = { ctx.isCancelled() },
                    onWindow = { label, done, total ->
                        val percent = (done * 100 / total).coerceIn(1, 99)
                        ctx.progress(percent, "$label $done/$total")
                    },
                ),
            ),
        )
        if (!sets.saveReady(id, ctx.userId, generation)) throw JobPermanentException("Study set not found", "NOT_FOUND")
        log.info(
            "study set={} job={} answerType={} requested={} returned={} dropped={}",
            id, ctx.jobId, generation.answerType, generation.validation.requested,
            generation.validation.returned, generation.validation.droppedCount,
        )
        return result(id, generation)
    }

    private fun pages(ctx: JobContext, documentIds: List<UUID>): List<PageSource> {
        val pages = mutableListOf<PageSource>()
        documentIds.forEachIndexed { index, documentId ->
            val document = documents.findForUser(ctx.userId, documentId)
                ?: throw JobPermanentException("Document not found", "NOT_FOUND")
            if (document.status != DocumentStatus.READY) {
                throw JobPermanentException("Document is not ready", "DOCUMENT_NOT_READY")
            }
            documents.pages(documentId).forEach { page ->
                pages += PageSource(documentId, index + 1, page.pageNo, page.text, document.title)
            }
        }
        return pages
    }

    private fun studySetId(ctx: JobContext): UUID {
        val raw = ctx.payload.path("studySetId").asString("")
        if (raw.isBlank()) throw JobPermanentException("GENERATE_STUDY_SET payload is missing studySetId")
        return runCatching { UUID.fromString(raw) }.getOrElse {
            throw JobPermanentException("GENERATE_STUDY_SET payload has a bad studySetId")
        }
    }

    private fun plan(ctx: JobContext): Plan =
        runCatching { Plan.valueOf(ctx.payload.path("plan").asString("FREE")) }.getOrDefault(Plan.FREE)

    private fun result(row: StudySetRecord): JsonNode = json.createObjectNode().apply {
        put("studySetId", row.id.toString())
        put("answerType", row.answerType)
        put("returned", row.validation?.returned ?: 0)
        put("requested", row.validation?.requested ?: 0)
        put("droppedCount", row.validation?.droppedCount ?: 0)
    }

    private fun result(id: UUID, generation: StudyGeneration): JsonNode = json.createObjectNode().apply {
        put("studySetId", id.toString())
        put("answerType", generation.answerType)
        put("returned", generation.validation.returned)
        put("requested", generation.validation.requested)
        put("droppedCount", generation.validation.droppedCount)
    }
}

/**
 * OpenAI 400 `invalid_request_error` (including `invalid_json_schema`) is deterministic.
 * The job should fail on the first attempt. The ledger row is already written by the gateway.
 */
internal fun isPermanentProviderRejection(error: Throwable): Boolean {
    val chain = generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(12)
    return chain.any { it is OpenAIServiceException && it.statusCode() == 400 }
}
