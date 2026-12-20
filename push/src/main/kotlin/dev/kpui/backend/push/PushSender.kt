package dev.kpui.backend.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A message on its way to a push server. */
public class OutgoingPush(
    /** The device's endpoint. */
    public val endpoint: URI,
    /** The body: ciphertext, or the plain message for a device without keys. */
    public val body: ByteArray,
    /** The headers of RFC 8030 (`TTL`, `Urgency`, `Topic`), the content coding and VAPID. */
    public val headers: Map<String, String>,
)

/** What became of a message. */
public enum class PushOutcome {
    /** The push server took it. */
    DELIVERED,

    /** The push server no longer knows the endpoint (404 or 410): the subscription is over. */
    GONE,

    /** Anything else: no answer, an error, or an endpoint the server may not post to. */
    FAILED,
}

/** Carries messages to push servers; the tests' and the real one. */
public fun interface PushSender {
    /** Posts [message] and says what became of it. Never throws for a failed delivery. */
    public suspend fun send(message: OutgoingPush): PushOutcome
}

/**
 * Posts messages with the JDK's HTTP client. These are the only requests the server makes to
 * hosts its operator did not configure (docs/PRIVACY.md, rule 3), so they are as narrow as can
 * be: only to endpoints [Endpoints] lets through, never following a redirect (which could lead
 * into a private network after all), with short timeouts, and without reading the answer's body.
 */
internal class HttpPushSender(private val endpoints: Endpoints) : PushSender {
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override suspend fun send(message: OutgoingPush): PushOutcome = withContext(Dispatchers.IO) {
        if (endpoints.blocked(message.endpoint)) return@withContext PushOutcome.FAILED
        val request = HttpRequest.newBuilder(message.endpoint)
            .timeout(Duration.ofSeconds(15))
            .POST(HttpRequest.BodyPublishers.ofByteArray(message.body))
        message.headers.forEach { (name, value) -> request.header(name, value) }
        try {
            when (http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()) {
                in 200..299 -> PushOutcome.DELIVERED
                404, 410 -> PushOutcome.GONE
                else -> PushOutcome.FAILED
            }
        } catch (_: IOException) {
            PushOutcome.FAILED
        } catch (_: IllegalArgumentException) {
            // A URL the client refuses (an unsupported scheme): stored before a rule changed.
            PushOutcome.FAILED
        }
    }
}
