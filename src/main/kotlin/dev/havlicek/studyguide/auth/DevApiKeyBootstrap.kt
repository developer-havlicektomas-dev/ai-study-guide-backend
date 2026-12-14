package dev.havlicek.studyguide.auth

import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/** `studyguide.dev.*`: optional dev/CI user whose API key comes from the DEV_API_KEY env var (never from the repo). */
@ConfigurationProperties("studyguide.dev")
data class DevUserProperties(
    val apiKey: String? = null,
    val firebaseUid: String = "dev-local",
    val email: String = "dev@localhost",
    /** POST /api/v1/dev/llm/ping exists only when this is true. */
    val llmPingEnabled: Boolean = false,
    /** POST /api/v1/dev/jobs/dummy exists only when this is true. */
    val dummyJobsEnabled: Boolean = false,
    /** When true, the X-Plan header (or the ping body's plan) may select FREE or PRO for that request. Off in any shared environment. */
    val planOverrideEnabled: Boolean = false,
    /** PUT /api/v1/dev/entitlements/{userId} exists only when this is true. */
    val entitlementsEnabled: Boolean = false,
)

/**
 * If DEV_API_KEY is set, makes sure the dev user exists and that the SHA-256 of the key is registered for it.
 * Idempotent across restarts; the key value is never logged or stored, only its hash.
 */
@Component
class DevApiKeyBootstrap(
    private val props: DevUserProperties,
    private val users: AppUserRepository,
    private val keys: ApiKeyRepository,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        val key = props.apiKey?.trim().orEmpty()
        if (key.isEmpty()) return
        require(key.length >= ApiKeyHasher.MIN_LENGTH) { "DEV_API_KEY must be at least ${ApiKeyHasher.MIN_LENGTH} characters (use scripts/new-api-key.sh)" }
        val userId = users.upsertByFirebaseUid(props.firebaseUid, props.email)
        keys.register(userId, key, "dev (DEV_API_KEY)")
        log.info("Dev API key registered for user {} (sha256 prefix {})", userId, ApiKeyHasher.sha256Hex(key).take(8))
    }
}
