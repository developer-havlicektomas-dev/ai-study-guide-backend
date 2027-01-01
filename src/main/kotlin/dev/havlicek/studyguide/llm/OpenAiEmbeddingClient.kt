package dev.havlicek.studyguide.llm

import com.openai.client.OpenAIClient
import com.openai.core.RequestOptions
import com.openai.models.embeddings.EmbeddingCreateParams
import com.openai.models.embeddings.EmbeddingModel
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Embeddings through the shared openai-java client.
 *
 * Spring AI's embedding auto-config stays off (`spring.ai.model.embedding=none`) so a key-less test
 * boot does not build a second client. This call uses the [OpenAIClient] bean the chat path already
 * shares. [LlmGateway] still owns the guard, the profile and the ledger row. The texts are not logged.
 */
@Component
@ConditionalOnProperty(name = ["studyguide.ask.embeddings"], havingValue = "openai", matchIfMissing = true)
class OpenAiEmbeddingClient(private val client: OpenAIClient) : EmbeddingClient {
    override fun embed(texts: List<String>, model: String, timeout: Duration): EmbeddingBatch {
        val params = EmbeddingCreateParams.builder()
            .model(EmbeddingModel.of(model))
            .inputOfArrayOfStrings(texts)
            .dimensions(EMBEDDING_DIMENSIONS.toLong())
            .build()
        val options = RequestOptions.builder().timeout(timeout).build()
        val response = client.embeddings().create(params, options)
        val ordered = response.data().sortedBy { it.index() }
        val vectors = ordered.map { item ->
            val values = item.embedding()
            FloatArray(values.size) { index -> values[index] }
        }
        val tokens = response.usage().promptTokens().toInt().coerceAtLeast(0)
        return EmbeddingBatch(vectors, tokens)
    }
}
