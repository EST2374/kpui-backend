package dev.kpui.backend.feedback

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The request GitHub gets for an issue, against a stand-in on this machine. */
class GitHubIssuesTest {
    private class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    /** Runs [block] with a tracker whose GitHub answers [status] with [answer], and what that GitHub saw. */
    private fun withGitHub(status: Int, answer: String, block: suspend (IssueTracker, List<Seen>) -> Unit) {
        val seen = mutableListOf<Seen>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                seen += Seen(
                    exchange.requestMethod, exchange.requestURI.path,
                    exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() },
                    exchange.requestBody.readBytes().decodeToString(),
                )
                val bytes = answer.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val config = FeedbackConfig("EST2374/kpui", "the-token", api = "http://127.0.0.1:${server.address.port}")
            runBlocking { block(GitHubIssues(config), seen) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun anIssueIsPostedToTheRepositoryWithTheToken() = withGitHub(201, """{"number":512,"html_url":"https://github.com/EST2374/kpui/issues/512","title":"x"}""") { tracker, seen ->
        val issue = tracker.create("[Maps] Wish: bike lanes", "Show \"bike lanes\"\n\n---\nApp: Maps\n", listOf("feedback", "enhancement"))
        assertEquals(CreatedIssue(512, "https://github.com/EST2374/kpui/issues/512"), issue)
        val request = seen.single()
        assertEquals("POST", request.method)
        assertEquals("/repos/EST2374/kpui/issues", request.path)
        assertEquals("Bearer the-token", request.headers["authorization"])
        assertEquals("application/vnd.github+json", request.headers["accept"])
        assertEquals("2022-11-28", request.headers["x-github-api-version"])
        val body = Json.parseToJsonElement(request.body).jsonObject
        assertEquals("[Maps] Wish: bike lanes", body.getValue("title").jsonPrimitive.content)
        assertEquals("Show \"bike lanes\"\n\n---\nApp: Maps\n", body.getValue("body").jsonPrimitive.content)
        assertEquals(listOf("feedback", "enhancement"), body.getValue("labels").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun aRefusalOrAnAnswerThatIsNoIssueIsNoIssue() {
        withGitHub(401, """{"message":"Bad credentials"}""") { tracker, _ -> assertNull(tracker.create("t", "b", emptyList())) }
        withGitHub(403, """{"message":"rate limit"}""") { tracker, _ -> assertNull(tracker.create("t", "b", emptyList())) }
        withGitHub(201, "<html>") { tracker, _ -> assertNull(tracker.create("t", "b", emptyList())) }
        // A redirect is not followed: the token goes to the configured host only.
        withGitHub(307, "") { tracker, seen ->
            assertNull(tracker.create("t", "b", emptyList()))
            assertEquals(1, seen.size)
        }
    }

    @Test
    fun nobodyAnswering() {
        val tracker = GitHubIssues(FeedbackConfig("EST2374/kpui", "the-token", api = "http://127.0.0.1:1"))
        assertNull(runBlocking { tracker.create("t", "b", emptyList()) })
    }
}
