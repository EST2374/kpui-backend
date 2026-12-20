package dev.kpui.backend.server

import com.sun.net.httpserver.HttpServer
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.push.PushCodes
import dev.kpui.backend.push.PushConfig
import dev.kpui.backend.push.PushConfigView
import dev.kpui.backend.push.PushSubscription
import dev.kpui.backend.sync.SpaceInvitation
import dev.kpui.backend.sync.SpaceView
import io.ktor.client.call.body
import io.ktor.client.plugins.sse.ClientSSESession
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PushTest {
    /** A push server on this machine: it records what the server posts and answers [status]. */
    private class PushServer : AutoCloseable {
        class Received(val path: String, val headers: Map<String, String>, val body: ByteArray)

        val received = CopyOnWriteArrayList<Received>()

        @Volatile
        var status = 201
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
                received += Received(exchange.requestURI.path, headers, exchange.requestBody.readBytes())
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            start()
        }

        fun endpoint(name: String) = "http://127.0.0.1:${server.address.port}/$name"

        override fun close() = server.stop(0)
    }

    /** A device's side of message encryption (RFC 8291), written apart from the server's. */
    private class DeviceKeys {
        private val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private val secret = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val p256dh: String = b64(point(pair.public as ECPublicKey))
        val auth: String = b64(secret)

        fun decrypt(body: ByteArray): String {
            val buffer = ByteBuffer.wrap(body)
            val salt = ByteArray(16).also(buffer::get)
            buffer.int
            val serverPoint = ByteArray(buffer.get().toInt()).also(buffer::get)
            val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
            val parameters = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
            val serverKey = KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(ECPoint(BigInteger(1, serverPoint.copyOfRange(1, 33)), BigInteger(1, serverPoint.copyOfRange(33, 65))), parameters),
            )
            val shared = KeyAgreement.getInstance("ECDH").run {
                init(pair.private)
                doPhase(serverKey, true)
                generateSecret()
            }
            val ikm = hkdf(secret, shared, "WebPush: info".toByteArray() + byteArrayOf(0) + point(pair.public as ECPublicKey) + serverPoint, 32)
            val key = hkdf(salt, ikm, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0), 16)
            val nonce = hkdf(salt, ikm, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0), 12)
            val record = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                doFinal(ciphertext)
            }
            return record.copyOf(record.size - 1).decodeToString()
        }

        private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray =
            hmac(hmac(salt, ikm), info + byteArrayOf(1)).copyOf(length)

        private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        private fun point(key: ECPublicKey) = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

        private fun fixed(value: BigInteger): ByteArray = value.toByteArray().let { bytes ->
            if (bytes.size >= 32) bytes.copyOfRange(bytes.size - 32, bytes.size) else ByteArray(32 - bytes.size) + bytes
        }
    }

    private companion object {
        fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun pushTest(block: suspend ServerTest.(PushServer) -> Unit) = PushServer().use { server ->
        serverTest(eventsHeartbeat = 200.milliseconds, pushConfig = PushConfig(allowedHosts = setOf("127.0.0.1"), contact = "mailto:admin@example.org")) { block(server) }
    }

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Phone"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"android"}}""")
        }.body()
    }

    private suspend fun ServerTest.register(session: SessionView, endpoint: String, keys: DeviceKeys? = null): HttpResponse =
        client.put("/api/v1/devices/current/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            val keysJson = keys?.let { ""","keys":{"p256dh":"${it.p256dh}","auth":"${it.auth}"}""" } ?: ""
            setBody("""{"endpoint":"$endpoint"$keysJson}""")
        }

    private suspend fun ServerTest.note(session: SessionView, space: String = session.account.personalSpaceId) {
        val response = client.post("/api/v1/sync/push") {
            bearerAuth(session.accessToken)
            contentType(ContentType.Application.Json)
            setBody(
                """{"mutations":[{"mutation_id":"${UUID.randomUUID()}","space_id":"$space","collection":"notes",
                   "id":"${UUID.randomUUID()}","op":"put","payload":{"title":"Shopping","body":"secret body"}}]}""",
            )
        }
        assertTrue("\"applied\"" in response.bodyAsText())
    }

    /**
     * Makes changes with [writer] until this events stream tells of one, and returns the job that
     * keeps reading the stream; cancel it to close the stream. The stream may not listen yet when
     * the first change is made, hence the loop. It is read by one collector that stays: a
     * `first {}` would close the stream as it returns, and the server could count the device as
     * gone before the test is done with it. The changes stop before this returns, so that none is
     * still on its way when the test closes the stream.
     */
    private suspend fun ServerTest.tellOnStream(stream: ClientSSESession, writer: SessionView): Job {
        val told = CompletableDeferred<Unit>()
        val reader = stream.launch { stream.incoming.collect { if (it.event == "changed") told.complete(Unit) } }
        coroutineScope {
            launch {
                while (!told.isCompleted) {
                    note(writer)
                    delay(100)
                }
            }
            told.await()
        }
        return reader
    }

    private suspend fun problem(response: HttpResponse): Problem = KpuiJson.decodeFromString(Problem.serializer(), response.bodyAsText())

    @Test
    fun aDeviceSetsReadsAndForgetsItsEndpoint() = pushTest { server ->
        val phone = signIn()
        val config = client.get("/api/v1/push/config") { bearerAuth(phone.accessToken) }.body<PushConfigView>()
        assertEquals(65, Base64.getUrlDecoder().decode(config.vapidPublicKey).size)
        assertEquals(config, client.get("/api/v1/push/config") { bearerAuth(phone.accessToken) }.body<PushConfigView>(), "the key stays")

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.status)
        val first = register(phone, server.endpoint("up1"), DeviceKeys())
        assertEquals(HttpStatusCode.OK, first.status)
        val stored = first.body<PushSubscription>()
        assertEquals(server.endpoint("up1"), stored.endpoint)
        assertTrue(stored.encrypted)
        assertNull(stored.failingSince)
        assertFalse("auth" in first.bodyAsText(), "the secret is never sent back")

        clock.advance(Duration.ofMinutes(5))
        val replaced = register(phone, "https://ntfy.example.org/up2?up=1").body<PushSubscription>()
        assertEquals("https://ntfy.example.org/up2?up=1", replaced.endpoint)
        assertFalse(replaced.encrypted)
        assertEquals(stored.createdAt, replaced.createdAt)
        assertEquals("2026-01-15T10:05:00Z", replaced.updatedAt)
        assertEquals(replaced, client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.body<PushSubscription>())

        // Another device of the account has its own, or none.
        val laptop = signIn(device = "Laptop")
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/push") { bearerAuth(laptop.accessToken) }.status)

        repeat(2) { assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.status) }
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/push/config").status)
    }

    @Test
    fun endpointsIntoPrivateNetworksAndBrokenKeysAreRefused() = pushTest { server ->
        val phone = signIn()
        for (endpoint in listOf(
            "http://ntfy.example.org/up1", "https://10.0.0.5/up1", "https://[::1]/up1", "https://169.254.169.254/latest",
            "https://user:pw@ntfy.example.org/up1", "ntfy.example.org/up1", "http://127.0.0.2:8080/up1",
        )) {
            val response = register(phone, endpoint)
            assertEquals(HttpStatusCode.BadRequest, response.status, endpoint)
            assertEquals(listOf("endpoint"), problem(response).errors?.map { it.field }, endpoint)
        }
        val keys = DeviceKeys()
        val broken = client.put("/api/v1/devices/current/push") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"endpoint":"${server.endpoint("up1")}","keys":{"p256dh":"${keys.p256dh.dropLast(2)}AA","auth":"c2hvcnQ"}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, broken.status)
        assertEquals(listOf("keys.p256dh", "keys.auth"), problem(broken).errors?.map { it.field })
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.status, "nothing was stored")
    }

    @Test
    fun aChangeWakesTheOtherDevicesWithAnEncryptedMessageWithoutContent() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        val tablet = signIn(device = "Tablet")
        val phoneKeys = DeviceKeys()
        register(phone, server.endpoint("phone"), phoneKeys)
        register(laptop, server.endpoint("laptop"), DeviceKeys())
        register(tablet, server.endpoint("tablet"))

        assertEquals(0, services.push.flush(), "nothing changed yet")
        note(laptop)
        assertEquals(2, services.push.flush())
        // The laptop made the change; it needs no message about it.
        assertEquals(setOf("/phone", "/tablet"), server.received.map { it.path }.toSet())

        val toPhone = server.received.single { it.path == "/phone" }
        assertEquals("aes128gcm", toPhone.headers["content-encoding"])
        assertEquals("86400", toPhone.headers["ttl"])
        assertEquals("kpui-sync", toPhone.headers["topic"])
        assertTrue(toPhone.headers.getValue("authorization").startsWith("vapid t="), toPhone.headers["authorization"])
        assertEquals("""{"type":"changed"}""", phoneKeys.decrypt(toPhone.body))
        assertFalse("Shopping" in toPhone.body.decodeToString() || "changed" in toPhone.body.decodeToString())

        // A device without keys gets the same message in plain: it says nothing either.
        val toTablet = server.received.single { it.path == "/tablet" }
        assertEquals("""{"type":"changed"}""", toTablet.body.decodeToString())
        assertNull(toTablet.headers["content-encoding"])
    }

    @Test
    fun changesAreGatheredIntoOneMessagePerDeviceAndInterval() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        register(phone, server.endpoint("phone"))
        repeat(5) { note(laptop) }
        assertEquals(1, services.push.flush())
        note(laptop)
        clock.advance(Duration.ofSeconds(10))
        assertEquals(0, services.push.flush(), "the last message is ten seconds ago")
        clock.advance(Duration.ofSeconds(20))
        assertEquals(1, services.push.flush(), "the change in between is told now")
        assertEquals(0, services.push.flush())
        assertEquals(2, server.received.size)
    }

    @Test
    fun membersOfASharedSpaceAreToldOfChangesAndOfNewMembers() = pushTest { server ->
        val alice = signIn("alice")
        val bob = signIn("bob")
        val carol = signIn("carol")
        register(alice, server.endpoint("alice"))
        register(bob, server.endpoint("bob"))
        register(carol, server.endpoint("carol"))
        val space = client.post("/api/v1/spaces") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Family"}""")
        }.body<SpaceView>()
        assertEquals(1, services.push.flush(), "the owner's device lists its spaces again")
        val invitation = client.post("/api/v1/spaces/${space.id}/invitations") {
            bearerAuth(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"role":"editor"}""")
        }.body<SpaceInvitation>()
        client.post("/api/v1/spaces/join") {
            bearerAuth(bob.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"token":"${invitation.token}"}""")
        }
        clock.advance(Duration.ofMinutes(1))
        assertEquals(2, services.push.flush(), "both members learn of the new one")
        server.received.clear()

        clock.advance(Duration.ofMinutes(1))
        note(bob, space.id)
        assertEquals(1, services.push.flush())
        assertEquals(listOf("/alice"), server.received.map { it.path }, "not Bob, who wrote it, and not Carol, who is not in the space")
    }

    @Test
    fun aDeviceWithAnOpenStreamIsToldThereAndGetsAMessageIfTheStreamEndsSoonAfter() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        register(phone, server.endpoint("phone"))
        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            events.sse("/api/v1/events", request = { bearerAuth(phone.accessToken) }) {
                val reader = tellOnStream(this, laptop)
                assertTrue(services.sync.hasOpenStream(phone.device.id))
                assertEquals(0, services.push.flush(), "the stream told the phone")
                reader.cancel()
            }
            while (services.sync.hasOpenStream(phone.device.id)) delay(20)
        }
        // The phone may have left before the event arrived: one message after all.
        assertEquals(1, services.push.flush())
        assertEquals(0, services.push.flush())
        assertEquals(listOf("/phone"), server.received.map { it.path })
    }

    @Test
    fun aStreamThatEndsLongAfterItsLastChangeEarnsNoMessage() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        register(phone, server.endpoint("phone"))
        val events = builder.createClient { install(SSE) }
        withTimeout(10.seconds) {
            events.sse("/api/v1/events", request = { bearerAuth(phone.accessToken) }) {
                val reader = tellOnStream(this, laptop)
                assertEquals(0, services.push.flush())
                clock.advance(Duration.ofMinutes(21))
                reader.cancel()
            }
            while (services.sync.hasOpenStream(phone.device.id)) delay(20)
        }
        assertEquals(0, services.push.flush())
        assertTrue(server.received.isEmpty())
    }

    @Test
    fun aGoneEndpointEndsTheSubscriptionAndAFailingOneIsTriedLessOften() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        register(phone, server.endpoint("phone"))

        server.status = 503
        note(laptop)
        assertEquals(0, services.push.flush())
        assertEquals(1, server.received.size)
        val failing = client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.body<PushSubscription>()
        assertEquals("2026-01-15T10:00:00Z", failing.failingSince)
        // Still owed: tried again after 30 seconds, then after a minute more.
        clock.advance(Duration.ofSeconds(29))
        assertEquals(0, services.push.flush())
        assertEquals(1, server.received.size)
        clock.advance(Duration.ofSeconds(1))
        assertEquals(0, services.push.flush())
        assertEquals(2, server.received.size)
        clock.advance(Duration.ofSeconds(59))
        services.push.flush()
        assertEquals(2, server.received.size)
        server.status = 200
        clock.advance(Duration.ofSeconds(1))
        assertEquals(1, services.push.flush())
        assertNull(client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.body<PushSubscription>().failingSince)

        // A redirect is not followed: it could lead anywhere.
        server.status = 307
        clock.advance(Duration.ofMinutes(1))
        note(laptop)
        assertEquals(0, services.push.flush())
        assertNotNull(client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.body<PushSubscription>().failingSince)

        server.status = 410
        clock.advance(Duration.ofMinutes(1))
        assertEquals(0, services.push.flush())
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/devices/current/push") { bearerAuth(phone.accessToken) }.status)
        clock.advance(Duration.ofMinutes(10))
        note(laptop)
        val before = server.received.size
        assertEquals(0, services.push.flush())
        assertEquals(before, server.received.size, "nothing is sent to an endpoint that is gone")
    }

    @Test
    fun aTestMessageSaysWhetherPushWorks() = pushTest { server ->
        val phone = signIn()
        assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/devices/current/push/test") { bearerAuth(phone.accessToken) }.status)
        val keys = DeviceKeys()
        register(phone, server.endpoint("phone"), keys)
        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/devices/current/push/test") { bearerAuth(phone.accessToken) }.status)
        assertEquals("""{"type":"test"}""", keys.decrypt(server.received.single().body))

        server.status = 500
        val failed = client.post("/api/v1/devices/current/push/test") { bearerAuth(phone.accessToken) }
        assertEquals(HttpStatusCode.BadGateway, failed.status)
        assertEquals(PushCodes.DELIVERY_FAILED, problem(failed).code)

        val limited = client.post("/api/v1/devices/current/push/test") { bearerAuth(phone.accessToken) }
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals(ProblemCodes.RATE_LIMITED, problem(limited).code)
    }

    @Test
    fun aSignedOutDeviceGetsNothingAndRetentionForgetsItsEndpoint() = pushTest { server ->
        val phone = signIn(device = "Phone")
        val laptop = signIn(device = "Laptop")
        val tablet = signIn(device = "Tablet")
        register(phone, server.endpoint("phone"))
        register(tablet, server.endpoint("tablet"))
        client.delete("/api/v1/devices/${phone.device.id}") { bearerAuth(laptop.accessToken) }
        note(laptop)
        assertEquals(1, services.push.flush())
        assertEquals(listOf("/tablet"), server.received.map { it.path })

        suspend fun rows() = db.read { it.queryOne("SELECT COUNT(*) FROM push_subscriptions") { row -> row.getInt(1) } }
        assertEquals(2, rows())
        services.retention.runOnce()
        assertEquals(1, rows(), "the signed-out phone's endpoint is forgotten at the next run")

        // An endpoint that has failed for longer than expired things are kept goes too.
        server.status = 500
        clock.advance(Duration.ofMinutes(1))
        note(laptop)
        services.push.flush()
        clock.advance(Duration.ofDays(29))
        services.retention.runOnce()
        assertEquals(1, rows())
        clock.advance(Duration.ofDays(2))
        services.retention.runOnce()
        assertEquals(0, rows())
    }

    @Test
    fun endpointsAreInTheExportWithoutKeysAndGoWithTheAccount() = pushTest { server ->
        val phone = signIn()
        val keys = DeviceKeys()
        register(phone, server.endpoint("phone"), keys)
        val export = client.post("/api/v1/account/export") { bearerAuth(phone.accessToken) }.bodyAsBytes()
        val files = buildMap {
            ZipInputStream(ByteArrayInputStream(export)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().decodeToString())
                }
            }
        }
        val exported = files.getValue("push-subscriptions.json")
        assertTrue(server.endpoint("phone") in exported && phone.device.id in exported, exported)
        assertTrue("\"encrypted\": true" in exported, exported)
        assertFalse(keys.auth in files.values.joinToString() || keys.p256dh in files.values.joinToString(), "no keys")
        assertTrue("push-subscriptions.json" in files.getValue("README.txt"))

        val erased = client.delete("/api/v1/account") {
            bearerAuth(phone.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"password":"alice-password"}""")
        }
        assertEquals(HttpStatusCode.NoContent, erased.status)
        assertEquals(0, db.read { it.queryOne("SELECT COUNT(*) FROM push_subscriptions") { row -> row.getInt(1) } })
    }
}
