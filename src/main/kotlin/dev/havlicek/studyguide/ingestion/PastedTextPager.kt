package dev.havlicek.studyguide.ingestion

/**
 * Splits pasted notes into pages. A form feed (`\f`) starts a new page. A section longer than [pageChars]
 * is cut on a paragraph break (`\n\n`), then a newline, then a space, and only then in the middle of a word.
 * The result is deterministic: intake counts pages with it, and the extract job splits with it again.
 */
object PastedTextPager {
    fun split(text: String, pageChars: Int): List<String> {
        require(pageChars >= 1) { "pageChars must be positive" }
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val sections = if ('\u000C' in normalized) {
            normalized.split('\u000C').filter { it.isNotEmpty() }
        } else {
            listOf(normalized)
        }
        if (sections.isEmpty() || sections.all { it.isBlank() }) return emptyList()
        return sections.flatMap { chunk(it, pageChars) }
    }

    internal fun chunk(text: String, limit: Int): List<String> {
        val pages = mutableListOf<String>()
        var rest = text
        while (rest.length > limit) {
            val window = rest.substring(0, limit)
            val paragraph = window.lastIndexOf("\n\n")
            val newline = window.lastIndexOf('\n')
            val space = window.lastIndexOf(' ')
            val (cut, skip) = when {
                paragraph >= limit / 5 -> paragraph to 2
                newline >= limit / 5 -> newline to 1
                space >= limit / 5 -> space to 1
                else -> limit to 0
            }
            val safeCut = cut.coerceIn(1, rest.length)
            val safeSkip = skip.coerceAtMost(rest.length - safeCut)
            pages += rest.substring(0, safeCut)
            rest = rest.substring(safeCut + safeSkip)
        }
        if (rest.isNotEmpty()) pages += rest
        return pages
    }
}
