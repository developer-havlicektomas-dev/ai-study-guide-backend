package dev.havlicek.studyguide.eval

import dev.havlicek.studyguide.study.QuoteLocator

/**
 * Eval embeddings. The default is `openai` because hash vectors never clear the ask similarity gate,
 * so a hash run would report 0% ask grounding for every question.
 */
object AskEmbeddings {
    const val HASH_NOTE = "ask needs EVAL_EMBEDDINGS=openai"

    fun mode(raw: String?): String = raw?.trim()?.takeIf { it.isNotEmpty() } ?: "openai"

    fun usesApi(mode: String): Boolean = mode.equals("openai", ignoreCase = true)
}

/** One ask question as the harness saw it. [quotes] are the citation strings stored with the answer. */
data class AskHit(
    val fromNotes: Boolean,
    val quotes: List<String>,
)

/**
 * Ask grounded is the share of questions answered from the notes, not the general-knowledge fallback,
 * that have at least one citation [QuoteLocator] finds in the extracted pages.
 *
 * Citations are the stored chunk text, so the check is against those pages. Expected transcriptions
 * are an OCR metric (CER) and are not used here.
 */
object AskGrounding {
    fun rate(hits: List<AskHit>, extractedPages: String): Double? {
        if (hits.isEmpty()) return null
        val grounded = hits.count { hit ->
            hit.fromNotes && hit.quotes.any { quote -> QuoteLocator.locate(extractedPages, quote) != null }
        }
        return grounded.toDouble() / hits.size
    }
}
