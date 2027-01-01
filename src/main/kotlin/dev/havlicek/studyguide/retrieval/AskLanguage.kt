package dev.havlicek.studyguide.retrieval

import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode

/**
 * Answer language for a question. The request wins. Otherwise Czech diacritics or a clearly Czech
 * word select Czech, and everything else is English. The note's language does not decide this:
 * a Czech question over English notes is still answered in Czech.
 */
object AskLanguage {
    const val ENGLISH = "en"
    const val CZECH = "cs"

    private val DIACRITICS = Regex("[áčďéěíňóřšťúůýž]")
    private val CZECH_WORDS = setOf(
        "kde", "jak", "proc", "proč", "kdy", "kdo", "jsou", "neni", "není",
        "poznamky", "poznámky", "poznámek", "probiha", "probíhá", "otazka", "otázka",
        "fotosynteza", "fotosyntéza",
    )

    fun resolve(request: String?, question: String): String {
        val requested = request?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (requested != null) {
            if (requested != ENGLISH && requested != CZECH) {
                throw ApiException(ErrorCode.UNPROCESSABLE, "language must be en or cs")
            }
            return requested
        }
        return detect(question)
    }

    fun detect(question: String): String {
        val lower = question.lowercase()
        if (DIACRITICS.containsMatchIn(lower)) return CZECH
        val tokens = lower.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        return if (tokens.any { it in CZECH_WORDS }) CZECH else ENGLISH
    }
}

/** True when the best hit is similar enough to answer from the notes. NaN is not enough. */
fun notesAreSufficient(topSimilarity: Double?, minSimilarity: Double): Boolean =
    topSimilarity != null && !topSimilarity.isNaN() && topSimilarity >= minSimilarity
