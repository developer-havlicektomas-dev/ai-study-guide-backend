package dev.havlicek.studyguide.api

import com.openai.errors.OpenAIInvalidDataException
import com.openai.errors.OpenAIIoException
import com.openai.errors.OpenAIServiceException
import com.openai.errors.PermissionDeniedException
import com.openai.errors.RateLimitException
import com.openai.errors.UnauthorizedException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.multipart.MultipartException
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler
import java.io.InterruptedIOException
import java.net.URI
import java.util.concurrent.TimeoutException

/**
 * Every error the API returns: a stable machine-readable `code` (RFC 9457 ProblemDetail extension member) plus the
 * HTTP status. Clients switch on `code`, never on `detail` (human text, may change and will be localized en/cs).
 * Ported from the learning project (F10). Budget codes (Phase 2) are distinct so clients can tell a kill
 * switch from a daily cap, a monthly cap and the dev/eval budget.
 */
enum class ErrorCode(val status: HttpStatus, val title: String) {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Request validation failed"),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "Invalid request"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Missing or invalid credentials"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Forbidden"),
    EMAIL_NOT_VERIFIED(HttpStatus.FORBIDDEN, "Email not verified"),
    CONSENT_REQUIRED(HttpStatus.FORBIDDEN, "Consent required"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
    CONFLICT(HttpStatus.CONFLICT, "Conflict"),
    DOCUMENT_NOT_READY(HttpStatus.CONFLICT, "Document is not ready"),
    KIND_NOT_AVAILABLE(HttpStatus.UNPROCESSABLE_CONTENT, "Study kind is not available yet"),
    NOTE_TOO_LONG(HttpStatus.UNPROCESSABLE_CONTENT, "Note is too long"),
    UNPROCESSABLE(HttpStatus.UNPROCESSABLE_CONTENT, "The request cannot be processed"),
    PLAN_FEATURE_LOCKED(HttpStatus.PAYMENT_REQUIRED, "This feature is not included in the current plan"),
    PAYLOAD_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE, "Request body too large"),
    UNSUPPORTED_MEDIA(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
    TOO_MANY_PAGES(HttpStatus.UNPROCESSABLE_CONTENT, "Too many pages"),
    TOO_MANY_FILES(HttpStatus.UNPROCESSABLE_CONTENT, "Too many files"),
    QUOTA_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "Daily quota used up"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Too many requests"),
    LLM_DISABLED(HttpStatus.SERVICE_UNAVAILABLE, "LLM features are switched off"),
    GLOBAL_DAILY_CAP_REACHED(HttpStatus.TOO_MANY_REQUESTS, "Daily LLM spend cap reached"),
    MONTHLY_CAP_REACHED(HttpStatus.TOO_MANY_REQUESTS, "Monthly LLM budget used up"),
    DEV_BUDGET_REACHED(HttpStatus.SERVICE_UNAVAILABLE, "Dev and eval LLM budget reached"),
    LLM_RATE_LIMITED(HttpStatus.SERVICE_UNAVAILABLE, "The AI provider is rate limiting us"),
    LLM_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "The AI provider is unavailable"),
    LLM_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "The AI provider did not answer in time"),
    LLM_BAD_RESPONSE(HttpStatus.BAD_GATEWAY, "The AI provider rejected or garbled the request"),
    BILLING_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "The billing provider is unavailable"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");

    /** RFC 9457 "type": a stable URI per code. */
    val type: URI = URI.create("urn:studyguide:error:" + name.lowercase().replace('_', '-'))

    fun problem(detail: String?, properties: Map<String, Any?> = emptyMap()): ProblemDetail =
        ProblemDetail.forStatusAndDetail(status, detail ?: title).also { p ->
            p.type = type
            p.title = title
            p.setProperty("code", name)
            properties.forEach { (k, v) -> if (v != null) p.setProperty(k, v) }
        }
}

