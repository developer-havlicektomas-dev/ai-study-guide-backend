package dev.havlicek.studyguide.auth

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Row of `app_user`. Consent is "confirmed 15+" plus the terms and privacy versions. No date of birth. */
data class AppUser(
    val id: UUID,
    val firebaseUid: String?,
    val email: String?,
    val preferredLanguage: String?,
    val ageConfirmed15Plus: Boolean,
    val ageConfirmedAt: Instant?,
    val termsVersion: String?,
    val privacyVersion: String?,
    val consentedAt: Instant?,
    val createdAt: Instant,
    val lastActiveAt: Instant,
) {
    fun hasCurrentConsent(termsVersion: String, privacyVersion: String): Boolean =
        ageConfirmed15Plus && this.termsVersion == termsVersion && this.privacyVersion == privacyVersion && consentedAt != null
}

@Repository
class AppUserRepository(private val jdbc: JdbcClient) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun findActive(id: UUID): AppUser? = jdbc.sql(
        """
        SELECT id, firebase_uid, email, preferred_language, age_confirmed_15_plus, age_confirmed_at,
               terms_version, privacy_version, consented_at, created_at, last_active_at
        FROM app_user WHERE id = :id AND deleted_at IS NULL
        """.trimIndent()
    ).param("id", id).query { rs, _ -> rs.toAppUser() }.optional().orElse(null)

    /** The account whose Firebase uid is the RevenueCat app user id. Deleted users are ignored. */
    fun findActiveByFirebaseUid(firebaseUid: String): AppUser? = jdbc.sql(
        """
        SELECT id, firebase_uid, email, preferred_language, age_confirmed_15_plus, age_confirmed_at,
               terms_version, privacy_version, consented_at, created_at, last_active_at
        FROM app_user WHERE firebase_uid = :uid AND deleted_at IS NULL
        """.trimIndent()
    ).param("uid", firebaseUid).query { rs, _ -> rs.toAppUser() }.optional().orElse(null)

    /**
     * Inserts the user for this Firebase uid, or returns the one already stored.
     * `ON CONFLICT DO NOTHING` plus a follow-up select, so two concurrent first logins insert one row.
     * A later token may refresh [email]; it does not create a second user.
     */
    @Transactional
    fun upsertByFirebaseUid(firebaseUid: String, email: String?): UUID {
        require(firebaseUid.isNotBlank() && firebaseUid.length <= 128) { "firebase uid is required" }
        val storedEmail = email?.trim()?.takeIf { it.isNotEmpty() && it.length <= 320 }
        val inserted = jdbc.sql(
            """
            INSERT INTO app_user (firebase_uid, email) VALUES (:uid, :email)
            ON CONFLICT (firebase_uid) DO NOTHING
            """.trimIndent()
        ).param("uid", firebaseUid).param("email", storedEmail, Types.VARCHAR).update()
        if (inserted == 0 && storedEmail != null) {
            jdbc.sql(
                """
                UPDATE app_user SET email = :email
                WHERE firebase_uid = :uid AND deleted_at IS NULL AND email IS DISTINCT FROM :email
                """.trimIndent()
            ).param("uid", firebaseUid).param("email", storedEmail).update()
        }
        val id = jdbc.sql("SELECT id FROM app_user WHERE firebase_uid = :uid")
            .param("uid", firebaseUid).query(UUID::class.java).single()
        if (inserted == 1) log.info("Provisioned user {}", id)
        return id
    }

    /** Records 15+ confirmation and the versions the caller just accepted. The first confirmation timestamp is kept. */
    @Transactional
    fun recordConsent(userId: UUID, termsVersion: String, privacyVersion: String): AppUser? {
        val updated = jdbc.sql(
            """
            UPDATE app_user
            SET age_confirmed_15_plus = true,
                age_confirmed_at = COALESCE(age_confirmed_at, now()),
                terms_version = :terms,
                privacy_version = :privacy,
                consented_at = now()
            WHERE id = :id AND deleted_at IS NULL
            """.trimIndent()
        ).param("id", userId).param("terms", termsVersion).param("privacy", privacyVersion).update()
        if (updated != 1) return null
        return findActive(userId)
    }

    /** At most one write per UTC day. A row already stamped today is left alone. */
    fun touchLastActive(userId: UUID, now: Instant) {
        val start = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        jdbc.sql(
            """
            UPDATE app_user SET last_active_at = :now
            WHERE id = :id AND deleted_at IS NULL AND last_active_at < :start
            """.trimIndent()
        ).param("id", userId).param("now", now.atOffset(ZoneOffset.UTC)).param("start", start.atOffset(ZoneOffset.UTC)).update()
    }

    private fun ResultSet.toAppUser() = AppUser(
        id = getObject("id", UUID::class.java),
        firebaseUid = getString("firebase_uid"),
        email = getString("email"),
        preferredLanguage = getString("preferred_language"),
        ageConfirmed15Plus = getBoolean("age_confirmed_15_plus"),
        ageConfirmedAt = getObject("age_confirmed_at", OffsetDateTime::class.java)?.toInstant(),
        termsVersion = getString("terms_version"),
        privacyVersion = getString("privacy_version"),
        consentedAt = getObject("consented_at", OffsetDateTime::class.java)?.toInstant(),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
        lastActiveAt = getObject("last_active_at", OffsetDateTime::class.java).toInstant(),
    )
}
