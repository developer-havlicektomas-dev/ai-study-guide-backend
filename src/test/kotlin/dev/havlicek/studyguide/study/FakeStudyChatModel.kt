package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.llm.response
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import reactor.core.publisher.Flux

/** Stand-in ChatModel for study tests. The real gateway still writes one llm_usage row per call. */
class FakeStudyChatModel : ChatModel {
    data class Seen(val user: String, val system: String)

    private val lock = Any()
    private val seen = mutableListOf<Seen>()
    private var inFlight = 0

    var maxInFlight: Int = 0
        private set

    @Volatile var delayMillis: Long = 0

    @Volatile var handler: (Seen) -> String = { """{"sufficient":false,"insufficientReason":"unset","title":"","overview":"","keyConcepts":[],"quiz":[]}""" }

    /** When set, [stream] emits these text chunks instead of failing. The last chunk carries token usage. */
    @Volatile var streamHandler: ((Seen) -> List<String>)? = null

    var streamCalls: Int = 0
        private set

    fun reset() {
        synchronized(lock) {
            seen.clear()
            inFlight = 0
            maxInFlight = 0
            streamCalls = 0
        }
        delayMillis = 0
        handler = { """{"sufficient":false,"insufficientReason":"unset","title":"","overview":"","keyConcepts":[],"quiz":[]}""" }
        streamHandler = null
    }

    fun calls(): List<Seen> = synchronized(lock) { seen.toList() }

    override fun call(prompt: Prompt): ChatResponse {
        val seenPrompt = Seen(
            user = prompt.instructions.filterIsInstance<UserMessage>().joinToString("\n") { it.text.orEmpty() },
            system = prompt.instructions.filterIsInstance<SystemMessage>().joinToString("\n") { it.text.orEmpty() },
        )
        synchronized(lock) {
            inFlight++
            if (inFlight > maxInFlight) maxInFlight = inFlight
        }
        try {
            if (delayMillis > 0) Thread.sleep(delayMillis)
            val text = handler(seenPrompt)
            synchronized(lock) { seen += seenPrompt }
            return response(100, 0, 40, 0, text)
        } finally {
            synchronized(lock) { inFlight-- }
        }
    }

    override fun stream(prompt: Prompt): Flux<ChatResponse> {
        synchronized(lock) { streamCalls++ }
        val handler = streamHandler ?: return Flux.error(UnsupportedOperationException("study tests do not stream"))
        return Flux.defer {
            val seenPrompt = Seen(
                user = prompt.instructions.filterIsInstance<UserMessage>().joinToString("\n") { it.text.orEmpty() },
                system = prompt.instructions.filterIsInstance<SystemMessage>().joinToString("\n") { it.text.orEmpty() },
            )
            val parts = handler(seenPrompt)
            synchronized(lock) { seen += seenPrompt }
            if (parts.isEmpty()) {
                Flux.just(response(12, 1, 4, 0, ""))
            } else {
                Flux.fromIterable(parts.mapIndexed { index, text ->
                    val last = index == parts.lastIndex
                    response(if (last) 12 else 0, if (last) 1 else 0, if (last) 4 else 0, 0, text)
                })
            }
        }
    }
}

@TestConfiguration
class FakeStudyChatConfig {
    @Bean
    @Primary
    fun fakeStudyChatModel(): FakeStudyChatModel = FakeStudyChatModel()
}
