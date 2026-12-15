package dev.havlicek.studyguide.llm

import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.observation.ChatModelObservationContext
import org.springframework.stereotype.Component

/**
 * Books a chat-model observation that the gateway opened (it put a [CallTicket] on the context in [onStart]).
 * Calls that never go through [LlmGateway] have no ticket and are ignored, so a smoke test that uses the model
 * directly does not write a ledger row. The gateway records the same ticket itself if no observation fires
 * (a fake model, a failure before the client starts one); [CallTicket.recorded] keeps it to one row.
 * Failures — observation error, or no response — are stored as zero tokens.
 */
@Component
class LlmUsageObservationHandler(private val recorder: LlmUsageRecorder) : ObservationHandler<ChatModelObservationContext> {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun supportsContext(context: Observation.Context): Boolean = context is ChatModelObservationContext

    override fun onStart(context: ChatModelObservationContext) {
        val ticket = CallTicketHolder.get() ?: return
        context.put(CallTicketHolder.KEY, ticket)
    }

    override fun onStop(context: ChatModelObservationContext) {
        // Streaming usage is aggregated after this observation stops. The gateway records that row from the chunks.
        if (context.isStreaming) return
        val ticket = context.get(CallTicketHolder.KEY) as? CallTicket ?: return
        val response = context.response
        runCatching {
            ticket.usage = if (context.error != null || response == null) TokenUsage() else response.metadata.usage.toTokens()
            recorder.recordOnce(ticket)
        }.onFailure { log.warn("LLM usage observation failed ({})", it.javaClass.name) }
    }
}
