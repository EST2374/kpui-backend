package dev.kpui.backend.chat

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** What the homeserver is asked when an account is erased, against a stand-in on this machine. */
class SynapseAdminTest {
    private val token = "as-token-as-token-as-token-as-token"

    /** Runs [block] with a homeserver that gives [answers] in turn, and the requests it saw. */
    private fun withHomeserver(vararg answers: Pair<Int, String>, block: suspend (Homeserver, List<String>) -> Unit) {
        val seen = mutableListOf<String>()
        val next = answers.iterator()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                assertEquals("Bearer $token", exchange.requestHeaders.getFirst("Authorization"))
                seen += "${exchange.requestMethod} ${exchange.requestURI.rawPath} ${exchange.requestBody.readBytes().decodeToString()}".trim()
                val (status, answer) = next.next()
                val bytes = answer.toByteArray()
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            runBlocking { block(SynapseAdmin(config("http://127.0.0.1:${server.address.port}")), seen) }
        } finally {
            server.stop(0)
        }
    }

    private fun config(homeserver: String = "http://matrix:8008", url: String = "https://matrix.example.org", serverName: String = "example.org", token: String = this.token) =
        ChatConfig(url, homeserver, serverName, token, "matrix")

    private val noRooms = 200 to """{"joined_rooms":[],"total":0}"""
    private val deactivated = 200 to """{"id_server_unbind_result":"success"}"""
    private val anna = "%40anna%3Aexample.org"

    @Test
    fun aUserGoesWithTheRoomsItWasAloneInAndItsFiles() = withHomeserver(
        200 to """{"joined_rooms":["!alone:example.org","!shared:example.org"],"total":2}""",
        200 to """{"joined_members":1}""", 200 to """{"kicked_users":["@anna:example.org"]}""", 200 to """{"joined_members":2}""",
        deactivated, 200 to """{"deleted_media":["a","b"],"total":2}""", 200 to """{"deleted_media":[],"total":0}""",
    ) { homeserver, seen ->
        assertEquals(Erasure.DONE, homeserver.erase("@anna:example.org"))
        assertEquals(
            listOf(
                "GET /_synapse/admin/v1/users/$anna/joined_rooms",
                "GET /_synapse/admin/v1/rooms/%21alone%3Aexample.org",
                """DELETE /_synapse/admin/v1/rooms/%21alone%3Aexample.org {"purge":true}""",
                "GET /_synapse/admin/v1/rooms/%21shared%3Aexample.org",
                """POST /_synapse/admin/v1/deactivate/$anna {"erase":true}""",
                "DELETE /_synapse/admin/v1/users/$anna/media",
                "DELETE /_synapse/admin/v1/users/$anna/media",
            ),
            seen,
        )
    }

    @Test
    fun onlyTheHomeserversOwnAnswerSaysThatThereIsNoSuchUser() {
        withHomeserver(noRooms, 404 to """{"errcode":"M_NOT_FOUND","error":"User not found"}""") { homeserver, _ ->
            assertEquals(Erasure.UNKNOWN, homeserver.erase("@anna:example.org"))
        }
        // A proxy's page, or a homeserver without this API, is a mistake in the settings.
        for (answer in listOf("", "<html>", "[]", """{"errcode":"M_UNRECOGNIZED"}""")) {
            withHomeserver(noRooms, 404 to answer) { homeserver, _ -> assertEquals(Erasure.FAILED, homeserver.erase("@anna:example.org"), answer) }
            withHomeserver(404 to answer) { homeserver, _ -> assertEquals(Erasure.FAILED, homeserver.erase("@anna:example.org"), answer) }
        }
    }

    @Test
    fun aRefusalIsNotTakenForDone() {
        for (answers in listOf(
            arrayOf(401 to """{"errcode":"M_UNKNOWN_TOKEN"}"""),
            arrayOf(200 to "{}"),
            // A room that could not be deleted: the user stays until it is.
            arrayOf(200 to """{"joined_rooms":["!alone:example.org"]}""", 200 to """{"joined_members":1}""", 500 to "{}"),
            arrayOf(noRooms, 403 to "{}"),
            // Deactivated, but the files are still there.
            arrayOf(noRooms, deactivated, 500 to "{}"),
            arrayOf(noRooms, deactivated, 200 to "{}"),
            // A redirect is not followed: the token goes to the configured host only.
            arrayOf(307 to ""),
        )) {
            withHomeserver(*answers) { homeserver, seen ->
                assertEquals(Erasure.FAILED, homeserver.erase("@anna:example.org"))
                assertEquals(answers.size, seen.size)
            }
        }
        assertEquals(Erasure.FAILED, runBlocking { SynapseAdmin(config("http://127.0.0.1:1")).erase("@anna:example.org") })
    }

    @Test
    fun theSettingsAreChecked() {
        config()
        config(url = "http://localhost:8008", serverName = "localhost:8008")
        assertFailsWith<IllegalArgumentException> { config(url = "http://matrix.example.org") }
        assertFailsWith<IllegalArgumentException> { config(url = "http://matrix:8008") }
        assertFailsWith<IllegalArgumentException> { config(url = "https://matrix.example.org/") }
        assertFailsWith<IllegalArgumentException> { config(homeserver = "http://matrix.example.org:8008") }
        assertFailsWith<IllegalArgumentException> { config(serverName = "") }
        assertFailsWith<IllegalArgumentException> { config(serverName = "https://example.org") }
        assertFailsWith<IllegalArgumentException> { config(token = "short") }
        assertFalse(token in config().toString(), "the token stays out of logs")
    }
}
