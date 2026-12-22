package dev.kpui.backend.chat

import dev.kpui.backend.auth.AccountData
import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemException
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.queryList
import dev.kpui.backend.db.queryOne
import dev.kpui.backend.db.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.URI
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The installation's Matrix homeserver, as the operator configured it. */
public data class ChatConfig(
    /** Where the apps reach the homeserver, such as `https://matrix.example.org`. */
    val url: String,
    /** Where this server reaches it, such as `http://matrix:8008` in the same Compose network. */
    val homeserver: String,
    /** The part of Matrix ids after the colon; the homeserver can never change it. */
    val serverName: String,
    /** The token of the application service that this server is at the homeserver, which may administer it. */
    val token: String,
    /** The id under which the homeserver knows this server as a way to sign in: its OpenID Connect client id. */
    val identityProvider: String,
) {
    init {
        require(isAddress(url)) { "The homeserver's public address is an https address without a path (http only for localhost): $url" }
        require(isAddress(homeserver, sameNetwork = true)) { "The homeserver's address is an https address without a path (http only for localhost and hosts of the same network): $homeserver" }
        require(SERVER_NAME.matches(serverName)) { "The homeserver's name is a domain, such as example.org: $serverName" }
        require(token.length >= MIN_TOKEN) { "The homeserver's token has at least $MIN_TOKEN characters (for example from `openssl rand -hex 32`)" }
    }

    /** Without the token, which would let whoever reads a log administer the homeserver. */
    override fun toString(): String = "ChatConfig(url=$url, homeserver=$homeserver, serverName=$serverName, identityProvider=$identityProvider)"

    private companion object {
        val SERVER_NAME = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?(:[0-9]{1,5})?$")
        const val MIN_TOKEN = 32

        fun isAddress(value: String, sameNetwork: Boolean = false): Boolean {
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            val local = host == "localhost" || host == "127.0.0.1" || (sameNetwork && '.' !in host)
            return (uri.scheme == "https" || (uri.scheme == "http" && local)) && uri.rawUserInfo == null &&
                uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
        }
    }
}

/** The answer of `GET /api/v1/chat/config`. */
@Serializable
public data class ChatConfigView(
    val homeserver: String,
    val serverName: String,
    val identityProvider: String,
    val redirectUrl: String,
)

/** The problem codes of the contract's `chat` tag. */
public object ChatCodes {
    /** The installation has no homeserver. */
    public const val UNAVAILABLE: String = "chat.unavailable"
}

/** What became of asking the homeserver to erase a user. */
public enum class Erasure {
    /** The user is deactivated, its files and the rooms it was alone in are deleted, now or already before. */
    DONE,

    /** The homeserver has no such user. */
    UNKNOWN,

    /** It did not answer or refused; to be tried again. */
    FAILED,
}

/** The homeserver's administration, as far as this server needs it; the tests' and Tuwunel's. */
public fun interface Homeserver {
    /**
     * Signs the user [userId] out for good, forgets its profile and deletes its files and the
     * rooms it was alone in. Never throws for a failure.
     */
    public suspend fun erase(userId: String): Erasure
}

/**
 * The Matrix homeserver beside this server (B15; docs/architecture.md, "One account"). The apps
 * talk to it directly, in Matrix's own protocol; this server signs people in there (module
 * `oidc`), and here gives each account its Matrix name and erases it with the account.
 *
 * The name is kept in a table and not derived from the username, because a username can be
 * taken again once its account is erased and a Matrix id cannot: without the table, the next
 * person called `anna` could not sign in, or would come back as the earlier one.
 *
 * Erasure must also succeed when the homeserver is down at that moment. Deleting the account
 * leaves its row without an account, in the same transaction, and that row is the note to
 * erase it at the homeserver: [start] does so at once and tries again until it worked.
 */
