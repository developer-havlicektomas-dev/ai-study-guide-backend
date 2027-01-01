package dev.havlicek.studyguide.auth

import org.junit.jupiter.api.Test
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every POST, PUT, PATCH and DELETE on a `@RestController` must be in the consent allowlist
 * or in the explicit exempt list. A new mutating route that is in neither fails this test.
 * Conditional controllers (dev ping, dummy jobs, entitlements) are still on the classpath.
 */
class ConsentRouteCoverageTest {
    @Test
    fun `mutating routes are consented or explicitly exempt`() {
        val routes = discover()
        assertTrue(routes.any { it.method == "POST" && it.path == "/api/v1/study-sets" }, "scanner missed POST /study-sets: $routes")
        assertTrue(routes.any { it.method == "GET" && it.path == "/api/v1/plans" }, "scanner missed GET /plans: $routes")
        assertTrue(
            routes.any { it.method == "DELETE" && it.path.startsWith("/api/v1/documents/") },
            "scanner missed DELETE /documents: $routes",
        )
        assertTrue(
            routes.any { it.method == "PUT" && it.path.startsWith("/api/v1/dev/entitlements/") },
            "scanner missed PUT /dev/entitlements: $routes",
        )
        assertTrue(routes.any { it.method == "POST" && it.path == "/api/v1/dev/llm/ping" }, "scanner missed the dev ping: $routes")
        assertTrue(routes.any { it.method == "POST" && it.path == "/api/v1/dev/jobs/dummy" }, "scanner missed the dummy job: $routes")
        assertTrue(routes.any { it.method == "POST" && it.path == "/api/v1/billing/sync" }, "scanner missed POST /billing/sync: $routes")
        assertTrue(routes.any { it.method == "POST" && it.path == "/webhooks/revenuecat" }, "scanner missed the RevenueCat webhook: $routes")
        assertTrue(routes.any { it.method == "DELETE" && it.path == "/api/v1/me" }, "scanner missed DELETE /me: $routes")
        assertTrue(routes.any { it.method == "GET" && it.path == "/api/v1/me/export" }, "scanner missed GET /me/export: $routes")

        val mutating = routes.filter { it.method in MUTATING }
        assertTrue(mutating.isNotEmpty())
        val problems = mutableListOf<String>()
        for (route in mutating) {
            val sample = route.path.replace(PATH_VAR) { UUID.randomUUID().toString() }
            val required = ConsentPaths.requires(route.method, sample)
            val exempt = ConsentPaths.exempt(route.method, sample)
            if (required == exempt) {
                val why = if (required) "listed as both required and exempt" else "neither consented nor exempt"
                problems += "${route.method} ${route.path} is $why"
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/plans"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/usage"))
        assertFalse(ConsentPaths.requires("GET", "/api/v1/me/export"))
        assertFalse(ConsentPaths.requires("DELETE", "/api/v1/me"))
        assertTrue(ConsentPaths.exempt("DELETE", "/api/v1/me"))
    }

    private fun discover(): List<Route> {
        // Conditional controllers are still routes. The flags are on here so the scan keeps them.
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(
            MapPropertySource(
                "dev-flags",
                mapOf(
                    "studyguide.dev.entitlements-enabled" to "true",
                    "studyguide.dev.llm-ping-enabled" to "true",
                    "studyguide.dev.dummy-jobs-enabled" to "true",
                ),
            ),
        )
        val scanner = ClassPathScanningCandidateComponentProvider(false, environment)
        scanner.addIncludeFilter(AnnotationTypeFilter(RestController::class.java))
        val found = mutableListOf<Route>()
        for (bean in scanner.findCandidateComponents("dev.havlicek.studyguide")) {
            val className = bean.beanClassName ?: continue
            val clazz = Class.forName(className)
            val typeMapping = AnnotatedElementUtils.findMergedAnnotation(clazz, RequestMapping::class.java)
            val prefixes = typeMapping?.let { patterns(it) } ?: listOf("")
            var type: Class<*>? = clazz
            while (type != null && type != Any::class.java) {
                for (method in type.declaredMethods) {
                    val mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java) ?: continue
                    val verbs = mapping.method.map { it.name }
                    if (verbs.isEmpty()) fail("${clazz.simpleName}.${method.name} declares no HTTP method")
                    for (prefix in prefixes) {
                        for (path in patterns(mapping)) {
                            val full = join(prefix, path)
                            for (verb in verbs) found += Route(verb, full)
                        }
                    }
                }
                type = type.superclass
            }
        }
        return found.distinct()
    }

    private fun patterns(mapping: RequestMapping): List<String> {
        val raw = (mapping.path.toList() + mapping.value.toList()).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return raw.ifEmpty { listOf("") }
    }

    private fun join(prefix: String, path: String): String {
        val left = prefix.trimEnd('/')
        val right = when {
            path.isEmpty() -> ""
            path.startsWith("/") -> path
            else -> "/$path"
        }
        val full = (left + right).ifEmpty { "/" }
        return if (full.length > 1 && full.endsWith("/")) full.dropLast(1) else full
    }

    private data class Route(val method: String, val path: String)

    companion object {
        private val MUTATING = setOf("POST", "PUT", "PATCH", "DELETE")
        private val PATH_VAR = Regex("\\{[^/}]+}")
    }
}
