package dev.havlicek.studyguide.study

/** A piece of one page with its character range in that page's stored text ([start] inclusive, [end] exclusive). */
data class NoteChunk(val id: String, val start: Int, val end: Int, val text: String)

/**
 * Splits one page of extracted note text into ~[maxChars] chunks on paragraph, then line, then
 * sentence boundaries, keeping exact offsets so a quote can be mapped back onto the page.
 * Windows group consecutive chunks into one model call.
 */
object NoteChunker {
    private val BREAKS = listOf(Regex("\\n\\s*\\n"), Regex("\\n"), Regex("(?<=[.!?])\\s+"), Regex("\\s+"))

    fun chunk(text: String, maxChars: Int = 1_200): List<NoteChunk> {
        require(maxChars >= 50) { "maxChars must be >= 50" }
        val pieces = mutableListOf<IntRange>()
        split(text, 0, text.length, maxChars, 0, pieces)
        return pieces
            .map { trim(text, it.first, it.last + 1) }
            .filter { (s, e) -> e > s }
            .mapIndexed { i, (s, e) -> NoteChunk("C${i + 1}", s, e, text.substring(s, e)) }
    }

    /** Consecutive chunks whose total length stays within [maxChars] (a single oversized chunk gets its own window). */
    fun windows(chunks: List<NoteChunk>, maxChars: Int): List<List<NoteChunk>> =
        chunks.fold(mutableListOf<MutableList<NoteChunk>>()) { acc, c ->
            val current = acc.lastOrNull()
            if (current != null && current.sumOf { it.text.length } + c.text.length <= maxChars) current += c else acc += mutableListOf(c)
            acc
        }

    /** Greedy packing of segments separated by the coarsest break that works; recurses into finer breaks. */
    private fun split(text: String, from: Int, to: Int, max: Int, level: Int, out: MutableList<IntRange>) {
        if (to - from <= max) {
            out += from until to
            return
        }
        if (level >= BREAKS.size) {
            var s = from
            while (s < to) {
                out += s until minOf(s + max, to)
                s += max
            }
            return
        }
        val cuts = BREAKS[level].findAll(text.subSequence(from, to)).map { from + it.range.last + 1 }.toList() + to
        var segStart = from
        var packStart = from
        for (cut in cuts) {
            if (cut - packStart > max && segStart > packStart) {
                out += packStart until segStart
                packStart = segStart
            }
            if (cut - packStart > max) {
                split(text, packStart, cut, max, level + 1, out)
                packStart = cut
            }
            segStart = cut
        }
        if (packStart < to) out += packStart until to
    }

    private fun trim(text: String, start: Int, end: Int): Pair<Int, Int> {
        var s = start
        var e = end
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return s to e
    }
}

/**
 * Finds a model-reported quote in the note, tolerant of whitespace, case, typographic quotes and dashes,
 * markdown or bullet characters, and a trailing ellipsis. The range is in the original text.
 * null means the quote is not in the note.
 */
object QuoteLocator {
    private const val MIN_QUOTE_CHARS = 8
    private val QUOTE_WRAPPERS = charArrayOf('"', '\'', '\u201C', '\u201D', '\u201E', '\u2018', '\u2019', '\u201A')
    private val IGNORED = setOf('`', '*', '#', '>', '|', '\u2022', '\u25CF', '\u25AA')

    fun locate(note: String, quote: String): IntRange? {
        // Czech notes wrap citations in „ " (U+201E / U+201C). Those wrappers are not part of the page text.
        val q = normalize(quote.trim().trim(*QUOTE_WRAPPERS).removeSuffix("...").removeSuffix("\u2026").trim())
        if (q.text.length < MIN_QUOTE_CHARS) return null
        val n = normalize(note)
        val at = n.text.indexOf(q.text)
        if (at < 0) return null
        return n.origin[at]..n.origin[at + q.text.length - 1]
    }

    private class Normalized(val text: String, val origin: IntArray)

    /** Lowercase, unified quotes and dashes, whitespace runs become one space. [Normalized.origin] maps back to the input. */
    private fun normalize(s: String): Normalized {
        val sb = StringBuilder(s.length)
        val origin = IntArray(s.length)
        var lastSpace = true
        s.forEachIndexed { i, raw ->
            if (raw in IGNORED) return@forEachIndexed
            val c = when (raw) {
                '\u2018', '\u2019', '\u201A' -> '\''
                '\u201C', '\u201D', '\u201E' -> '"'
                '\u2013', '\u2014', '\u2212' -> '-'
                else -> raw.lowercaseChar()
            }
            if (c.isWhitespace()) {
                if (!lastSpace) {
                    origin[sb.length] = i
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                origin[sb.length] = i
                sb.append(c)
                lastSpace = false
            }
        }
        return Normalized(sb.toString(), origin)
    }
}
