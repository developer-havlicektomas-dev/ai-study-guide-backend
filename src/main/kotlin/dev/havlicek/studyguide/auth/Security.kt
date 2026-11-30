package dev.havlicek.studyguide.auth

import dev.havlicek.studyguide.api.ErrorCode
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter
import org.springframework.security.web.savedrequest.NullRequestCache
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher
import org.springframework.stereotype.Component
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.util.UUID

const val API_KEY_HEADER = "X-API-Key"

/** Who is calling, for the whole request. Phase 10 adds `FIREBASE`. */
data class CurrentCaller(val userId: UUID, val via: Via, val keyLabel: String? = null) {
    enum class Via { API_KEY }
}

class CallerAuthentication(val caller: CurrentCaller) : AbstractAuthenticationToken(listOf(SimpleGrantedAuthority("ROLE_USER"))) {
    init {
        isAuthenticated = true
    }

    override fun getCredentials(): Any? = null
    override fun getPrincipal(): CurrentCaller = caller
    override fun getName(): String = caller.userId.toString()
}

/** Writes RFC 9457 bodies from filters (they run before Spring MVC, so the @RestControllerAdvice can't help there). */
object ProblemResponses {
    private val json = JsonMapper.builder().build()

    fun write(request: HttpServletRequest, response: HttpServletResponse, problem: ProblemDetail, headers: Map<String, String> = emptyMap()) {
        if (problem.instance == null) problem.instance = URI.create(request.requestURI)
        response.status = problem.status
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        headers.forEach(response::setHeader)
        val body = linkedMapOf<String, Any?>(
            "type" to problem.type.toString(), "title" to problem.title, "status" to problem.status,
            "detail" to problem.detail, "instance" to problem.instance?.toString(),
        ).filterValues { it != null } + problem.properties.orEmpty()
        json.writeValue(response.outputStream, body)
    }
}

/**
 * Stateless X-API-Key authentication. Valid key -> [CurrentCaller] for the key's user; unknown/revoked key -> 401 at
 * once. No key -> anonymous, so public endpoints (health) work and protected ones get the entry point's 401.
 */
class ApiKeyAuthenticationFilter(private val keys: ApiKeyRepository) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val presented = request.getHeader(API_KEY_HEADER)?.trim()
        if (!presented.isNullOrEmpty()) {
            val key = keys.findActive(presented)
                ?: return ProblemResponses.write(request, response, ErrorCode.UNAUTHENTICATED.problem("Unknown or revoked API key"), WWW_AUTHENTICATE)
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = CallerAuthentication(CurrentCaller(key.userId, CurrentCaller.Via.API_KEY, key.label))
            })
        }
        chain.doFilter(request, response)
    }

    companion object {
        val WWW_AUTHENTICATE = mapOf(HttpHeaders.WWW_AUTHENTICATE to "ApiKey header=\"$API_KEY_HEADER\"")
    }
}

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun apiSecurityFilterChain(http: HttpSecurity, keys: ApiKeyRepository): SecurityFilterChain {
        http {
            csrf { disable() }            // no cookies/browser sessions: CSRF needs ambient credentials, API keys are explicit
            httpBasic { disable() }
            formLogin { disable() }
            logout { disable() }
            requestCache { requestCache = NullRequestCache() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            authorizeHttpRequests {
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ASYNC), permitAll)
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ERROR), permitAll)
                authorize("/actuator/health", permitAll)
                authorize("/actuator/health/**", permitAll)
                authorize(anyRequest, authenticated)
            }
            addFilterBefore<AnonymousAuthenticationFilter>(ApiKeyAuthenticationFilter(keys))
            exceptionHandling {
                authenticationEntryPoint = { request, response, _ ->
                    ProblemResponses.write(request, response, ErrorCode.UNAUTHENTICATED.problem("Send your API key in the $API_KEY_HEADER header"),
                        ApiKeyAuthenticationFilter.WWW_AUTHENTICATE)
                }
                accessDeniedHandler = { request, response, _ ->
                    ProblemResponses.write(request, response, ErrorCode.FORBIDDEN.problem("You are not allowed to do this"))
                }
            }
        }
        return http.build()
    }

    /** API keys are the only credentials; also stops Boot from creating a default user with a generated password. */
    @Bean
    fun authenticationManager() = AuthenticationManager { throw BadCredentialsException("Use the $API_KEY_HEADER header") }
}

/** Lets controllers take a [CurrentCaller] parameter (only reachable on authenticated routes). */
class CurrentCallerArgumentResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == CurrentCaller::class.java

    override fun resolveArgument(
        parameter: MethodParameter, mavContainer: ModelAndViewContainer?, webRequest: NativeWebRequest, binderFactory: WebDataBinderFactory?,
    ): CurrentCaller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller
        ?: throw BadCredentialsException("Not authenticated")
}

@Component
class CallerWebConfig : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers += CurrentCallerArgumentResolver()
    }
}
