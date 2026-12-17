package dev.havlicek.studyguide.billing

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Talks to a local HTTP server, not RevenueCat. Confirms the v2 path, bearer header, pagination,
 * and that a 404 is an empty list. The key in this file is a dummy.
 */
class RevenueCatClientTest {
    private val json = JsonMapper.builder().build()

    @Test
    fun `active entitlements follow next_page on the same host and treat 404 as none`() {
        val seen = mutableListOf<String>()
        var authorization: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            seen += path
            authorization = exchange.requestHeaders.getFirst("Authorization")
            val body = when {
                path.startsWith("/v2/projects/proj_test/customers/firebase-uid/active_entitlements") &&
                    !path.contains("starting_after") -> """
                    {"object":"list","items":[{"object":"customer.active_entitlement","entitlement_id":"other","expires_at":1700000000000}],
                     "next_page":"/v2/projects/proj_test/customers/firebase-uid/active_entitlements?limit=100&starting_after=other","url":"/v2"}
                    """.trimIndent()
                path.contains("starting_after=other") -> """
                    {"object":"list","items":[{"object":"customer.active_entitlement","entitlement_id":"pro","expires_at":1939286400000}],
                     "next_page":null,"url":"/v2"}
                    """.trimIndent()
                path.contains("/missing") -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                    return@createContext
                }
                else -> {
                    exchange.sendResponseHeaders(500, -1)
                    exchange.close()
                    return@createContext
                }
            }
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val port = server.address.port
            val client = client(port)
            val items = client.activeEntitlements("firebase-uid")
            assertEquals("Bearer test-secret-api-key", authorization)
            assertEquals(2, seen.size)
            assertTrue(seen[0].startsWith("/v2/projects/proj_test/customers/firebase-uid/active_entitlements"))
            assertEquals(listOf("other", "pro"), items.map { it.entitlementId })
            assertEquals(Instant.ofEpochMilli(1_939_286_400_000), items[1].expiresAt)
            val error = assertFailsWith<RevenueCatException> { client.activeEntitlements("broken") }
            assertTrue(error.message!!.startsWith("RevenueCat active entitlements failed with HTTP"))
            assertTrue(!error.message!!.contains("test-secret-api-key"))
            assertEquals(emptyList(), client.activeEntitlements("missing"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a next_page on another host is rejected before it is requested`() {
        var hits = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits++
            val body = """
                {"object":"list","items":[{"object":"customer.active_entitlement","entitlement_id":"pro","expires_at":null}],
                 "next_page":"https://evil.example/v2/steal","url":"/v2"}
            """.trimIndent()
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = client(server.address.port)
            val error = assertFailsWith<RevenueCatException> { client.activeEntitlements("firebase-uid") }
            assertEquals("RevenueCat next_page left the configured API host", error.message)
            assertEquals(1, hits)
        } finally {
            server.stop(0)
        }
    }

    private fun client(port: Int) = RevenueCatHttpClient(
        RevenueCatProperties(
            secretApiKey = "test-secret-api-key",
            projectId = "proj_test",
            apiBaseUrl = "http://127.0.0.1:$port",
            requestTimeout = Duration.ofSeconds(2),
        ),
        json,
    )
}
