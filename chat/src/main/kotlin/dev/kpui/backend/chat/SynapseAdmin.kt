package dev.kpui.backend.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The homeserver's administration through Synapse's admin API, which Tuwunel serves too, with
 * the JDK's HTTP client. The host is the one the operator configured; redirects are not
 * followed, and the token goes nowhere else.
 */
internal class SynapseAdmin(private val config: ChatConfig) : Homeserver {
    private val log = LoggerFactory.getLogger(SynapseAdmin::class.java)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override suspend fun erase(userId: String): Erasure = withContext(Dispatchers.IO) {
        val user = encode(userId)
        try {
            // Rooms with nobody else in them first: once the user is deactivated, nothing says
            // any more which they were. The homeserver deletes a room its last member leaves,
            // but not when that member is deactivated (Tuwunel 2.1).
            for (room in list(ok("GET", "/_synapse/admin/v1/users/$user/joined_rooms"), "joined_rooms")) {
                val path = "/_synapse/admin/v1/rooms/${encode(room)}"
                if (ok("GET", path)["joined_members"]?.jsonPrimitive?.intOrNull == 1) ok("DELETE", path, """{"purge":true}""")
            }
            // `erase`: people who join a room later do not see the user's messages in it (MSC4025).
            val (status, answer) = send("POST", "/_synapse/admin/v1/deactivate/$user", """{"erase":true}""")
            // Only the homeserver's own "no such user": any other 404 is a wrong address.
            if (status == 404 && answer?.get("errcode")?.jsonPrimitive?.content == "M_NOT_FOUND") return@withContext Erasure.UNKNOWN
            if (status != 200) throw Refused(status)
            // Last, since no device can upload anything now. A page at a time, each from the
            // beginning again, until one is empty.
            repeat(MAX_PAGES) {
                if (list(ok("DELETE", "/_synapse/admin/v1/users/$user/media?limit=100"), "deleted_media").isEmpty()) return@withContext Erasure.DONE
            }
            Erasure.FAILED
        } catch (e: Refused) {
            // 401: the token is not the one the homeserver has; 404: not a homeserver's address.
            log.atWarn().addKeyValue("status", e.status).log("The homeserver refused to erase a user")
            Erasure.FAILED
        } catch (_: IOException) {
            // The address and nothing of the request, which names the user.
            log.atWarn().addKeyValue("homeserver", config.homeserver).log("The homeserver did not answer")
            Erasure.FAILED
        }
    }

    /** An answer that is not the one the API describes. */
    private class Refused(val status: Int) : RuntimeException()

    private fun ok(method: String, path: String, body: String? = null): JsonObject {
        val (status, answer) = send(method, path, body)
        return answer?.takeIf { status == 200 } ?: throw Refused(status)
    }

    private fun list(answer: JsonObject, name: String): List<String> =
        (answer[name] as? JsonArray)?.map { it.jsonPrimitive.content } ?: throw Refused(200)

    /** The status and, if it is one, the JSON object of the answer. */
    private fun send(method: String, path: String, body: String?): Pair<Int, JsonObject?> {
        val request = HttpRequest.newBuilder(URI(config.homeserver + path))
            .timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer ${config.token}")
            .header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
    }

    private fun encode(id: String) = URLEncoder.encode(id, Charsets.UTF_8)

    private companion object {
        const val MAX_PAGES = 10_000
    }
}
