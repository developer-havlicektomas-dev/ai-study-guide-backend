package dev.havlicek.studyguide.llm

import com.openai.client.OpenAIClient
import io.micrometer.observation.ObservationRegistry
import org.springframework.ai.openai.AbstractOpenAiOptions
import org.springframework.ai.openai.setup.OpenAiSetup
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * The shared openai-java client for later Batch and flex calls.
 *
 * Spring AI 2.1 builds the client that [org.springframework.ai.openai.responses.OpenAiResponsesChatModel] uses inside
 * auto-configuration and does not publish it as a bean, so there is nothing to inject without reflecting into a
 * private field. Chat stays on that model. This bean is a second client, built with the same [OpenAiSetup] helper and
 * the same `OPENAI_API_KEY` (via `spring.ai.openai.api-key`), and it is the one Batch/flex code should take.
 * An empty key is valid: the SDK then sends no Authorization header, which is what tests and a key-less boot do.
 */
@Configuration
class OpenAiClientConfig {

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean(destroyMethod = "close")
    fun openAiClient(
        @Value("\${spring.ai.openai.api-key:}") apiKey: String,
        @Value("\${spring.ai.openai.base-url:}") baseUrl: String,
        observationRegistry: ObjectProvider<ObservationRegistry>,
    ): OpenAIClient = OpenAiSetup.setupSyncClient(
        baseUrl.ifBlank { null },
        apiKey,
        null,
        null,
        null,
        null,
        false,
        false,
        null,
        AbstractOpenAiOptions.DEFAULT_TIMEOUT,
        AbstractOpenAiOptions.DEFAULT_MAX_RETRIES,
        null,
        emptyMap(),
        observationRegistry.getIfAvailable { ObservationRegistry.NOOP },
        null,
        emptyList(),
    )
}
