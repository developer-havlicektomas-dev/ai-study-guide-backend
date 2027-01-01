package dev.havlicek.studyguide.llm

/**
 * Pins the chat model for this thread and any thread it starts.
 *
 * [ModelProfiles] copies the pin onto the resolved profile and leaves effort, max output tokens and
 * timeout alone. Embeddings are not pinned. Production never sets this. The eval harness does, so each
 * job can be measured on luna and on terra without a second gateway.
 *
 * Child threads inherit the pin (study windows, the OCR pool). A nested [use] replaces it for the
 * judge call and puts the previous model back afterwards.
 */
object EvalModelPin {
    private val local = object : InheritableThreadLocal<String?>() {}

    fun current(): String? = local.get()?.takeIf { it.isNotBlank() }

    fun <T> use(model: String, block: () -> T): T {
        val previous = local.get()
        local.set(model)
        try {
            return block()
        } finally {
            if (previous == null) local.remove() else local.set(previous)
        }
    }
}
