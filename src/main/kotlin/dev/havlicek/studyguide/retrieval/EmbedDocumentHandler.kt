package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.intake.DocumentStatus
import dev.havlicek.studyguide.intake.DocumentStore
import dev.havlicek.studyguide.jobs.JobCancelledException
import dev.havlicek.studyguide.jobs.JobContext
import dev.havlicek.studyguide.jobs.JobHandler
import dev.havlicek.studyguide.jobs.JobPermanentException
import dev.havlicek.studyguide.jobs.JobType
import dev.havlicek.studyguide.llm.EmbedRequest
import dev.havlicek.studyguide.llm.LlmGateway
import dev.havlicek.studyguide.llm.Plan
import dev.havlicek.studyguide.study.NoteChunker
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * EMBED_DOCUMENT. Chunks each stored page with character offsets, embeds the chunks, and replaces
 * this document's vectors. A retry deletes the previous rows first. Page text is not logged.
 */
@Component
class EmbedDocumentHandler(
    private val documents: DocumentStore,
    private val chunks: ChunkStore,
    private val gateway: LlmGateway,
    private val props: AskProperties,
    private val json: JsonMapper,
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    override val types = setOf(JobType.EMBED_DOCUMENT)

    override fun handle(ctx: JobContext): JsonNode {
        val documentId = documentId(ctx)
        val plan = plan(ctx)
        val outcome = embed(ctx.userId, documentId, plan, ctx.jobId, { ctx.isCancelled() }) { percent, message ->
            ctx.progress(percent, message)
        }
        val result = json.createObjectNode()
        result.put("pageCount", outcome.pageCount)
        result.put("chunkCount", outcome.chunkCount)
        return result
    }

    /**
     * Reads the READY document, embeds its chunks and stores them.
     * [cancelled] is checked between batches. Blank pages produce no chunks and no embeddings call.
     */
    fun embed(
        userId: UUID,
        documentId: UUID,
        plan: Plan,
        jobId: UUID?,
        cancelled: () -> Boolean = { false },
        progress: (Int, String) -> Unit = { _, _ -> },
    ): EmbedOutcome {
        val document = documents.findAny(documentId) ?: throw JobPermanentException("Document not found", "NOT_FOUND")
        if (document.userId != userId || document.deletedAt != null) {
            throw JobPermanentException("Document not found", "NOT_FOUND")
        }
        if (document.status != DocumentStatus.READY) {
            throw JobPermanentException("Document is not ready", "DOCUMENT_NOT_READY")
        }
        if (cancelled()) throw JobCancelledException()
        val pages = chunks.pages(documentId)
        val drafts = pages.flatMap { page ->
            NoteChunker.chunk(page.text, props.chunkChars).map { chunk ->
                PendingChunk(page.id, page.pageNo, chunk.start, chunk.end, chunk.text)
            }
        }
        progress(15, "chunks ${drafts.size}")
        if (drafts.isEmpty()) {
            chunks.replace(userId, documentId, emptyList())
            log.info("embed document={} user={} chunks=0 calls=0", documentId, userId)
            progress(100, "chunks 0")
            return EmbedOutcome(pages.size, 0)
        }
        val vectors = ArrayList<FloatArray>(drafts.size)
        val batches = drafts.chunked(props.embedBatchSize)
        batches.forEachIndexed { index, batch ->
            if (cancelled()) throw JobCancelledException()
            val embedded = gateway.embed(
                EmbedRequest(
                    userId = userId,
                    plan = plan,
                    texts = batch.map { it.content },
                    jobId = jobId,
                ),
            )
            vectors += embedded.vectors
            val done = index + 1
            progress((15 + done * 75 / batches.size).coerceIn(0, 99), "batch $done/${batches.size}")
        }
        val stored = drafts.zip(vectors).map { (chunk, vector) ->
            ChunkDraft(chunk.pageId, chunk.pageNo, chunk.start, chunk.end, chunk.content, vector)
        }
        chunks.replace(userId, documentId, stored)
        log.info("embed document={} user={} chunks={} calls={}", documentId, userId, stored.size, batches.size)
        progress(100, "chunks ${stored.size}")
        return EmbedOutcome(pages.size, stored.size)
    }

    private fun plan(ctx: JobContext): Plan = when (ctx.payload.path("plan").asString("")) {
        Plan.PRO.name -> Plan.PRO
        else -> Plan.FREE
    }

    private fun documentId(ctx: JobContext): UUID {
        val raw = ctx.payload.path("documentId")
        if (raw.isMissingNode || raw.isNull) throw JobPermanentException("EMBED_DOCUMENT payload is missing documentId")
        return try {
            UUID.fromString(raw.asString())
        } catch (_: IllegalArgumentException) {
            throw JobPermanentException("EMBED_DOCUMENT payload has a bad documentId")
        }
    }

    private data class PendingChunk(
        val pageId: UUID,
        val pageNo: Int,
        val start: Int,
        val end: Int,
        val content: String,
    )

    data class EmbedOutcome(val pageCount: Int, val chunkCount: Int)
}
