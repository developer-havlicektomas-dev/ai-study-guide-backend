package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.llm.EMBEDDING_DIMENSIONS
import dev.havlicek.studyguide.llm.EmbeddingBatch
import dev.havlicek.studyguide.llm.EmbeddingClient
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.text.Normalizer
import java.time.Duration
import kotlin.math.sqrt

/**
 * Fake embeddings for retrieval tests. Words that name the same idea (Czech or English) share an axis,
 * so a Czech question retrieves the English note. Unrelated text is a different axis and cosine is 0.
 */
class ConceptEmbeddingClient : EmbeddingClient {
    override fun embed(texts: List<String>, model: String, timeout: Duration, safetyIdentifier: String): EmbeddingBatch =
        EmbeddingBatch(
            texts.map { vector(it) },
            texts.sumOf { (it.length + 3) / 4 }.coerceAtLeast(texts.size),
        )

    fun vector(text: String): FloatArray {
        val folded = fold(text)
        val vector = FloatArray(EMBEDDING_DIMENSIONS)
        var hit = false
        GROUPS.forEachIndexed { index, words ->
            if (words.any { folded.contains(it) }) {
                vector[index] = 1f
                hit = true
            }
        }
        if (!hit) {
            vector[64 + Math.floorMod(folded.hashCode(), EMBEDDING_DIMENSIONS - 64)] = 1f
        }
        var sum = 0.0
        for (value in vector) sum += value * value
        val scale = 1.0 / sqrt(sum)
        for (index in vector.indices) vector[index] = (vector[index] * scale).toFloat()
        return vector
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").lowercase()

    companion object {
        private val MARKS = Regex("\\p{M}+")
        val GROUPS: List<Set<String>> = listOf(
            setOf("photosynthesis", "fotosynteza", "chloroplast"),
            setOf("mitochondri"),
            setOf("westphalia"),
        )
    }
}

@TestConfiguration
class ConceptEmbeddingConfig {
    @Bean
    fun conceptEmbeddingClient(): ConceptEmbeddingClient = ConceptEmbeddingClient()
}
