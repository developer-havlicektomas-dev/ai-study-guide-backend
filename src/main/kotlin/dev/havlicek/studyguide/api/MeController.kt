package dev.havlicek.studyguide.api

import dev.havlicek.studyguide.auth.AppUser
import dev.havlicek.studyguide.auth.AppUserRepository
import dev.havlicek.studyguide.auth.CurrentCaller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

data class MeResponse(
    val id: UUID,
    val email: String?,
    val preferredLanguage: String?,
    val ageConfirmedAt: Instant?,
    val createdAt: Instant,
    val authenticatedVia: String,
) {
    companion object {
        fun of(user: AppUser, via: String) =
            MeResponse(user.id, user.email, user.preferredLanguage, user.ageConfirmedAt, user.createdAt, via)
    }
}

@RestController
@RequestMapping("/api/v1")
class MeController(private val users: AppUserRepository) {

    /** The authenticated user's profile (Phase 1: API key; Phase 10 adds Firebase ID tokens). */
    @GetMapping("/me")
    fun me(caller: CurrentCaller): MeResponse {
        val user = users.findActive(caller.userId) ?: throw ApiException(ErrorCode.UNAUTHENTICATED, "User no longer exists")
        return MeResponse.of(user, caller.via.name)
    }
}
