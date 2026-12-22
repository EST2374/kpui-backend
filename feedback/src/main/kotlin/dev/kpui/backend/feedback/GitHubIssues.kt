package dev.kpui.backend.feedback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** An issue that was made: its number in the repository and its page. */
public data class CreatedIssue(val number: Long, val url: String)

/** Where reports become issues; the tests' and GitHub's. */
public fun interface IssueTracker {
    /** Makes an issue, or returns null when the tracker did not take it. Never throws for that. */
    public suspend fun create(title: String, body: String, labels: List<String>): CreatedIssue?
}

/**
 * Creates issues through GitHub's REST API (`POST /repos/{owner}/{repo}/issues`) with the JDK's
 * HTTP client. The host is the one the operator configured and nothing a sender wrote decides
 * where a request goes; redirects are not followed, and the token goes nowhere else.
 */
internal class GitHubIssues(private val config: FeedbackConfig) : IssueTracker {
    private val log = LoggerFactory.getLogger(GitHubIssues::class.java)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override suspend fun create(title: String, body: String, labels: List<String>): CreatedIssue? = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("title", title)
            put("body", body)
            putJsonArray("labels") { labels.forEach { add(it) } }
        }
        val request = HttpRequest.newBuilder(URI("${config.api}/repos/${config.repository}/issues"))
            // The app waits ten seconds for its answer (kpui's docs/USER-FEEDBACK.md).
            .timeout(Duration.ofSeconds(8))
            .header("Authorization", "Bearer ${config.token}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("Content-Type", "application/json")
            .header("User-Agent", "kpui-backend-feedback")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()
        try {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 201) {
                // The status says what is wrong (401: the token; 404: the repository or the
                // token's reach; 403, 429: GitHub's limits); the body may quote the report.
                log.atWarn().addKeyValue("status", response.statusCode()).log("GitHub did not create the issue")
                return@withContext null
            }
            val issue = Json.parseToJsonElement(response.body()).jsonObject
            CreatedIssue(issue.getValue("number").jsonPrimitive.long, issue.getValue("html_url").jsonPrimitive.content)
        } catch (_: IOException) {
            log.warn("GitHub did not answer")
            null
        } catch (_: RuntimeException) {
            log.warn("GitHub's answer was not understood")
            null
        }
    }
}
