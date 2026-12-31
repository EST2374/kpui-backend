package dev.kpui.backend.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
 * into a private network after all), and with an end to everything the other side decides.
 *
 * [limit] holds for the whole exchange, from the connection to the last byte of the answer: the
 * client's own timeout ends with the answer's headers. Of the answer's body at most
 * [MAX_ANSWER] bytes are taken, and thrown away. An exchange that reaches either limit is broken
 * off and counts as failed. No thread waits for the network meanwhile, and what does block, the
 * look-up of the host's name, runs on threads of push alone, so that a slow name server never
 * takes one from the database.
 */
internal class HttpPushSender(
    private val endpoints: Endpoints,
    private val limit: Duration = Duration.ofSeconds(15),
) : PushSender {
    // A view of the IO dispatcher has threads of its own, beside those everybody shares.
    private val threads = Dispatchers.IO.limitedParallelism(THREADS)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override suspend fun send(message: OutgoingPush): PushOutcome =
        withTimeoutOrNull(limit.toMillis()) { post(message) } ?: PushOutcome.FAILED

    private suspend fun post(message: OutgoingPush): PushOutcome = withContext(threads) {
        if (endpoints.blocked(message.endpoint)) return@withContext PushOutcome.FAILED
        try {
            val request = HttpRequest.newBuilder(message.endpoint).POST(HttpRequest.BodyPublishers.ofByteArray(message.body))
            message.headers.forEach { (name, value) -> request.header(name, value) }
            when (http.sendAsync(request.build()) { ShortAnswer() }.awaitOrAbort().statusCode()) {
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

    /**
     * Waits for the exchange without a thread, and aborts it when the caller is cancelled. The
     * coroutines' own `await` cancels without interrupting, which leaves the connection open.
     */
    private suspend fun <T> CompletableFuture<T>.awaitOrAbort(): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel(true) }
        whenComplete { value, failure ->
            if (failure == null) continuation.resume(value) else continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
        }
    }

    /** Throws the body of an answer away, and fails once it is longer than any push server's. */
    private class ShortAnswer : HttpResponse.BodySubscriber<Unit> {
        private val done = CompletableFuture<Unit>()
        private lateinit var subscription: Flow.Subscription
        private var taken = 0L

        override fun getBody(): CompletionStage<Unit> = done

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(buffers: List<ByteBuffer>) {
            taken += buffers.sumOf { it.remaining().toLong() }
            if (taken > MAX_ANSWER) {
                subscription.cancel()
                done.completeExceptionally(IOException("The push server's answer is too long"))
            }
        }

        override fun onError(failure: Throwable) {
            done.completeExceptionally(failure)
        }

        override fun onComplete() {
            done.complete(Unit)
        }
    }

    internal companion object {
        /** More than any push server has to say about a message. */
        const val MAX_ANSWER: Long = 64L * 1024

        private const val THREADS = 8
    }
}
