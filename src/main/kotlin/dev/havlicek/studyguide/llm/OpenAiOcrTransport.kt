package dev.havlicek.studyguide.llm

import com.openai.client.OpenAIClient
import com.openai.core.RequestOptions
import com.openai.models.Reasoning
import com.openai.models.ReasoningEffort
import com.openai.models.responses.EasyInputMessage
import com.openai.models.responses.Response
import com.openai.models.responses.ResponseCreateParams
import com.fasterxml.jackson.databind.json.JsonMapper
import com.openai.models.responses.ResponseFormatTextConfig
import com.openai.models.responses.ResponseFormatTextJsonSchemaConfig
import com.openai.models.responses.ResponseInputContent
import com.openai.models.responses.ResponseInputImage
import com.openai.models.responses.ResponseInputItem
import com.openai.models.responses.ResponseInputText
import com.openai.models.responses.ResponseTextConfig
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.Base64
import java.util.Locale

/**
 * OCR through the official OpenAI Java client.
 *
 * Spring AI's Responses mapper always sends image `detail: auto`. This call sets `detail: high`,
 * `store: false`, the OCR profile's reasoning effort, and a strict JSON schema. The gateway still
 * owns the guard, the profile, the safety identifier, and the ledger row. The image and the
 * transcription are not logged.
 */
@Component
@ConditionalOnProperty(name = ["studyguide.ocr.transport"], havingValue = "openai", matchIfMissing = true)
class OpenAiOcrTransport(private val client: OpenAIClient) : OcrTransport {
    override fun complete(spec: OcrCallSpec): OcrRaw {
        val params = ocrRequest(spec)
        val options = RequestOptions.builder().timeout(spec.timeout).build()
        val response = client.responses().create(params, options)
        return OcrRaw(outputText(response), tokens(response))
    }
}

internal fun ocrRequest(spec: OcrCallSpec): ResponseCreateParams {
    val dataUrl = "data:${spec.mimeType};base64," + Base64.getEncoder().encodeToString(spec.image)
    val image = ResponseInputContent.ofInputImage(
        ResponseInputImage.builder()
            .detail(detail(spec.detail))
            .imageUrl(dataUrl)
            .build(),
    )
    val text = ResponseInputContent.ofInputText(ResponseInputText.builder().text(spec.userText).build())
    val user = ResponseInputItem.ofEasyInputMessage(
        EasyInputMessage.builder()
            .role(EasyInputMessage.Role.USER)
            .contentOfResponseInputMessageContentList(listOf(text, image))
            .build(),
    )
    val builder = ResponseCreateParams.builder()
        .model(spec.model)
        .instructions(spec.systemText)
        .inputOfResponse(listOf(user))
        .store(false)
        .safetyIdentifier(spec.safetyIdentifier)
        .text(ResponseTextConfig.builder().format(strictSchema(spec.jsonSchema, spec.schemaName)).build())
    spec.maxOutputTokens?.let { builder.maxOutputTokens(it.toLong()) }
    spec.effort?.let { effort ->
        builder.reasoning(Reasoning.builder().effort(ReasoningEffort.of(effort.lowercase(Locale.ROOT))).build())
    }
    return builder.build()
}

private fun detail(value: String): ResponseInputImage.Detail = when (value) {
    "high" -> ResponseInputImage.Detail.HIGH
    "low" -> ResponseInputImage.Detail.LOW
    else -> ResponseInputImage.Detail.AUTO
}

/**
 * `ObjectMappers` and `Builder.strict` are Kotlin-internal in the OpenAI SDK, so this module cannot
 * call them directly. They are public on the JVM; Spring AI calls the same methods from Java.
 * Reflection keeps the schema mapper the SDK configured (plain Jackson cannot read `Schema`).
 */
private val SCHEMA_MAPPER: JsonMapper = Class.forName("com.openai.core.ObjectMappers")
    .getMethod("jsonMapper")
    .invoke(null) as JsonMapper

private val STRICT = ResponseFormatTextJsonSchemaConfig.Builder::class.java
    .getMethod("strict", Boolean::class.javaPrimitiveType)

private fun strictSchema(jsonSchema: String, name: String): ResponseFormatTextConfig {
    val schema = SCHEMA_MAPPER.readValue(jsonSchema, ResponseFormatTextJsonSchemaConfig.Schema::class.java)
    val builder = ResponseFormatTextJsonSchemaConfig.builder().name(name).schema(schema)
    STRICT.invoke(builder, true)
    return ResponseFormatTextConfig.ofJsonSchema(builder.build())
}

private fun outputText(response: Response): String {
    val text = StringBuilder()
    for (item in response.output()) {
        val message = item.message().orElse(null) ?: continue
        for (content in message.content()) {
            content.outputText().ifPresent { output -> text.append(output.text()) }
        }
    }
    return text.toString()
}

/**
 * Typed usage accessors throw when a backend omits a field. A missing count is stored as zero;
 * the call is still booked.
 */
private fun tokens(response: Response): TokenUsage {
    val usage = response.usage().orElse(null) ?: return TokenUsage()
    return try {
        val input = usage.inputTokens().toInt().coerceAtLeast(0)
        val output = usage.outputTokens().toInt().coerceAtLeast(0)
        val cached = usage.inputTokensDetails().cachedTokens().toInt().coerceIn(0, input)
        val reasoning = usage.outputTokensDetails().reasoningTokens().toInt().coerceAtLeast(0)
        TokenUsage(input, cached, output, reasoning)
    } catch (_: Exception) {
        TokenUsage()
    }
}
