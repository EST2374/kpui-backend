package dev.kpui.backend.push

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.kpui.backend.auth.Auth
import dev.kpui.backend.auth.DeviceInfo
import dev.kpui.backend.auth.Passwords
import dev.kpui.backend.auth.Principal
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.sync.CollectionDefinition
import dev.kpui.backend.sync.Collections
import dev.kpui.backend.sync.Mutation
import dev.kpui.backend.sync.SyncEngine
import dev.kpui.backend.testing.TestClock
import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class PushSenderTest {
    /**
     * A push server on this machine whose path says how it answers: `/ok` at once with a short
     * body, `/slow` with headers and then a byte now and then, `/endless` with as many bytes as
     * the other side takes. The last two stop after [PATIENCE], so that a sender that waits for
     * the end fails its test instead of hanging it.
     */
    private class PushServer : AutoCloseable {
        val received = CopyOnWriteArrayList<String>()

        /** Counted down when a client left in the middle of an answer. */
        val left = CountDownLatch(1)
        private val threads: ExecutorService = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { exchange ->
                received += exchange.requestURI.path
                exchange.requestBody.readBytes()
                when (exchange.requestURI.path) {
                    "/slow" -> keepWriting(exchange, ByteArray(1), pause = 50)
                    "/endless" -> keepWriting(exchange, ByteArray(16 * 1024), pause = 0)
                    else -> {
                        exchange.sendResponseHeaders(201, 2)
                        exchange.responseBody.write("{}".toByteArray())
                        exchange.close()
                    }
                }
            }
            start()
        }

        private fun keepWriting(exchange: HttpExchange, bytes: ByteArray, pause: Long) {
            val end = System.nanoTime() + PATIENCE.toNanos()
            try {
                exchange.sendResponseHeaders(200, 0)
                while (System.nanoTime() < end) {
                    exchange.responseBody.write(bytes)
                    exchange.responseBody.flush()
                    if (pause > 0) Thread.sleep(pause)
                }
                exchange.close()
            } catch (_: IOException) {
                left.countDown()
            } catch (_: InterruptedException) {
                // The test is over.
            }
        }

        fun endpoint(name: String): String = "http://127.0.0.1:${server.address.port}/$name"

        override fun close() {
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private fun sender(limit: Duration) = HttpPushSender(Endpoints(setOf("127.0.0.1")), limit)

    private fun message(endpoint: String) = OutgoingPush(URI(endpoint), "{}".toByteArray(), mapOf("TTL" to "60"))

    @Test
    fun aShortAnswerIsRead(): Unit = PushServer().use { server ->
        runBlocking { assertEquals(PushOutcome.DELIVERED, sender(Duration.ofSeconds(10)).send(message(server.endpoint("ok")))) }
    }

    @Test
    fun anAnswerWithoutAnEndIsAFailureWhenTheLimitIsOver(): Unit = PushServer().use { server ->
        runBlocking {
            val (outcome, took) = measureTimedValue { sender(Duration.ofSeconds(1)).send(message(server.endpoint("slow"))) }
            assertEquals(PushOutcome.FAILED, outcome)
            assertTrue(took < 5.seconds, "took $took")
            assertTrue(server.left.await(5, TimeUnit.SECONDS), "the connection is closed, not left to the other side")
        }
    }

    @Test
    fun anAnswerThatIsTooLongIsAFailureAtOnce(): Unit = PushServer().use { server ->
        runBlocking {
            val (outcome, took) = measureTimedValue { sender(Duration.ofMinutes(1)).send(message(server.endpoint("endless"))) }
            assertEquals(PushOutcome.FAILED, outcome)
            assertTrue(took < 5.seconds, "took $took")
            assertTrue(server.left.await(5, TimeUnit.SECONDS), "the rest is not read")
        }
    }

    @Test
    fun messagesOnTheirWayHoldNoThreadOfTheOthers(): Unit = PushServer().use { server ->
        runBlocking(Dispatchers.Default) {
            val sender = sender(Duration.ofSeconds(4))
            val sending = List(80) { async { sender.send(message(server.endpoint("slow"))) } }
            withTimeout(10.seconds) { while (server.received.size < 80) kotlinx.coroutines.delay(10) }
            assertTrue(sending.none { it.isCompleted }, "all of them still wait for the end of an answer")
            withTimeout(1.seconds) { withContext(Dispatchers.IO) { } }
            assertEquals(setOf(PushOutcome.FAILED), sending.awaitAll().toSet())
        }
    }

    @Test
    fun aDeviceWhoseServerNeverEndsItsAnswerKeepsNoMessageFromAnother(): Unit = PushServer().use { server ->
        TestDatabases.open().use { db ->
            runBlocking {
                val clock = TestClock()
                val auth = Auth(db, clock, Passwords.forTests())
                val sync = SyncEngine(db, Collections(listOf(CollectionDefinition("items", maxPayloadBytes = 100) { emptyList() })), clock)
                val config = PushConfig(allowedHosts = setOf("127.0.0.1"))
                val push = Push(db, sync, clock, config, sender(Duration.ofSeconds(1)))
                auth.createAccount("alice", "Alice", "alice-password", Roles.MEMBER)
                suspend fun device(name: String) = auth.login("alice", "alice-password", DeviceInfo(name, "android"))
                    .let { Principal(UUID.fromString(it.account.id), UUID.fromString(it.device.id)) to it.account.personalSpaceId }

                val (writer, space) = device("Laptop")
                push.register(device("Phone").first, PushRegistration(server.endpoint("slow")))
                push.register(device("Tablet").first, PushRegistration(server.endpoint("ok")))
                suspend fun change() = sync.push(
                    writer,
                    listOf(Mutation(UUID.randomUUID().toString(), space, "items", UUID.randomUUID().toString(), "put", payload = JsonObject(emptyMap()))),
                )

                change()
                val (delivered, took) = measureTimedValue { push.flush() }
                assertEquals(1, delivered, "the tablet has its message")
                assertTrue(took < 5.seconds, "took $took")
                assertEquals(setOf("/slow", "/ok"), server.received.toSet())

                // And the next change, too.
                clock.advance(Duration.ofMinutes(5))
                change()
                assertEquals(1, push.flush())
                assertEquals(2, server.received.count { it == "/ok" })
            }
        }
    }

    private companion object {
        /** Longer than any of these tests takes, and short enough to wait for when one fails. */
        val PATIENCE: Duration = Duration.ofSeconds(20)
    }
}
