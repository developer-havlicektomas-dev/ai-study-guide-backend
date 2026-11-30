package dev.havlicek.studyguide.auth

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import java.util.UUID

/**
 * API keys are random 256-bit tokens, so a fast SHA-256 is enough to store them (bcrypt/argon2 are for low-entropy
 * passwords). Only the hash is ever stored or configured; the key itself is shown once and never logged.
 * Ported from the learning project's Security.kt (F10), with keys in Postgres instead of application.yml.
 */
object ApiKeyHasher {
    const val PREFIX = "sg_"
    const val MIN_LENGTH = 32
    private val random = SecureRandom()

    fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    fun sha256Hex(value: String): String = HexFormat.of().formatHex(sha256(value))

    /** Constant-time comparison: no early exit, so timing doesn't reveal how many bytes matched. */
    fun matches(storedHash: ByteArray, presentedKey: String): Boolean = MessageDigest.isEqual(storedHash, sha256(presentedKey))

    /** A new key: `sg_` + 64 hex chars (256 bits). */
    fun generate(): String = PREFIX + HexFormat.of().formatHex(ByteArray(32).also(random::nextBytes))
}

data class ApiKeyRecord(val id: UUID, val userId: UUID, val keyHash: ByteArray, val label: String?)

@Repository
class ApiKeyRepository(private val jdbc: JdbcClient) {

    /**
     * Looks the key up by its SHA-256 (unique index). The DB lookup can only leak timing about the *hash*, which tells
     * an attacker nothing about the key; the final check is still a constant-time [ApiKeyHasher.matches].
     */
    fun findActive(presentedKey: String): ApiKeyRecord? {
        val hash = ApiKeyHasher.sha256(presentedKey)
        val record = jdbc.sql(
            """
            SELECT k.id, k.user_id, k.key_hash, k.label
            FROM api_key k JOIN app_user u ON u.id = k.user_id
            WHERE k.key_hash = :hash AND k.revoked_at IS NULL AND u.deleted_at IS NULL
            """.trimIndent()
        ).param("hash", hash).query { rs, _ ->
            ApiKeyRecord(rs.getObject("id", UUID::class.java), rs.getObject("user_id", UUID::class.java), rs.getBytes("key_hash"), rs.getString("label"))
        }.optional().orElse(null)
        return record?.takeIf { ApiKeyHasher.matches(it.keyHash, presentedKey) }
    }

    /** Stores the hash of [rawKey] for [userId]; idempotent for the same key. */
    fun register(userId: UUID, rawKey: String, label: String) {
        require(rawKey.length >= ApiKeyHasher.MIN_LENGTH) { "API keys must be at least ${ApiKeyHasher.MIN_LENGTH} characters" }
        jdbc.sql(
            """
            INSERT INTO api_key (user_id, key_hash, label) VALUES (:userId, :hash, :label)
            ON CONFLICT (key_hash) DO NOTHING
            """.trimIndent()
        ).param("userId", userId).param("hash", ApiKeyHasher.sha256(rawKey)).param("label", label).update()
    }

    fun revoke(rawKey: String): Int = jdbc.sql("UPDATE api_key SET revoked_at = now() WHERE key_hash = :hash AND revoked_at IS NULL")
        .param("hash", ApiKeyHasher.sha256(rawKey)).update()
}
