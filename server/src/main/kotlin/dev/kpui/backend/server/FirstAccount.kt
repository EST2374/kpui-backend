package dev.kpui.backend.server

import dev.kpui.backend.auth.Auth
import kotlinx.coroutines.delay
import java.io.IOException
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * `kpui-backend admin first-account`: waits until the server answers at the address that the apps
 * will use, then shows what they need for the first account, as text and as a QR code. The last
 * command of an installation (docs/DEPLOYMENT.md, "First start").
 */
internal class FirstAccount(
    /** Where the apps reach the server, such as `https://kpui.example.org`. */
    private val address: String,
    /** Whether to draw the code: only where a terminal shows it. */
    private val draw: Boolean,
    /** How often to look whether the server answers, [pause] apart. */
    private val tries: Int = 60,
    private val pause: Duration = Duration.ofSeconds(2),
    /** Null when the server is ready at the address given, or what is wrong. */
    private val probe: (String) -> String? = ::answersAt,
) {
    /** Returns the process's exit code. */
    suspend fun show(auth: Auth, out: PrintStream, err: PrintStream): Int {
        val token = auth.renewSetupToken()
        if (token == null) {
            err.println("This server has its first account. Others come with an invite: in the app, or with `kpui-backend admin invite`.")
            return 1
        }
        val problem = waitForAnswer(out)
        out.println()
        out.println("Your server: $address")
        out.println()
        // The form of the apps' own invites, which their Sync page takes as one text.
        val message = "Server: $address\nInvite: $token"
        if (draw) QrCode.of(message)?.lines()?.forEach(out::println)
        out.println()
        out.println("In a kpui app, open Sync, choose to create an account and paste this text, or scan the")
        out.println("code with the phone's camera and copy it from there:")
        out.println()
        out.println(message)
        out.println()
        out.println("The account made with it is the server's admin. It is valid for 24 hours and once; this")
        out.println("command makes a new one. Whoever has it owns the server until then, so show it to nobody.")
        if (problem == null) return 0
        err.println()
        err.println("But nothing answers at $address yet: $problem")
        if (address.startsWith("https://")) {
            err.println("The name's DNS records have to lead to this host, and ports 80 and 443 have to be open to the")
            err.println("internet, in the provider's firewall too: Let's Encrypt asks there before it gives a")
            err.println("certificate. `docker compose logs caddy` says what it answered. Caddy keeps trying.")
        }
        return 1
    }

    private suspend fun waitForAnswer(out: PrintStream): String? {
        var problem = probe(address) ?: return null
        out.println("Waiting for $address ...")
        repeat(tries - 1) {
            delay(pause.toMillis())
            problem = probe(address) ?: return null
        }
        return problem
    }

    companion object {
        /** Asks the server at [address] whether it is ready; its certificate has to be valid. */
        fun answersAt(address: String): String? {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
            return try {
                val request = HttpRequest.newBuilder(URI("$address/readyz")).timeout(Duration.ofSeconds(10)).build()
                val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                if (status == 200) null else "it answers with status $status"
            } catch (e: IOException) {
                // Java's reasons are for programmers; the class says which of the few it was.
                when (e) {
                    is javax.net.ssl.SSLException -> "there is no valid certificate"
                    is java.net.ConnectException -> "nobody listens there, or the name has no address"
                    else -> e.message ?: e.javaClass.simpleName
                }
            }
        }
    }
}