public class Chat(
    private val db: Database,
    private val clock: Clock = Clock.systemUTC(),
    private val config: ChatConfig? = null,
    /** The homeserver's administration; null: its Synapse-compatible API as [config] says. Tests pass a fake. */
    homeserver: Homeserver? = null,
) : AccountData {
    private val log = LoggerFactory.getLogger(Chat::class.java)
    private val homeserver: Homeserver? = config?.let { homeserver ?: SynapseAdmin(it) }
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Whether the installation has a homeserver. */
    public val enabled: Boolean get() = config != null

    /** Where the homeserver is, for the app; a problem with [ChatCodes.UNAVAILABLE] without one. */
    public fun configView(): ChatConfigView {
        val config = config ?: throw ProblemException(
            Problem(title = "Not found", status = 404, code = ChatCodes.UNAVAILABLE, detail = "This server has no Matrix homeserver."),
        )
        return ChatConfigView(config.url, config.serverName, config.identityProvider, REDIRECT_URL)
    }

    /**
     * The Matrix name of the account [accountId], given at the first call and then kept: its
     * [username], or that with the first free number after it. Null when the account is gone.
     */
    public suspend fun nameOf(accountId: UUID, username: String): String? {
        val id = accountId.toString()
        val stored = db.read { connection ->
            connection.queryOne("SELECT localpart FROM chat_names WHERE account_id = ?", id) { it.getString(1) }
        }
        if (stored != null) return stored
        return db.write { giveName(it, id, username) }
    }

    private fun giveName(connection: Connection, id: String, username: String): String? {
        var number = 1
        while (true) {
            val candidate = if (number == 1) username else "$username-$number"
            // Two first sign-ins at once, or two accounts that want the same name: whoever
            // comes second changes nothing here and reads what the first wrote.
            val given = connection.update(
                "INSERT INTO chat_names (localpart, account_id, created_at) SELECT ?, id, ? FROM accounts WHERE id = ? ON CONFLICT DO NOTHING",
                candidate, clock.millis(), id,
            )
            if (given == 1) return candidate
            connection.queryOne("SELECT localpart FROM chat_names WHERE account_id = ?", id) { it.getString(1) }?.let { return it }
            connection.queryOne("SELECT 1 FROM accounts WHERE id = ?", id) { true } ?: return null
            number++
        }
    }

    /** `chat.json`: the account's Matrix id, if it ever signed in at the homeserver. */
    override suspend fun exportFiles(accountId: UUID): Map<String, String> {
        val config = config ?: return emptyMap()
        val (localpart, createdAt) = db.read { connection ->
            connection.queryOne("SELECT localpart, created_at FROM chat_names WHERE account_id = ?", accountId.toString()) { it.getString(1) to it.getLong(2) }
        } ?: return emptyMap()
        val file = buildJsonObject {
            put("user_id", userId(localpart, config))
            put("homeserver", config.url)
            put("created_at", Instant.ofEpochMilli(createdAt).toString())
        }
        return mapOf("chat.json" to json.encodeToString(file))
    }

    /** Nothing here expires: a name is never given twice. */
    override suspend fun purge(expiredBefore: Instant): Int = 0

    /** An account was erased: [start]'s job looks for its row now instead of at its next round. */
    override fun accountErased() {
        wake.trySend(Unit)
    }

    /**
     * Erases at the homeserver every user whose account is gone and returns how many are done.
     * [start] calls it; tests call it themselves.
     */
    public suspend fun eraseGone(): Int {
        val config = config ?: return 0
        val homeserver = homeserver ?: return 0
        val gone = db.read { connection ->
            connection.queryList("SELECT localpart, created_at FROM chat_names WHERE account_id IS NULL AND erased_at IS NULL ORDER BY localpart") {
                it.getString(1) to it.getLong(2)
            }
        }
        var done = 0
        var failed = 0
        for ((localpart, createdAt) in gone) {
            val over = when (homeserver.erase(userId(localpart, config))) {
                Erasure.DONE -> true
                // The name was given for a sign-in that was never finished, or that is being
                // finished right now: the user may still appear while a code is good.
                Erasure.UNKNOWN -> clock.millis() - createdAt > SIGN_IN_GRACE.toMillis()
                Erasure.FAILED -> false.also { failed++ }
            }
            if (over) done += db.write { it.update("UPDATE chat_names SET erased_at = ? WHERE localpart = ? AND account_id IS NULL", clock.millis(), localpart) }
        }
        // Without names: whose account it was is what is being erased.
        if (failed > 0) log.atWarn().addKeyValue("pending", failed).log("The homeserver did not erase every deleted account; trying again")
        return done
    }

    /** Runs [eraseGone] now, after every erased account, and every [every] for what did not work. */
    public fun start(scope: CoroutineScope, every: Duration = Duration.ofMinutes(10)): Job? {
        if (config == null) return null
        return scope.launch {
            while (isActive) {
                try {
                    eraseGone()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Erasing accounts at the homeserver failed; trying again", e)
                }
                withTimeoutOrNull(every.toMillis()) { wake.receive() }
            }
        }
    }

    private fun userId(localpart: String, config: ChatConfig) = "@$localpart:${config.serverName}"

    public companion object {
        /**
         * Where the homeserver sends the app at the end of a sign-in. The app reads the
         * `loginToken` from this address and requests nothing; `deploy/matrix/tuwunel.toml`
         * approves its scheme.
         */
        public const val REDIRECT_URL: String = "dev.kpui.chat:/signed-in"

        private val SIGN_IN_GRACE: Duration = Duration.ofMinutes(10)
        private val json = Json { prettyPrint = true }
    }
}
