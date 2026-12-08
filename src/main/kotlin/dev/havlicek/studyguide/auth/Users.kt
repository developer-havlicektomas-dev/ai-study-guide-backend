package dev.havlicek.studyguide.auth

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** Row of `app_user` (V1). Firebase fields and consent are filled from Phase 10 on. */
data class AppUser(
    val id: UUID,
    val firebaseUid: String?,
    val email: String?,
    val preferredLanguage: String?,
    val ageConfirmedAt: Instant?,
    val createdAt: Instant,
)

@Repository
class AppUserRepository(private val jdbc: JdbcClient) {

    fun findActive(id: UUID): AppUser? = jdbc.sql(
        """
        SELECT id, firebase_uid, email, preferred_language, age_confirmed_at, created_at
        FROM app_user WHERE id = :id AND deleted_at IS NULL
        """.trimIndent()
    ).param("id", id).query { rs, _ -> rs.toAppUser() }.optional().orElse(null)

    /** Idempotent: returns the existing user with this firebase_uid or creates it. */
    fun upsertByFirebaseUid(firebaseUid: String, email: String?): UUID = jdbc.sql(
        """
        INSERT INTO app_user (firebase_uid, email) VALUES (:uid, :email)
        ON CONFLICT (firebase_uid) DO UPDATE SET email = EXCLUDED.email
        RETURNING id
        """.trimIndent()
    ).param("uid", firebaseUid).param("email", email).query(UUID::class.java).single()

    private fun ResultSet.toAppUser() = AppUser(
        id = getObject("id", UUID::class.java),
        firebaseUid = getString("firebase_uid"),
        email = getString("email"),
        preferredLanguage = getString("preferred_language"),
        ageConfirmedAt = getObject("age_confirmed_at", OffsetDateTime::class.java)?.toInstant(),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
    )
}
