package dev.kpui.backend.server

import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.testing.Contract
import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The port for the own network: its certificate, its code, and what it serves. */
class HomeNetworkTest {
    private val folder = Files.createTempDirectory("kpui-home")
    private val file = folder.resolve("data/home-network.p12")

    private fun HomeNetwork.certificate() = identity.getCertificate(HomeNetwork.ALIAS) as X509Certificate

    @Test
    fun theIdentityIsMadeOnceAndStays() {
        val first = HomeNetwork.open(8443, file)
        val again = HomeNetwork.open(8443, file)
        assertContentEquals(first.certificate().encoded, again.certificate().encoded)
        assertEquals(first.code, again.code)
        assertNotEquals(first.code, HomeNetwork.open(8443, folder.resolve("other.p12")).code)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals(listOf(file), Files.list(file.parent).use { it.toList() })
    }

    @Test
    fun theCertificateIsSignedByItselfAndNeverExpires() {
        repeat(20) {
            val certificate = HomeNetwork.open(8443, folder.resolve("$it.p12"), Instant.parse("2026-12-23T12:00:00Z")).certificate()
            certificate.verify(certificate.publicKey)
            assertEquals(Instant.parse("2026-12-22T12:00:00Z"), certificate.notBefore.toInstant())
            assertTrue(certificate.notAfter.toInstant() > Instant.parse("9999-01-01T00:00:00Z"))
            assertEquals("CN=kpui server", certificate.subjectX500Principal.name)
        }
    }

    @Test
    fun theCodeIsTheHashInLettersNobodyMixesUp() {
        // SHA-256 of the certificate's bytes, by hand: 80 bits, five at a time.
        val network = HomeNetwork.open(8443, file)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(network.certificate().encoded)
        val bits = hash.take(10).joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }
        val expected = bits.chunked(5).map { "0123456789ABCDEFGHJKMNPQRSTVWXYZ"[it.toInt(2)] }.joinToString("").chunked(4).joinToString("-")
        assertEquals(expected, network.code)
    }

    @Test
    fun theAddressesAreHttpsOnItsPort() {
        val network = HomeNetwork(8443, HomeNetwork.open(8443, file).identity) { listOf("192.168.1.5") }
        assertEquals(listOf("https://192.168.1.5:8443"), network.addresses)
        val status = ServerStatus("2026-12-23T12:00:00Z", "sqlite", 1, 1, 1, emptyList(), 0, HomeNetworkStatus(network.addresses, network.code))
        assertEquals(emptyList(), Contract.problemsWithSchema("ServerStatus", KpuiJson.encodeToString(ServerStatus.serializer(), status)))
    }

    /** A client that takes any certificate, as the apps do to read the code, and keeps the one it met. */
    private class Trusting : X509ExtendedTrustManager() {
        var met: X509Certificate? = null
        val client: HttpClient = HttpClient.newBuilder().sslContext(SSLContext.getInstance("TLS").also { it.init(null, arrayOf(this), null) }).build()

        fun get(address: String, token: String? = null): HttpResponse<String> =
            client.send(HttpRequest.newBuilder(URI(address)).apply { token?.let { header("Authorization", "Bearer $it") } }.build(), HttpResponse.BodyHandlers.ofString())

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) { met = chain.single() }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) { met = chain.single() }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) { met = chain.single() }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    @Test
    fun theAppsReachTheServerThereAndTheLiveViewDoesNot() {
        TestDatabases.open().use { db ->
            val home = HomeNetwork.open(freePort(), file)
            val plain = freePort()
            val services = Services(db, passwords = Passwords.forTests(), liveView = true, homeNetwork = home)
            val admin = runBlocking {
                services.auth.createAccount("alice", "Alice", "alice-password", "admin")
                services.auth.login("alice", "alice-password", DeviceInfo("Laptop", "linux")).accessToken
            }
            val server = httpServer(services, "127.0.0.1", plain, home).start()
            try {
                val app = Trusting()
                val there = "https://127.0.0.1:${home.port}"
                assertEquals(200, app.get("$there/healthz").statusCode())
                assertEquals(home.code, HomeNetwork.codeOf(app.met!!))
                assertEquals(200, app.get("$there/api/v1/devices", admin).statusCode())
                for (path in listOf("/live", "/live/live.js", "/api/v1/server/status", "/api/v1/server/requests")) {
                    assertEquals(404, app.get(there + path, admin).statusCode(), path)
                }

                val here = "http://127.0.0.1:$plain"
                assertEquals(200, app.get("$here/live").statusCode())
                assertTrue(home.code in app.get("$here/api/v1/server/status", admin).body())
                // Nothing is ever answered there without encryption.
                assertFalse(runCatching { app.get("http://127.0.0.1:${home.port}/healthz").statusCode() == 200 }.getOrDefault(false))
            } finally {
                server.stop(0, 1_000)
            }
        }
    }

    @Test
    fun itIsOffUnlessItHasAPortOfItsOwn() {
        fun port(vararg settings: Pair<String, String>) = ServerConfig.load(CommandLine(), mapOf(*settings)).homeNetworkPort
        assertEquals(null, port())
        assertEquals(8443, port("KPUI_HOME_NETWORK_PORT" to "8443"))
        assertFailsWith<IllegalArgumentException> { port("KPUI_HOME_NETWORK_PORT" to "8080") }
        assertFailsWith<IllegalArgumentException> { port("KPUI_HOME_NETWORK_PORT" to "70000") }
        assertFailsWith<IllegalArgumentException> { port("KPUI_HOME_NETWORK_PORT" to "8443", "KPUI_HTTP_TRUST_FORWARDED_HEADERS" to "true") }
    }
}
