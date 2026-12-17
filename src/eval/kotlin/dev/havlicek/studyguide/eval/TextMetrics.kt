package dev.havlicek.studyguide.eval

import java.text.Normalizer

/**
 * OCR distance after the same cleanup every case gets.
 * Unicode NFC, runs of whitespace become one space, then trim.
 * Case and diacritics stay, so dropping an accent is an error.
 */
object TextMetrics {
    private val WHITESPACE = Regex("\\s+")

    fun normalize(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFC).replace(WHITESPACE, " ").trim()

    /**
     * Character error rate: Levenshtein distance / length of the normalised expected text.
     * Both empty is 0. An empty expected against a non-empty actual is 1 (the rate is otherwise undefined).
     */
    fun cer(expected: String, actual: String): Double {
        val gold = normalize(expected)
        val got = normalize(actual)
        if (gold.isEmpty() && got.isEmpty()) return 0.0
        if (gold.isEmpty()) return 1.0
        return levenshtein(got, gold).toDouble() / gold.length
    }

    /** Word error rate on the same normalisation. The empty-string rule matches [cer]. */
    fun wer(expected: String, actual: String): Double {
        val gold = words(expected)
        val got = words(actual)
        if (gold.isEmpty() && got.isEmpty()) return 0.0
        if (gold.isEmpty()) return 1.0
        return levenshtein(got, gold).toDouble() / gold.size
    }

    fun words(raw: String): List<String> = normalize(raw).split(' ').filter { it.isNotEmpty() }

    fun levenshtein(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var previous = IntArray(right.length + 1) { it }
        var current = IntArray(right.length + 1)
        for (i in left.indices) {
            current[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[right.length]
    }

    fun <T> levenshtein(left: List<T>, right: List<T>): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.size
        if (right.isEmpty()) return left.size
        var previous = IntArray(right.size + 1) { it }
        var current = IntArray(right.size + 1)
        for (i in left.indices) {
            current[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[right.size]
    }

    /** Case-insensitive substring after NFC and whitespace collapsing. Diacritics still have to match. */
    fun containsFact(content: String, fact: String): Boolean {
        val needle = normalize(fact).lowercase()
        if (needle.isEmpty()) return false
        return needle in normalize(content).lowercase()
    }

    fun snippet(text: String?, limit: Int = 160): String? {
        val flat = text?.let { normalize(it) }.orEmpty()
        if (flat.isEmpty()) return null
        return flat.take(limit)
    }

    fun mean(values: List<Double>): Double? = if (values.isEmpty()) null else values.sum() / values.size

    /** Nearest-rank percentile. [p] is 0.50 or 0.95. Empty input is null. */
    fun percentile(values: List<Int>, p: Double): Int? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    fun ratio(hits: Int, total: Int): Double? = if (total <= 0) null else hits.toDouble() / total
}
