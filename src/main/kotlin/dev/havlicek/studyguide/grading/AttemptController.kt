package dev.havlicek.studyguide.grading

import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
class AttemptController(private val attempts: AttemptService) {
    /** 201. Questions omit the answer key, the model answer, and the rubric. */
    @PostMapping("/study-sets/{id}/attempts")
    @ResponseStatus(HttpStatus.CREATED)
    fun start(caller: CurrentCaller, @PathVariable id: UUID): StartedAttempt = attempts.start(caller.userId, id)

    /** Replaces this question's response. 409 once the attempt has been finished. Another user's attempt is 404. */
    @PutMapping("/attempts/{id}/answers/{questionId}")
    fun answer(
        caller: CurrentCaller,
        @PathVariable id: UUID,
        @PathVariable questionId: UUID,
        @RequestBody body: AnswerRequest,
    ): SavedAnswer = attempts.answer(caller.userId, id, questionId, body)

    /**
     * MCQ and true/false are scored in this request. Free-text answers enqueue one GRADE_ATTEMPT
     * and return 202 `{attemptId, jobId}`. No free-text answers return 200, the graded attempt.
     * The same Idempotency-Key returns that result again.
     */
    @PostMapping("/attempts/{id}/finish")
    fun finish(
        caller: CurrentCaller,
        request: HttpServletRequest,
        @PathVariable id: UUID,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
    ): ResponseEntity<*> = when (val result = attempts.finish(caller.userId, request, id, idempotencyKey)) {
        is FinishResult.Accepted -> ResponseEntity.accepted().body(QueuedGrade(result.attemptId, result.jobId))
        is FinishResult.Graded -> ResponseEntity.ok(result.view)
    }

    /** Scores, verdicts, and the answer key are present only when status is GRADED. */
    @GetMapping("/attempts/{id}")
    fun get(caller: CurrentCaller, @PathVariable id: UUID): AttemptView = attempts.get(caller.userId, id)
}
