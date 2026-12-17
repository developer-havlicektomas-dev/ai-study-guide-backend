package dev.havlicek.studyguide.privacy

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import io.swagger.v3.oas.models.servers.Server
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.method.HandlerMethod

/**
 * The checked-in contract is `docs/openapi.json`. Live docs are off unless `OPENAPI_DOCS_ENABLED=true`.
 * Swagger UI is off unless `OPENAPI_UI_ENABLED=true`.
 *
 * springdoc-openapi 3.2.0 is the Boot 4.1 line (built on Spring Boot 4.1.2).
 */
@Configuration
class OpenApiConfig {
    @Bean
    fun studyGuideOpenApi(): OpenAPI = OpenAPI()
        .info(
            Info()
                .title("AI Study Guide API")
                .version("0.0.1")
                .description(
                    "Contract for the KMP client. Bearer is a Firebase ID token. " +
                        "X-API-Key is for dev and CI only. Errors are RFC 9457 ProblemDetail. " +
                        "Explain, ask and job events are text/event-stream. " +
                        "DELETE /api/v1/me and GET /api/v1/me/export are not consent-gated. " +
                        "Deleting the Firebase account is done by the client, not by this API.",
                ),
        )
        .addServersItem(Server().url("http://localhost:8080").description("Local"))
        .components(
            Components()
                .addSecuritySchemes(
                    "firebaseBearer",
                    SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description("Firebase ID token. Email must be verified."),
                )
                .addSecuritySchemes(
                    "devApiKey",
                    SecurityScheme()
                        .type(SecurityScheme.Type.APIKEY)
                        .`in`(SecurityScheme.In.HEADER)
                        .name("X-API-Key")
                        .description("Dev and CI only. Not for the mobile client."),
                ),
        )
        .addSecurityItem(SecurityRequirement().addList("firebaseBearer"))
        .addSecurityItem(SecurityRequirement().addList("devApiKey"))

    @Bean
    fun publicOperations(): OpenApiCustomizer = OpenApiCustomizer { api ->
        api.paths?.forEach { (path, item) ->
            item.readOperations().forEach { operation ->
                if (path == "/api/v1/plans" || path == "/webhooks/revenuecat") {
                    operation.security = emptyList()
                }
            }
        }
    }

    @Bean
    fun problemAndSse(): OperationCustomizer = OperationCustomizer { operation, handler ->
        if (operation.responses == null) {
            operation.responses = io.swagger.v3.oas.models.responses.ApiResponses()
        }
        operation.responses.addApiResponse("401", problem("Missing or invalid credentials"))
        operation.responses.addApiResponse("429", problem("Too many requests"))
        if (isSse(handler)) {
            operation.responses.addApiResponse(
                "200",
                ApiResponse().description("Server-sent events. Each event's data is JSON.")
                    .content(Content().addMediaType("text/event-stream", MediaType().schema(StringSchema()))),
            )
        }
        operation
    }

    private fun isSse(handler: HandlerMethod): Boolean {
        val produces = handler.getMethodAnnotation(org.springframework.web.bind.annotation.PostMapping::class.java)?.produces
            ?: handler.getMethodAnnotation(org.springframework.web.bind.annotation.GetMapping::class.java)?.produces
            ?: return false
        return produces.any { it.contains("text/event-stream") }
    }

    private fun problem(description: String): ApiResponse = ApiResponse()
        .description(description)
        .content(
            Content().addMediaType(
                "application/problem+json",
                MediaType().schema(
                    Schema<Any>()
                        .type("object")
                        .addProperty("type", StringSchema())
                        .addProperty("title", StringSchema())
                        .addProperty("status", Schema<Any>().type("integer"))
                        .addProperty("detail", StringSchema())
                        .addProperty("instance", StringSchema())
                        .addProperty("code", StringSchema().description("Stable machine-readable code")),
                ),
            ),
        )
}