/** Base for errors that already know their code, extra ProblemDetail members and headers. */
open class ApiException(
    val code: ErrorCode,
    message: String,
    val properties: Map<String, Any?> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
) : RuntimeException(message)

/** Upstream LLM failure, classified into a safe code + message (the provider's own message is only logged). */
data class UpstreamFailure(val code: ErrorCode, val detail: String, val retryAfterSeconds: Long? = null)

object UpstreamErrors {
    private val log = LoggerFactory.getLogger(UpstreamErrors::class.java)

    /** Walks the cause chain (Spring AI and Reactor wrap the SDK exception) and maps provider errors. */
    fun classify(error: Throwable): UpstreamFailure? {
        val chain = generateSequence(error) { it.cause.takeIf { c -> c !== it } }.take(12).toList()
        if (chain.any { it is TimeoutException || it is InterruptedIOException }) {
            return UpstreamFailure(ErrorCode.LLM_TIMEOUT, "The AI provider did not answer in time. Please retry in a moment.")
        }
        for (e in chain) {
            when (e) {
                is RateLimitException -> return UpstreamFailure(ErrorCode.LLM_RATE_LIMITED, "The AI provider is busy. Please retry shortly.", 30)
                is UnauthorizedException, is PermissionDeniedException -> {
                    log.error("AI provider rejected our credentials ({}), check OPENAI_API_KEY", e.javaClass.simpleName)
                    return UpstreamFailure(ErrorCode.LLM_UNAVAILABLE, "The AI provider is unavailable. Please retry later.", 60)
                }
                is OpenAIServiceException ->
                    return if (e.statusCode() >= 500) UpstreamFailure(ErrorCode.LLM_UNAVAILABLE, "The AI provider is unavailable. Please retry later.", 15)
                    else UpstreamFailure(ErrorCode.LLM_BAD_RESPONSE, "The AI provider rejected the request (HTTP ${e.statusCode()}).")
                is OpenAIIoException -> return UpstreamFailure(ErrorCode.LLM_UNAVAILABLE, "Could not reach the AI provider. Please retry later.", 15)
                is OpenAIInvalidDataException -> return UpstreamFailure(ErrorCode.LLM_BAD_RESPONSE, "The AI provider returned an unreadable response.")
            }
        }
        return null
    }
}

