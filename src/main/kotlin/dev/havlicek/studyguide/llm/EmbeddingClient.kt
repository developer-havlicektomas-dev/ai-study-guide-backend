package dev.havlicek.studyguide.llm

import java.time.Duration

/** text-embedding-3-small. Every stored vector and every query vector has this length. */
const val EMBEDDING_DIMENSIONS = 1536

/** One embeddings response. [inputTokens] is what the ledger bills; embeddings have no output tokens. */
data class EmbeddingBatch(
    val vectors: List<FloatArray>,
    val inputTokens: Int,
)

/**
 * The embeddings call behind [LlmGateway.embed]. The OpenAI implementation uses the shared client.
 * Tests supply a fake that returns vectors and a token count; the gateway still writes the ledger row.
 * Implementations must not log [texts].
 */
fun interface EmbeddingClient {
    fun embed(texts: List<String>, model: String, timeout: Duration, safetyIdentifier: String): EmbeddingBatch
}
