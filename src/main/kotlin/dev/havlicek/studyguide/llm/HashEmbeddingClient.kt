package dev.havlicek.studyguide.llm

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Duration
import kotlin.math.sqrt

/**
 * Deterministic stand-in selected by `studyguide.ask.embeddings=hash`.
 * Tests use it so `./gradlew build` never calls the embeddings API. Production leaves the property at openai.
 * Overlapping tokens land in the same dimensions, which is enough for the pipeline tests. Cross-language
 * recall is not this client's job.
 */
@Component
@ConditionalOnProperty(name = ["studyguide.ask.embeddings"], havingValue = "hash")
class HashEmbeddingClient : EmbeddingClient {
    override fun embed(texts: List<String>, model: String, timeout: Duration, safetyIdentifier: String): EmbeddingBatch {
        val vectors = texts.map { HashVectors.of(it) }
        return EmbeddingBatch(vectors, 0)
    }

    companion object {
        /** Ledger and metric tag. This client never calls OpenAI, so the price is zero. */
        const val MODEL = "hash"
    }
}

/** Bag-of-tokens unit vector. Empty text is a single basis vector so cosine distance stays defined. */
object HashVectors {
    fun of(text: String): FloatArray {
        val vector = FloatArray(EMBEDDING_DIMENSIONS)
        val tokens = text.lowercase().split(TOKEN).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            vector[0] = 1f
            return vector
        }
        for (token in tokens) {
            val bucket = Math.floorMod(token.hashCode(), EMBEDDING_DIMENSIONS - 1) + 1
            vector[bucket] += 1f
        }
        var sum = 0.0
        for (value in vector) sum += value * value
        val scale = 1.0 / sqrt(sum)
        for (index in vector.indices) vector[index] = (vector[index] * scale).toFloat()
        return vector
    }

    private val TOKEN = Regex("[^\\p{L}\\p{N}]+")
}
