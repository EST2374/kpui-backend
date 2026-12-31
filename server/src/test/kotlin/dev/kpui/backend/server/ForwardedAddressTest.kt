package dev.kpui.backend.server

import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whose request the limits per address count behind a reverse proxy, as header lines arrive over a socket. */
class ForwardedAddressTest {
    @Test
    fun theProxysAddressCountsAlsoInAHeaderLineOfItsOwn() {
        // Through a real server: the client of the other tests joins header lines of one name into one.
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        TestDatabases.open().use { db ->
            val server = httpServer(Services(db, TestClock(), Passwords.forTests(), trustForwardedHeaders = true), "127.0.0.1", port, homeNetwork = null).start()
            try {
                var claimed = 0
                fun register(address: String): Int = HttpClient.newHttpClient().use { http ->
                    val body = """{"invite_token":"guess","username":"eve","display_name":"Eve","password":"long-enough-password","device":{"name":"x","platform":"other"}}"""
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/auth/register"))
                        .header("Content-Type", "application/json")
                        // What the client sent comes first, another address each time; the proxy's line follows.
                        .header("X-Forwarded-For", "203.0.113.${++claimed}")
                        .header("X-Forwarded-For", address)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                    http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
                }
                repeat(11) { assertEquals(403, register("198.51.100.1")) }
                assertEquals(429, register("198.51.100.1"))
                assertEquals(403, register("198.51.100.2"), "another client is not affected")
            } finally {
                server.stop(0, 0)
            }
        }
    }
}
