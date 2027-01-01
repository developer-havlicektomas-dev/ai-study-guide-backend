package dev.havlicek.studyguide.study

import com.openai.core.http.Headers
import com.openai.errors.BadRequestException
import com.openai.errors.InternalServerException
import com.openai.errors.OpenAIInvalidDataException
import dev.havlicek.studyguide.api.ApiException
import dev.havlicek.studyguide.api.ErrorCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderRejectionTest {
    @Test
    fun `an http 400 is permanent and a 503 or unreadable body is not`() {
        val rejected = ApiException(ErrorCode.LLM_BAD_RESPONSE, "The AI provider rejected the request (HTTP 400).")
            .apply { initCause(RuntimeException(badRequest())) }
        assertTrue(isPermanentProviderRejection(rejected))
        assertTrue(isPermanentProviderRejection(badRequest()))

        val unavailable = ApiException(ErrorCode.LLM_UNAVAILABLE, "busy")
            .apply { initCause(InternalServerException.builder().statusCode(503).headers(Headers.builder().build()).build()) }
        assertFalse(isPermanentProviderRejection(unavailable))
        assertFalse(isPermanentProviderRejection(OpenAIInvalidDataException("unreadable")))
    }

    private fun badRequest(): BadRequestException {
        val error = BadRequestException.builder().headers(Headers.builder().build()).build()
        assertEquals(400, error.statusCode())
        return error
    }
}
