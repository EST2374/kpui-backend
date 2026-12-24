package dev.kpui.backend.server

import dev.kpui.backend.core.Problem
import dev.kpui.backend.feedback.CreatedIssue
import dev.kpui.backend.feedback.FeedbackCodes
import dev.kpui.backend.feedback.FeedbackConfig
import dev.kpui.backend.feedback.FeedbackReceipt
import dev.kpui.backend.feedback.IssueTracker
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Feedback from the apps (kpui's docs/USER-FEEDBACK.md): a report posted without an account
 * becomes an issue. The tracker here is a list; `GitHubIssuesTest` has the request GitHub gets.
 */
class FeedbackTest {
    private class Issue(val title: String, val body: String, val labels: List<String>)

    /** Takes issues into a list, or none while [down]. */
    private class Tracker : IssueTracker {
        val issues = mutableListOf<Issue>()
        var down = false

        override suspend fun create(title: String, body: String, labels: List<String>): CreatedIssue? {
            if (down) return null
            issues += Issue(title, body, labels)
            return CreatedIssue(500L + issues.size, "https://github.com/EST2374/kpui/issues/${500 + issues.size}")
        }
    }

    private val config = FeedbackConfig("EST2374/kpui", "a-token", perHour = 3, perHourTotal = 5)

    private fun feedbackTest(block: suspend ServerTest.(Tracker) -> Unit) {
        val tracker = Tracker()
        // The limit goes by the client's address, which a proxy in front passes on.
        serverTest(trustForwardedHeaders = true, feedbackConfig = config, issueTracker = tracker) { block(tracker) }
    }

    private suspend fun ServerTest.send(json: String, from: String = "203.0.113.7"): HttpResponse = client.post("/api/v1/feedback") {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.XForwardedFor, from)
        setBody(json)
    }

    private suspend fun ServerTest.admin(vararg args: String): String {
        val out = ByteArrayOutputStream()
        val code = AdminCommand.run(services, args.toList(), "".reader().buffered(), PrintStream(out), PrintStream(out))
        assertEquals(0, code, out.toString())
        return out.toString()
    }

    private suspend fun ServerTest.contactRows(): Int = db.read { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM feedback_contacts").use { statement -> statement.executeQuery().use { it.next(); it.getInt(1) } }
    }

    @Test
    fun aServerWithoutARepositoryTakesNoFeedback() = serverTest {
        val answer = client.post("/api/v1/feedback") {
            contentType(ContentType.Application.Json)
            setBody("""{"app":"Maps","kind":"wish","text":"Show bike lanes"}""")
        }
        assertEquals(HttpStatusCode.NotFound, answer.status)
    }

    @Test
    fun aReportBecomesAnIssueAndTheContactStaysOutOfIt() = feedbackTest { tracker ->
        val answer = send(
            """{"app":"Maps","kind":"wish","text":"  Show bike lanes on the map\nLike the cycling layer.  ","kpui":"0.3.0",
               "platform":"Android 17 (API 37, SM-S928B)","contact":"anna@example.org","something_newer":true}""",
        )
        assertEquals(HttpStatusCode.Created, answer.status, answer.bodyAsText())
        assertEquals("*", answer.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(FeedbackReceipt(501, "https://github.com/EST2374/kpui/issues/501"), answer.body<FeedbackReceipt>())

        val issue = tracker.issues.single()
        assertEquals("[Maps] Wish: Show bike lanes on the map", issue.title)
        assertEquals(
            "Show bike lanes on the map\nLike the cycling layer.\n\n---\nApp: Maps\nkpui: 0.3.0\nPlatform: Android 17 (API 37, SM-S928B)\n" +
                "\nSent with the app's feedback form, without a GitHub account.\n",
            issue.body,
        )
        assertEquals(listOf("feedback", "enhancement"), issue.labels)
        assertFalse("anna" in issue.title + issue.body, "the address is not published")

        // The operator reads the address beside the issue's number, and can delete it.
        val listed = admin("feedback-contacts")
        assertTrue("#501" in listed && "anna@example.org" in listed && "issues/501" in listed, listed)
        assertTrue("Deleted" in admin("feedback-forget", "501"))
        assertTrue("No address" in admin("feedback-forget", "#501"))
        assertTrue("No sender" in admin("feedback-contacts"))
    }

    @Test
    fun theIssueSaysWhatTheSenderChoseToAddAndMentionsNothing() = feedbackTest { tracker ->
        // Without the tick there is no version and no platform; without an address no row.
        assertEquals(HttpStatusCode.Created, send("""{"app":"Notes","kind":"bug","text":"The app closes when I rotate the phone while a very long note is open, every time"}""").status)
        assertEquals(HttpStatusCode.Created, send("""{"app":"Launcher","kind":"other","text":"@EST2374 and @octo-org/everyone: thanks!\n\nSee octo-org/example#1 and https://github.com/octo-org/example/issues/2.","contact":"  "}""").status)
        val (bug, other) = tracker.issues
        assertEquals("[Notes] Bug: The app closes when I rotate the phone while a very long no…", bug.title)
        assertEquals(60, bug.title.removePrefix("[Notes] Bug: ").length)
        assertTrue(bug.body.endsWith("\n\n---\nApp: Notes\n\nSent with the app's feedback form, without a GitHub account.\n"), bug.body)
        assertEquals(listOf("feedback", "bug"), bug.labels)
        assertEquals(listOf("feedback", "question"), other.labels)
        assertTrue(other.title.startsWith("[Launcher] Feedback: "))
        // GitHub would notify whoever a report names; a zero-width space after the @ prevents it.
        assertFalse(Regex("@[A-Za-z]").containsMatchIn(other.title + other.body), other.body)
        assertTrue("@\u200BEST2374" in other.body)
        // Nor does the issue a report names get a line that the project mentioned it.
        assertTrue("See octo-org/example#\u200B1 and https://redirect.github.com/octo-org/example/issues/2." in other.body, other.body)
        assertEquals(0, contactRows())
    }

    @Test
    fun fieldsAndLengthsAreChecked() = feedbackTest { tracker ->
        suspend fun refusedFor(json: String): List<String> {
            val answer = send(json)
            assertEquals(HttpStatusCode.BadRequest, answer.status, json.take(80))
            return KpuiJson.decodeFromString(Problem.serializer(), answer.bodyAsText()).errors.orEmpty().map { it.field }
        }
        assertEquals(listOf("kind"), refusedFor("""{"app":"Maps","kind":"praise","text":"x"}"""))
        assertEquals(listOf("text"), refusedFor("""{"app":"Maps","kind":"wish","text":"   "}"""))
        assertEquals(listOf("text"), refusedFor("""{"app":"Maps","kind":"wish","text":"${"x".repeat(8001)}"}"""))
        assertEquals(listOf("app"), refusedFor("""{"app":"","kind":"wish","text":"x"}"""))
        assertEquals(listOf("app"), refusedFor("""{"app":"Maps\nLabels: security","kind":"wish","text":"x"}"""))
        assertEquals(
            listOf("app", "kpui", "platform", "contact"),
            refusedFor("""{"app":"${"a".repeat(65)}","kind":"wish","text":"x","kpui":"${"1".repeat(65)}","platform":"${"p".repeat(201)}","contact":"${"c".repeat(201)}"}"""),
        )
        assertEquals(HttpStatusCode.BadRequest, send("""{"app":"Maps","kind":"wish"}""").status)
        assertEquals(HttpStatusCode.BadRequest, send("not json").status)
        assertEquals(HttpStatusCode.PayloadTooLarge, send("""{"app":"Maps","kind":"wish","text":"${"x".repeat(140_000)}"}""").status)
        assertEquals(0, tracker.issues.size)

        // None of that counted against the sender, and the longest text is taken.
        repeat(3) { assertEquals(HttpStatusCode.Created, send("""{"app":"Maps","kind":"wish","text":"${"ü".repeat(8000)}"}""").status) }
    }

    @Test
    fun anAddressSendsAFewReportsAnHourAndEveryoneTogetherNotManyMore() = feedbackTest { tracker ->
        val report = """{"app":"Maps","kind":"wish","text":"Show bike lanes"}"""
        repeat(3) { assertEquals(HttpStatusCode.Created, send(report).status) }
        val limited = send(report)
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertEquals("3600", limited.headers[HttpHeaders.RetryAfter])
        assertEquals("*", limited.headers[HttpHeaders.AccessControlAllowOrigin], "a page can read why")

        // Others still get through, until the ceiling for everyone.
        clock.advance(Duration.ofMinutes(10))
        repeat(2) { assertEquals(HttpStatusCode.Created, send(report, from = "198.51.100.9").status) }
        val full = send(report, from = "192.0.2.33")
        assertEquals(HttpStatusCode.TooManyRequests, full.status)
        assertEquals("3000", full.headers[HttpHeaders.RetryAfter], "until the oldest report is an hour old")
        assertEquals(5, tracker.issues.size)

        // An hour after the first reports there is room again, for the first address too.
        clock.advance(Duration.ofMinutes(50).plusSeconds(1))
        assertEquals(HttpStatusCode.Created, send(report).status)
        assertEquals(HttpStatusCode.Created, send(report, from = "192.0.2.33").status)
    }

    @Test
    fun aTrackerThatDoesNotAnswerKeepsNothing() = feedbackTest { tracker ->
        tracker.down = true
        val answer = send("""{"app":"Maps","kind":"wish","text":"Show bike lanes","contact":"anna@example.org"}""")
        assertEquals(HttpStatusCode.BadGateway, answer.status)
        assertEquals(FeedbackCodes.TRACKER_FAILED, KpuiJson.decodeFromString(Problem.serializer(), answer.bodyAsText()).code)
        assertEquals(0, contactRows())
        tracker.down = false
        assertEquals(HttpStatusCode.Created, send("""{"app":"Maps","kind":"wish","text":"Show bike lanes","contact":"anna@example.org"}""").status)
        assertEquals(1, contactRows())
    }

    @Test
    fun anAddressLeftIsDeletedAfterNinetyDays() = feedbackTest {
        send("""{"app":"Maps","kind":"wish","text":"Show bike lanes","contact":"anna@example.org"}""")
        clock.advance(Duration.ofDays(89))
        services.retention.runOnce()
        assertEquals(1, contactRows())
        clock.advance(Duration.ofDays(1).plusSeconds(1))
        services.retention.runOnce()
        assertEquals(0, contactRows())
    }

    @Test
    fun aPageOfAnotherOriginMaySendAReport() = feedbackTest {
        val preflight = client.options("/api/v1/feedback") {
            header(HttpHeaders.Origin, "https://kpui.example.org")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type")
        }
        assertEquals(HttpStatusCode.NoContent, preflight.status)
        assertEquals("*", preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("POST", preflight.headers[HttpHeaders.AccessControlAllowMethods])
        assertEquals("Content-Type", preflight.headers[HttpHeaders.AccessControlAllowHeaders])
        // Nothing here goes by cookies, so no page is allowed to send them along.
        assertEquals(null, preflight.headers[HttpHeaders.AccessControlAllowCredentials])
    }

    @Test
    fun theSettingsAreChecked() {
        assertFailsWith<IllegalArgumentException> { FeedbackConfig("kpui", "token") }
        assertFailsWith<IllegalArgumentException> { FeedbackConfig("EST2374/kpui/issues", "token") }
        assertFailsWith<IllegalArgumentException> { FeedbackConfig("EST2374/kpui", " ") }
        assertFailsWith<IllegalArgumentException> { FeedbackConfig("EST2374/kpui", "token", api = "http://api.github.com") }
        assertFailsWith<IllegalArgumentException> { FeedbackConfig("EST2374/kpui", "token", perHour = 10, perHourTotal = 5) }
        assertFalse("a-token" in config.toString(), "the token stays out of logs")
        val loaded = ServerConfig.load(
            CommandLine(),
            environment = mapOf("KPUI_FEEDBACK_GITHUB_REPOSITORY" to "EST2374/kpui", "KPUI_FEEDBACK_GITHUB_TOKEN" to "a-token", "KPUI_FEEDBACK_PER_HOUR" to "2", "KPUI_FEEDBACK_CONTACT_RETENTION" to "30d"),
        ).feedback!!
        assertEquals(FeedbackConfig("EST2374/kpui", "a-token", perHour = 2, contactRetention = Duration.ofDays(30)), loaded)
        assertEquals(null, ServerConfig.load(CommandLine(), environment = emptyMap()).feedback)
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = mapOf("KPUI_FEEDBACK_GITHUB_REPOSITORY" to "EST2374/kpui")) }
    }
}
