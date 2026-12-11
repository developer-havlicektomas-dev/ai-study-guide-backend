package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.llm.EMBEDDING_DIMENSIONS
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.util.Locale
import java.util.UUID

/** One chunk about to be stored. [content] must equal the page text from [start] until [end]. */
data class ChunkDraft(
    val pageId: UUID,
    val pageNo: Int,
    val start: Int,
    val end: Int,
    val content: String,
    val embedding: FloatArray,
)

/** A page of stored text. [toString] omits [text]. */
data class StoredPage(
    val id: UUID,
    val pageNo: Int,
    val text: String,
) {
    override fun toString(): String = "StoredPage(id=$id, pageNo=$pageNo, chars=${text.length})"
}

/**
 * A hit from the vector search. [quote] is [page text](start until end), computed in the app so the
 * citation cannot drift from Kotlin's indexing. [toString] omits the quote.
 */
data class RetrievedChunk(
    val documentId: UUID,
    val pageNo: Int,
    val start: Int,
    val end: Int,
    val quote: String,
    val similarity: Double,
) {
    override fun toString(): String =
        "RetrievedChunk(documentId=$documentId, pageNo=$pageNo, start=$start, end=$end, similarity=$similarity, chars=${quote.length})"
}

/**
 * pgvector store. Every search filters `user_id` in the SQL. There is no post-filter.
 * Cosine distance is `<=>`; similarity is `1 - distance`.
 */
@Repository
@Transactional
class ChunkStore(private val jdbc: JdbcClient) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun pages(documentId: UUID): List<StoredPage> = jdbc.sql(
        """
        SELECT id, page_no, text
        FROM document_page
        WHERE document_id = :id
        ORDER BY page_no
        """.trimIndent()
    ).param("id", documentId).query { rs, _ ->
        StoredPage(
            id = rs.getObject("id", UUID::class.java),
            pageNo = rs.getInt("page_no"),
            text = rs.getString("text"),
        )
    }.list()

    /** Replaces every chunk of this document. An empty list deletes them and writes nothing. */
    fun replace(userId: UUID, documentId: UUID, chunks: List<ChunkDraft>) {
        jdbc.sql(
            "DELETE FROM document_chunk WHERE document_id = :documentId AND user_id = :userId"
        ).param("documentId", documentId).param("userId", userId).update()
        for (chunk in chunks) {
            require(chunk.embedding.size == EMBEDDING_DIMENSIONS) { "embedding must be $EMBEDDING_DIMENSIONS dimensions" }
            require(chunk.end > chunk.start) { "chunk offsets are empty" }
            jdbc.sql(
                """
                INSERT INTO document_chunk (
                    user_id, document_id, page_id, page_no, start_offset, end_offset, content, embedding
                ) VALUES (
                    :userId, :documentId, :pageId, :pageNo, :start, :end, :content, CAST(:embedding AS vector)
                )
                """.trimIndent()
            ).param("userId", userId)
                .param("documentId", documentId)
                .param("pageId", chunk.pageId)
                .param("pageNo", chunk.pageNo)
                .param("start", chunk.start)
                .param("end", chunk.end)
                .param("content", chunk.content)
                .param("embedding", vectorLiteral(chunk.embedding))
                .update()
        }
    }

    /**
     * Nearest chunks for [userId] only. [documentIds] empty means every document that user still has.
     * The user predicate is in the WHERE clause. Rows whose offsets no longer match the page are dropped
     * here and not returned; the quote is then the page slice.
     */
    fun search(userId: UUID, documentIds: List<UUID>, query: FloatArray, limit: Int): List<RetrievedChunk> {
        require(query.size == EMBEDDING_DIMENSIONS) { "query must be $EMBEDDING_DIMENSIONS dimensions" }
        require(limit in 1..100) { "limit must be 1..100" }
        val rows = jdbc.sql(
            """
            SELECT c.document_id, c.page_no, c.start_offset, c.end_offset, p.text AS page_text,
                   1 - (c.embedding <=> CAST(:query AS vector)) AS similarity
            FROM document_chunk c
            JOIN document_page p ON p.id = c.page_id
            JOIN document d ON d.id = c.document_id AND d.deleted_at IS NULL
            WHERE c.user_id = :userId
              AND (:filterDocuments = 0 OR c.document_id = ANY(CAST(:documentIds AS uuid[])))
            ORDER BY c.embedding <=> CAST(:query AS vector)
            LIMIT :limit
            """.trimIndent()
        ).param("userId", userId)
            .param("query", vectorLiteral(query))
            .param("filterDocuments", if (documentIds.isEmpty()) 0 else 1)
            .param("documentIds", uuidArray(documentIds))
            .param("limit", limit)
            .query { rs, _ ->
                Hit(
                    documentId = rs.getObject("document_id", UUID::class.java),
                    pageNo = rs.getInt("page_no"),
                    start = rs.getInt("start_offset"),
                    end = rs.getInt("end_offset"),
                    pageText = rs.getString("page_text"),
                    similarity = rs.getDouble("similarity"),
                )
            }.list()
        return rows.mapNotNull { hit ->
            if (hit.start < 0 || hit.end > hit.pageText.length || hit.start >= hit.end) {
                log.warn(
                    "chunk offsets out of range document={} page={} start={} end={} pageChars={}",
                    hit.documentId, hit.pageNo, hit.start, hit.end, hit.pageText.length,
                )
                return@mapNotNull null
            }
            RetrievedChunk(
                documentId = hit.documentId,
                pageNo = hit.pageNo,
                start = hit.start,
                end = hit.end,
                quote = hit.pageText.substring(hit.start, hit.end),
                similarity = hit.similarity,
            )
        }
    }

    private data class Hit(
        val documentId: UUID,
        val pageNo: Int,
        val start: Int,
        val end: Int,
        val pageText: String,
        val similarity: Double,
    )
}

/** pgvector text input. Only finite floats, so a note can never change the SQL. */
internal fun vectorLiteral(values: FloatArray): String {
    val out = StringBuilder(values.size * 12 + 2)
    out.append('[')
    values.forEachIndexed { index, value ->
        require(value.isFinite()) { "embedding value is not finite" }
        if (index > 0) out.append(',')
        out.append(String.format(Locale.US, "%.8f", value.toDouble()))
    }
    out.append(']')
    return out.toString()
}

/** UUID array literal. [UUID.toString] is hex and dashes only. */
internal fun uuidArray(ids: List<UUID>): String =
    if (ids.isEmpty()) "{}" else ids.joinToString(",", "{", "}") { it.toString() }
