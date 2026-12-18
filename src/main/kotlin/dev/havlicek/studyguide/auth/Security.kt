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
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.authentication.ProviderManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver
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
import dev.havlicek.studyguide.privacy.ActivityTracker
import dev.havlicek.studyguide.privacy.RateLimitInterceptor
import dev.havlicek.studyguide.privacy.UserHashInterceptor
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.UUID

const val API_KEY_HEADER = "X-API-Key"

/** Who is calling, for the whole request. API keys and Firebase ID tokens both become this principal. */
data class CurrentCaller(val userId: UUID, val via: Via, val keyLabel: String? = null) {
    enum class Via { API_KEY, FIREBASE }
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
        response.characterEncoding = StandardCharsets.UTF_8.name()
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
 * When Firebase is enabled, a request that already carries `Authorization: Bearer` is left to the resource server.
 * An invalid bearer token is rejected there and is not retried as an API key.
 */
class ApiKeyAuthenticationFilter(
    private val keys: ApiKeyRepository,
    private val firebaseEnabled: Boolean,
) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (firebaseEnabled && hasBearer(request)) {
            chain.doFilter(request, response)
            return
        }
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

    private fun hasBearer(request: HttpServletRequest): Boolean =
        request.getHeader(HttpHeaders.AUTHORIZATION)?.trim()?.startsWith("Bearer", ignoreCase = true) == true

    companion object {
        val WWW_AUTHENTICATE = mapOf(HttpHeaders.WWW_AUTHENTICATE to "ApiKey header=\"$API_KEY_HEADER\"")
    }
}

/**
 * The RevenueCat webhook sends its own `Authorization` value, which may start with `Bearer`.
 * That must not be parsed as a Firebase ID token. Every other route keeps the default resolver.
 */
class WebhookAwareBearerTokenResolver : BearerTokenResolver {
    private val delegate = DefaultBearerTokenResolver().apply {
        setAllowFormEncodedBodyParameter(false)
        setAllowUriQueryParameter(false)
    }

    override fun resolve(request: HttpServletRequest): String? {
        if (isRevenueCatWebhook(request)) return null
        return delegate.resolve(request)
    }