/**
 * The one place that turns exceptions into RFC 9457 `application/problem+json` responses. Spring MVC's own
 * exceptions (bad JSON, unknown route, 405, ...) come from [ResponseEntityExceptionHandler] and get a `code` too.
 * 5xx never contain exception messages or stack traces.
 */
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun api(e: ApiException): ResponseEntity<ProblemDetail> = respond(e.code.problem(e.message, e.properties), e.headers)

    /** Malformed multipart. The size ceiling is [handleMaxUploadSizeExceededException], which the base class already owns. */
    @ExceptionHandler(MultipartException::class)
    fun multipart(@Suppress("UNUSED_PARAMETER") e: MultipartException): ResponseEntity<ProblemDetail> =
        respond(ErrorCode.INVALID_REQUEST.problem("Could not read the upload"))

    /** Servlet ceiling above the plan limit. The plan limit itself is enforced while the file is copied. */
    override fun handleMaxUploadSizeExceededException(
        ex: MaxUploadSizeExceededException, headers: HttpHeaders, status: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> = handleExceptionInternal(
        ex, ErrorCode.PAYLOAD_TOO_LARGE.problem("File exceeds the upload limit"), headers, status, request,
    ) ?: ResponseEntity.status(status).body(ErrorCode.PAYLOAD_TOO_LARGE.problem("File exceeds the upload limit"))

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException) = respond(ErrorCode.INVALID_REQUEST.problem(e.message))

    @ExceptionHandler(NoSuchElementException::class)
    fun notFound(e: NoSuchElementException) = respond(ErrorCode.NOT_FOUND.problem(e.message))

    @ExceptionHandler(AccessDeniedException::class)
    fun forbidden(e: AccessDeniedException) = respond(ErrorCode.FORBIDDEN.problem("You are not allowed to do this"))

    /** Everything else: an upstream LLM failure (503/504/502) or a bug (500). Logged here, never echoed. */
    @ExceptionHandler(Exception::class)
    fun unexpected(e: Exception): ResponseEntity<ProblemDetail> {
        val upstream = UpstreamErrors.classify(e)
        return if (upstream != null) {
            log.warn("Upstream LLM call failed: {} ({})", upstream.code, e.javaClass.name)
            respond(upstream.code.problem(upstream.detail), upstream.retryAfterSeconds?.let { mapOf(HttpHeaders.RETRY_AFTER to it.toString()) }.orEmpty())
        } else {
            log.error("Unhandled exception {}", e.javaClass.name)
            respond(ErrorCode.INTERNAL_ERROR.problem("Something went wrong on our side."))
        }
    }

    /** @Valid body: list every field error, so a form can show them next to the inputs. */
    override fun handleMethodArgumentNotValid(
        ex: MethodArgumentNotValidException, headers: HttpHeaders, status: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> = ResponseEntity.status(status).headers(headers).body(
        ErrorCode.VALIDATION_FAILED.problem(
            "${ex.bindingResult.errorCount} invalid field(s)",
            mapOf("errors" to ex.bindingResult.fieldErrors.map { mapOf("field" to it.field, "message" to it.defaultMessage) }),
        )
    )

    override fun handleHandlerMethodValidationException(
        ex: HandlerMethodValidationException, headers: HttpHeaders, status: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any> = ResponseEntity.status(status).headers(headers).body(
        ErrorCode.VALIDATION_FAILED.problem(
            "Invalid parameters",
            mapOf("errors" to ex.parameterValidationResults.flatMap { r ->
                r.resolvableErrors.map { mapOf("field" to r.methodParameter.parameterName, "message" to it.defaultMessage) }
            }),
        )
    )

    /** Framework errors (malformed JSON, unknown route, wrong method, ...) keep Spring's status, gain our `code`. */
    override fun handleExceptionInternal(
        ex: Exception, body: Any?, headers: HttpHeaders, statusCode: HttpStatusCode, request: WebRequest,
    ): ResponseEntity<Any>? {
        val problem = (body as? ProblemDetail) ?: ProblemDetail.forStatus(statusCode)
        if (problem.properties?.containsKey("code") != true) {
            problem.setProperty("code", codeFor(statusCode).name)
        }
        if (statusCode.is5xxServerError) problem.detail = codeFor(statusCode).title
        return super.handleExceptionInternal(ex, problem, headers, statusCode, request)
    }

    private fun codeFor(status: HttpStatusCode) = when (status.value()) {
        400 -> ErrorCode.INVALID_REQUEST
        401 -> ErrorCode.UNAUTHENTICATED
        402 -> ErrorCode.PLAN_FEATURE_LOCKED
        403 -> ErrorCode.FORBIDDEN
        404 -> ErrorCode.NOT_FOUND
        409 -> ErrorCode.CONFLICT
        413 -> ErrorCode.PAYLOAD_TOO_LARGE
        415 -> ErrorCode.UNSUPPORTED_MEDIA
        422 -> ErrorCode.TOO_MANY_PAGES
        429 -> ErrorCode.RATE_LIMITED
        502 -> ErrorCode.BILLING_UNAVAILABLE
        503 -> ErrorCode.LLM_UNAVAILABLE
        else -> if (status.is4xxClientError) ErrorCode.INVALID_REQUEST else ErrorCode.INTERNAL_ERROR
    }

    private fun respond(problem: ProblemDetail, headers: Map<String, String> = emptyMap()): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(problem.status).headers { h -> headers.forEach(h::set) }.body(problem)
}
