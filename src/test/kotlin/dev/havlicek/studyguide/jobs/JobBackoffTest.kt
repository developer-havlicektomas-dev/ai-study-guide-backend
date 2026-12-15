package dev.havlicek.studyguide.jobs

import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JobBackoffTest {
    private val base = Duration.ofSeconds(1)
    private val cap = Duration.ofSeconds(60)

    @Test
    fun `equal jitter stays between half and the full exponential delay, then the cap`() {
        assertEquals(500, JobBackoff.delay(1, base, cap, 0.0).toMillis())
        assertEquals(1_000, JobBackoff.delay(1, base, cap, 1.0).toMillis())
        assertEquals(1_000, JobBackoff.delay(2, base, cap, 0.0).toMillis())
        assertEquals(2_000, JobBackoff.delay(2, base, cap, 1.0).toMillis())
        // attempt 7 → 64s, capped at 60s, then half..full
        assertEquals(30_000, JobBackoff.delay(7, base, cap, 0.0).toMillis())
        assertEquals(60_000, JobBackoff.delay(7, base, cap, 1.0).toMillis())
        val mid = JobBackoff.delay(3, base, cap, 0.25).toMillis()
        assertTrue(mid in 2_000..4_000, "expected 4s * 0.625, was $mid")
    }
}
