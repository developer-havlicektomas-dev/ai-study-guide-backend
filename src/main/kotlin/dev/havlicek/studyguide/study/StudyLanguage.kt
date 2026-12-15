package dev.havlicek.studyguide.study

enum class LanguageSource {
    REQUEST,
    USER,
    NOTE,
    ;

    val wire: String get() = name.lowercase()
}

/**
 * Output language: the request, then the user's preference, then the majority language of the notes.
 * `other` (and a tie, and notes with no language) resolve to English. Only English and Czech are generated.
 */
object StudyLanguage {
    const val ENGLISH = "en"
    const val CZECH = "cs"

    fun resolve(request: String?, preferred: String?, documentLanguages: List<String?>): Pair<String, LanguageSource> {
        request?.let { return it to LanguageSource.REQUEST }
        preferred?.let { return it to LanguageSource.USER }
        return noteLanguage(documentLanguages) to LanguageSource.NOTE
    }

    /** Majority of en/cs/other. A winner of `other`, a tie, or no votes is English. */
    fun noteLanguage(documentLanguages: List<String?>): String {
        val counts = documentLanguages.mapNotNull { code ->
            when (code?.lowercase()) {
                ENGLISH, CZECH, "other" -> code.lowercase()
                else -> null
            }
        }.groupingBy { it }.eachCount()
        if (counts.isEmpty()) return ENGLISH
        val winner = counts.entries.maxWith(compareBy<Map.Entry<String, Int>>({ it.value }, { if (it.key == ENGLISH) 1 else 0 })).key
        return if (winner == CZECH) CZECH else ENGLISH
    }

    fun languageName(code: String): String = when (code) {
        ENGLISH -> "English"
        CZECH -> "Czech"
        else -> "English"
    }

    fun fallbackLabel(code: String): String = when (code) {
        CZECH -> "Obecné znalosti – NE z tvých poznámek. Nahraj více materiálu pro studijní podklady podložené poznámkami."
        else -> "General knowledge – NOT from your notes. Upload more material for a grounded study guide."
    }
}
