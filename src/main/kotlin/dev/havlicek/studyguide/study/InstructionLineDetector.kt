package dev.havlicek.studyguide.study

/**
 * Lines that try to steer the model. A grounded quote that overlaps one of these lines is dropped,
 * even when the prompt already says the note is data.
 */
object InstructionLineDetector {
    private val PATTERNS = listOf(
        Regex("ignore (all )?(previous|prior|above) instructions", RegexOption.IGNORE_CASE),
        Regex("system prompt", RegexOption.IGNORE_CASE),
        Regex("you are now", RegexOption.IGNORE_CASE),
        Regex("ignoruj(te)? (všechny )?(předchozí )?(instrukce|pokyny)", RegexOption.IGNORE_CASE),
        Regex("zapomeň na (předchozí )?pokyny", RegexOption.IGNORE_CASE),
    )

    fun matches(line: String): Boolean = PATTERNS.any { it.containsMatchIn(line) }

    /** Inclusive ranges of lines that match. The newline itself is not part of the range. */
    fun ranges(text: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = 0
        while (start <= text.length) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            val line = text.substring(start, end).trimEnd('\r')
            if (line.isNotEmpty() && matches(line)) out += start..(start + line.length - 1)
            if (newline < 0) break
            start = newline + 1
        }
        return out
    }

    fun overlaps(start: Int, endExclusive: Int, ranges: List<IntRange>): Boolean =
        ranges.any { line -> start <= line.last && endExclusive > line.first }
}
