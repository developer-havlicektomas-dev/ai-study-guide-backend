package dev.havlicek.studyguide.retrieval

import org.springframework.boot.context.properties.ConfigurationProperties

/** `studyguide.ask.*`. Similarity is cosine (1 is identical). Below [minSimilarity] the answer is not from the notes. */
@ConfigurationProperties("studyguide.ask")
data class AskProperties(
    /** Character budget for one chunk. Offsets stay inside that page's stored text. */
    val chunkChars: Int = 1_200,
    val topK: Int = 6,
    /** Inclusive. The top hit must reach this, and only hits that do are shown to the model. */
    val minSimilarity: Double = 0.30,
    /** How many chunks one embeddings call sends. */
    val embedBatchSize: Int = 64,
) {
    init {
        require(chunkChars >= 50) { "studyguide.ask.chunk-chars must be >= 50" }
        require(topK in 1..20) { "studyguide.ask.top-k must be 1..20" }
        require(minSimilarity in 0.0..1.0) { "studyguide.ask.min-similarity must be 0..1" }
        require(embedBatchSize in 1..256) { "studyguide.ask.embed-batch-size must be 1..256" }
    }
}
