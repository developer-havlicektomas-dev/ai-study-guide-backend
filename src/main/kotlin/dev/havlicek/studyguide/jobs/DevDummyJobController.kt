package dev.havlicek.studyguide.jobs

import dev.havlicek.studyguide.auth.CurrentCaller
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

data class DummyJobRequest(
    val steps: Int? = null,
    val stepMillis: Long? = null,
    val failTimes: Int? = null,
)

data class AcceptedJob(val jobId: UUID)

/**
 * Enqueues a [JobType.DEV_DUMMY] job. The bean exists only when `studyguide.dev.dummy-jobs-enabled=true`,
 * the same switch pattern as the dev LLM ping. The handler does not call a model.
 */
@RestController
@RequestMapping("/api/v1/dev/jobs")
@ConditionalOnProperty(prefix = "studyguide.dev", name = ["dummy-jobs-enabled"], havingValue = "true")
class DevDummyJobController(
    private val jobs: JobService,
    private val json: JsonMapper,
) {
    @PostMapping("/dummy")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun dummy(
        caller: CurrentCaller,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestBody body: DummyJobRequest,
    ): AcceptedJob {
        val steps = body.steps ?: throw IllegalArgumentException("steps is required")
        val stepMillis = body.stepMillis ?: throw IllegalArgumentException("stepMillis is required")
        val failTimes = body.failTimes ?: 0
        require(steps in 1..1_000) { "steps must be between 1 and 1000" }
        require(stepMillis in 0..60_000) { "stepMillis must be between 0 and 60000" }
        require(failTimes in 0..100) { "failTimes must be between 0 and 100" }
        val payload = json.createObjectNode()
        payload.put("steps", steps)
        payload.put("stepMillis", stepMillis)
        payload.put("failTimes", failTimes)
        val id = jobs.enqueue(caller.userId, JobType.DEV_DUMMY, payload, idempotencyKey)
        return AcceptedJob(id)
    }
}
