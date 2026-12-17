package dev.havlicek.studyguide.study

import java.security.MessageDigest
import java.util.UUID

/**
 * Models put the right option first. The shuffle is seeded from the study set and the question so the
 * same question always lands in the same order, including across restarts and JVMs.
 */
object StudyShuffle {
    fun shuffled(options: List<String>, correctIndex: Int, studySetId: UUID, question: String): Pair<List<String>, Int> {
        val seed = seed(studySetId, normalize(question))
        val order = options.indices.shuffled(kotlin.random.Random(seed))
        return order.map { options[it] } to order.indexOf(correctIndex)
    }

    /** First 8 bytes of SHA-256(studySetId + "|" + normalized question), big-endian. */
    fun seed(studySetId: UUID, normalizedQuestion: String): Long {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$studySetId|$normalizedQuestion".toByteArray(Charsets.UTF_8))
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (digest[i].toLong() and 0xff)
        return value
    }

    fun normalize(text: String): String = text.trim().lowercase().replace(WHITESPACE, " ")

    /** Largest-remainder split of [total] over [weights]. The results sum to [total]. */
    fun distribute(total: Int, weights: List<Int>): List<Int> {
        if (weights.isEmpty()) return emptyList()
        val sum = weights.sum().coerceAtLeast(1)
        val exact = weights.map { total.toDouble() * it / sum }
        val base = exact.map { it.toInt() }.toMutableList()
        val left = total - base.sum()
        if (left > 0) {
            exact.withIndex().sortedByDescending { it.value - it.value.toInt() }.take(left).forEach { base[it.index]++ }
        }
        return base
    }

    private val WHITESPACE = Regex("\\s+")
}
