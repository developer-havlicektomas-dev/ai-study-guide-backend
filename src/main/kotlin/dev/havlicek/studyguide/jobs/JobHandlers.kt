package dev.havlicek.studyguide.jobs

import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Component
class JobHandlers(handlers: List<JobHandler>) {
    private val byType: Map<JobType, JobHandler>

    init {
        val map = mutableMapOf<JobType, JobHandler>()
        for (handler in handlers) {
            for (type in handler.types) {
                val previous = map.put(type, handler)
                check(previous == null) { "Two handlers registered for $type" }
            }
        }
        val missing = JobType.entries.filter { it !in map }
        check(missing.isEmpty()) { "No job handler for $missing" }
        byType = map
    }

    fun require(type: JobType): JobHandler = byType.getValue(type)
}

/**
 * Dev-only stand-in. Reports one progress event per step and never calls the LLM.
 * `failTimes` fails the first N attempts after they have reported their steps, then succeeds.
 */
@Component
class DevDummyJobHandler(private val json: JsonMapper) : JobHandler {
    override val types = setOf(JobType.DEV_DUMMY)

    override fun handle(ctx: JobContext): JsonNode {
        val steps = ctx.payload.path("steps").asInt(0)
        val stepMillis = ctx.payload.path("stepMillis").asLong(0)
        val failTimes = ctx.payload.path("failTimes").asInt(0)
        if (steps !in 1..1_000 || stepMillis !in 0..60_000 || failTimes !in 0..100) {
            throw JobPermanentException("DEV_DUMMY payload is out of range")
        }
        repeat(steps) { index ->
            sleepCancellable(ctx, stepMillis)
            val done = index + 1
            ctx.progress(done * 100 / steps, "step $done/$steps")
        }
        if (ctx.attempt <= failTimes) throw IllegalStateException("dummy failed on purpose")
        val result = json.createObjectNode()
        result.put("steps", steps)
        return result
    }

    private fun sleepCancellable(ctx: JobContext, totalMs: Long) {
        var left = totalMs
        while (left > 0) {
            if (ctx.isCancelled()) throw JobCancelledException()
            val slice = minOf(left, SLICE_MS)
            Thread.sleep(slice)
            left -= slice
        }
    }

    companion object {
        private const val SLICE_MS = 50L
    }
}

/** Real handlers arrive with the features that enqueue these types. A stray row fails once, without retries. */
@Component
class UnimplementedJobHandlers : JobHandler {
    override val types = setOf(
        JobType.EXTRACT_DOCUMENT,
        JobType.EMBED_DOCUMENT,
        JobType.GENERATE_STUDY_SET,
        JobType.GRADE_ATTEMPT,
    )

    override fun handle(ctx: JobContext): JsonNode? =
        throw JobPermanentException("${ctx.type} is not implemented yet")
}
