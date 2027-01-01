package dev.havlicek.studyguide.intake

import dev.havlicek.studyguide.auth.CurrentCaller
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class TextDocumentRequest(
    val title: String? = null,
    val text: String? = null,
) {
    override fun toString(): String = "TextDocumentRequest(titleChars=${title?.length ?: 0}, textChars=${text?.length ?: 0})"
}

@RestController
@RequestMapping("/api/v1/documents")
class DocumentController(private val documents: DocumentService) {
    /**
     * One part named `file` per upload, repeated for several files. Each file becomes its own document
     * and EXTRACT_DOCUMENT job. The body is a JSON array of `{documentId, jobId}` (202).
     * The original is not kept: the response is only the ids.
     */
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun upload(caller: CurrentCaller, request: HttpServletRequest): List<AcceptedDocument> =
        documents.acceptFiles(caller.userId, request)

    @PostMapping("/text", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun text(caller: CurrentCaller, request: HttpServletRequest, @RequestBody body: TextDocumentRequest): AcceptedDocument =
        documents.acceptText(caller.userId, request, body.title, body.text)

    @GetMapping
    fun list(caller: CurrentCaller): List<DocumentSummary> = documents.list(caller.userId)

    @GetMapping("/{id}")
    fun get(caller: CurrentCaller, @PathVariable id: UUID): DocumentDetail = documents.get(caller.userId, id)

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(caller: CurrentCaller, @PathVariable id: UUID) {
        documents.delete(caller.userId, id)
    }
}
