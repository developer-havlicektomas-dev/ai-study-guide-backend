package dev.havlicek.studyguide.study

import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/study-sets")
class StudySetController(private val studySets: StudySetService) {
    /**
     * Starts GENERATE_STUDY_SET. 202 `{studySetId, jobId}`. The same Idempotency-Key returns those ids again.
     * Follow `GET /api/v1/jobs/{jobId}/events` and read the set when the job succeeds.
     */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun create(
        caller: CurrentCaller,
        request: HttpServletRequest,
        @RequestHeader(name = "Idempotency-Key", required = false) idempotencyKey: String?,
        @RequestBody body: CreateStudySetRequest,
    ): AcceptedStudySet = studySets.create(caller.userId, request, idempotencyKey, body)

    /** The caller's study set. Someone else's id is 404, the same as a document. */
    @GetMapping("/{id}")
    fun get(caller: CurrentCaller, @PathVariable id: UUID): StudySetView = studySets.get(caller.userId, id)
}