    companion object {
        fun isRevenueCatWebhook(request: HttpServletRequest): Boolean {
            val path = request.requestURI.removePrefix(request.contextPath)
            val bare = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
            return bare == "/webhooks/revenuecat"
        }
    }
}

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun apiSecurityFilterChain(
        http: HttpSecurity,
        keys: ApiKeyRepository,
        users: AppUserRepository,
        firebase: FirebaseProperties,
        @Value("\${server.port:8080}") serverPort: Int,
        @Value("\${management.server.port:0}") managementPort: Int,
    ): SecurityFilterChain {
        val decoder = if (firebase.enabled) FirebaseTokens.decoder(firebase) else null
        http {
            csrf { disable() }            // no cookies/browser sessions: CSRF needs ambient credentials, API keys and bearer tokens are explicit
            httpBasic { disable() }
            formLogin { disable() }
            logout { disable() }
            requestCache { requestCache = NullRequestCache() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            authorizeHttpRequests {
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ASYNC), permitAll)
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ERROR), permitAll)
                // /actuator/health, /actuator/health/liveness, /actuator/health/readiness. No credentials.
                authorize("/actuator/health", permitAll)
                authorize("/actuator/health/**", permitAll)
                // info and prometheus are reachable only on a different MANAGEMENT_SERVER_PORT.
                authorize(ActuatorOnManagementPort(managementPort, serverPort), permitAll)
                authorize("/actuator/**", denyAll)
                authorize("/v3/api-docs", permitAll)
                authorize("/v3/api-docs/**", permitAll)
                authorize("/swagger-ui.html", permitAll)
                authorize("/swagger-ui/**", permitAll)
                authorize("/api/v1/plans", permitAll)
                // RevenueCat authenticates this POST itself. Firebase must not treat its Authorization header as a bearer token.
                authorize(HttpMethod.POST, "/webhooks/revenuecat", permitAll)
                authorize(anyRequest, authenticated)
            }
            addFilterBefore<AnonymousAuthenticationFilter>(ApiKeyAuthenticationFilter(keys, firebase.enabled))
            if (decoder != null) {
                val converter = FirebaseAuthenticationConverter(users)
                // A manager with no parent. The shared one delegates to the bean below, which would hide
                // email_not_verified and invalid-token errors behind a generic credential failure.
                val firebaseManager = ProviderManager(
                    JwtAuthenticationProvider(decoder).apply { setJwtAuthenticationConverter(converter) },
                )
                // oauth2ResourceServer().jwt(): iss, aud, exp and signature. email_verified is enforced in the converter.
                oauth2ResourceServer {
                    authenticationEntryPoint = FirebaseAuthenticationEntryPoint(firebase.projectId)
                    bearerTokenResolver = WebhookAwareBearerTokenResolver()
                    jwt {
                        jwtDecoder = decoder
                        jwtAuthenticationConverter = converter
                        authenticationManager = firebaseManager
                    }
                }
            }
            exceptionHandling {
                authenticationEntryPoint = { request, response, _ ->
                    if (firebase.enabled) {
                        ProblemResponses.write(
                            request, response,
                            ErrorCode.UNAUTHENTICATED.problem(
                                "Send a Firebase ID token in the Authorization header, or an API key in the $API_KEY_HEADER header",
                            ),
                            mapOf(HttpHeaders.WWW_AUTHENTICATE to "Bearer realm=\"${firebase.projectId}\", ApiKey header=\"$API_KEY_HEADER\""),
                        )
                    } else {
                        ProblemResponses.write(
                            request, response,
                            ErrorCode.UNAUTHENTICATED.problem("Send your API key in the $API_KEY_HEADER header"),
                            ApiKeyAuthenticationFilter.WWW_AUTHENTICATE,
                        )
                    }
                }
                accessDeniedHandler = { request, response, _ ->
                    ProblemResponses.write(request, response, ErrorCode.FORBIDDEN.problem("You are not allowed to do this"))
                }
            }
        }
        return http.build()
    }

    /** Stops Boot from creating a default user with a generated password. Requests authenticate via the filters above. */
    @Bean
    fun authenticationManager() = AuthenticationManager { throw BadCredentialsException("Use the $API_KEY_HEADER header or a Firebase ID token") }
}

/** Lets controllers take a [CurrentCaller] parameter (only reachable on authenticated routes). */
class CurrentCallerArgumentResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == CurrentCaller::class.java

    override fun resolveArgument(
        parameter: MethodParameter, mavContainer: ModelAndViewContainer?, webRequest: NativeWebRequest, binderFactory: WebDataBinderFactory?,
    ): CurrentCaller = SecurityContextHolder.getContext().authentication?.principal as? CurrentCaller
        ?: throw BadCredentialsException("Not authenticated")
}

/**
 * Actuator routes other than health are allowed only when this request arrived on the management port
 * and that port is not the public server port. Set MANAGEMENT_SERVER_PORT to a private port and
 * MANAGEMENT_ENDPOINTS to `health,info,prometheus`. On the public port those routes are denied.
 */
class ActuatorOnManagementPort(
    private val managementPort: Int,
    private val serverPort: Int,
) : RequestMatcher {
    override fun matches(request: jakarta.servlet.http.HttpServletRequest): Boolean {
        if (managementPort <= 0 || managementPort == serverPort) return false
        val path = request.requestURI.removePrefix(request.contextPath)
        if (!path.startsWith("/actuator/") && path != "/actuator") return false
        if (path == "/actuator/health" || path.startsWith("/actuator/health/")) return false
        return request.localPort == managementPort
    }
}

@Component
class CallerWebConfig(
    private val consentGate: ConsentGate,
    private val activity: ActivityTracker,
    private val userHash: UserHashInterceptor,
    private val rateLimit: RateLimitInterceptor,
) : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers += CurrentCallerArgumentResolver()
    }

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(consentGate).order(0)
        registry.addInterceptor(activity).order(1)
        registry.addInterceptor(userHash).order(2)
        registry.addInterceptor(rateLimit).order(3)
    }
}
