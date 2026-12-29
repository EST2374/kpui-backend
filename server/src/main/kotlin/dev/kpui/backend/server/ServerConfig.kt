package dev.kpui.backend.server

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import dev.kpui.backend.auth.AndroidApp
import dev.kpui.backend.auth.PasskeysConfig
import dev.kpui.backend.blobs.BlobsConfig
import dev.kpui.backend.blobs.S3Config
import dev.kpui.backend.chat.ChatConfig
import dev.kpui.backend.photos.PhotosConfig
import dev.kpui.backend.db.DatabaseConfig
import dev.kpui.backend.db.Dialect
import dev.kpui.backend.feedback.FeedbackConfig
import dev.kpui.backend.oidc.OidcClient
import dev.kpui.backend.oidc.OidcConfig
import dev.kpui.backend.privacy.RetentionConfig
import dev.kpui.backend.push.PushConfig
import java.io.File
import java.nio.file.Path

/** What the command line says. */
public data class CommandLine(
    /** Development: listen on localhost only, readable logs. */
    val dev: Boolean = false,
    /** A HOCON file with settings, over the defaults and under the environment. */
    val configFile: File? = null,
    val help: Boolean = false,
    /**
     * An administration command instead of serving, with its arguments:
     * `admin create-user ...` or `admin invite ...` (see [AdminCommand]).
     */
    val admin: List<String>? = null,
    /** Making an installation instead of serving, with the options (see [Setup]). */
    val setup: List<String>? = null,
) {
    public companion object {
        /** Usage, for `--help` and mistakes. */
        public const val USAGE: String = """Usage: kpui-backend [--dev] [--config <file>] [admin <command> | setup]
  --dev            listen on 127.0.0.1 and log readable lines instead of JSON; create the
                   development accounts of dev/seed.conf if it exists
  --config <file>  read settings from a HOCON file (see server/src/main/resources/kpui-defaults.conf)
  setup            in the image: write the Compose file and the settings of an installation
                   (setup --help)
Administration, on the configured database, instead of serving:
  admin first-account
                   wait until the server is reachable, then show what an app needs to make the
                   first account, the admin's
  admin create-user <username> <display name> [--admin]
                   create an account; the password is read from standard input
  admin invite [--admin]
                   print an invite token for registering one account (valid 7 days)
  admin reset-password <username> [--totp-off]
                   give an account a new password, read from standard input, when the old one is
                   forgotten; --totp-off also turns its authenticator app off
  admin backup     back up now, as the server does by itself every day (kpui.backups)
  admin backup <file>
                   copy only the SQLite database to a new file while the server runs
  admin renew-epoch
                   after restoring a backup: make every device resync in full
  admin feedback-contacts
                   list the addresses senders of feedback left to be answered at
  admin feedback-forget <issue number>
                   delete the address left with one report
Environment variables override the settings: KPUI_HTTP_HOST, KPUI_HTTP_PORT,
KPUI_HTTP_TRUST_FORWARDED_HEADERS, KPUI_PUBLIC_URL (where the apps reach the server, such as
https://kpui.example.org), KPUI_DATA_DIR, KPUI_DB_URL, KPUI_DB_USER, KPUI_DB_PASSWORD
(or KPUI_DB_PASSWORD_FILE), KPUI_DB_MAX_POOL_SIZE, KPUI_RETENTION_TOMBSTONES,
KPUI_RETENTION_MUTATION_RESULTS, KPUI_RETENTION_EXPIRED, KPUI_RETENTION_UNREFERENCED_BLOBS
(durations such as 90d), KPUI_BLOBS_STORE (file or s3), KPUI_BLOBS_MAX_SIZE, KPUI_BLOBS_QUOTA
(sizes such as 10G; 0: none), KPUI_S3_ENDPOINT, KPUI_S3_REGION, KPUI_S3_BUCKET,
KPUI_S3_ACCESS_KEY, KPUI_S3_SECRET_KEY (or KPUI_S3_SECRET_KEY_FILE), KPUI_S3_PREFIX,
KPUI_S3_PATH_STYLE, KPUI_PUSH_ALLOWED_HOSTS (comma-separated), KPUI_PUSH_MIN_INTERVAL,
KPUI_PUSH_CONTACT, KPUI_PASSKEYS_RP_ID (the domain; empty: passkeys off), KPUI_PASSKEYS_RP_NAME,
KPUI_PASSKEYS_ORIGINS and KPUI_PASSKEYS_ANDROID_APPS (comma-separated), KPUI_PHOTOS_MAX_SIZE,
KPUI_PHOTOS_MAX_PIXELS, KPUI_PHOTOS_MAX_PROGRESSIVE_PIXELS and KPUI_PHOTOS_CONCURRENT,
KPUI_OIDC_ISSUER (this server's address; empty: no OpenID Connect provider),
KPUI_OIDC_CLIENT_ID, KPUI_OIDC_CLIENT_SECRET (or KPUI_OIDC_CLIENT_SECRET_FILE) and
KPUI_OIDC_REDIRECT_URIS (comma-separated), KPUI_FEEDBACK_GITHUB_REPOSITORY (owner/name;
empty: no feedback service), KPUI_FEEDBACK_GITHUB_TOKEN (or KPUI_FEEDBACK_GITHUB_TOKEN_FILE),
KPUI_FEEDBACK_GITHUB_API, KPUI_FEEDBACK_PER_HOUR, KPUI_FEEDBACK_PER_HOUR_TOTAL and
KPUI_FEEDBACK_CONTACT_RETENTION, KPUI_CHAT_URL (the Matrix homeserver's address for the apps;
empty: none), KPUI_CHAT_HOMESERVER (its address for this server), KPUI_CHAT_SERVER_NAME and
KPUI_CHAT_TOKEN (or KPUI_CHAT_TOKEN_FILE), KPUI_LIVE_VIEW (true: an admin may watch the server
at /live), KPUI_HOME_NETWORK_PORT (HTTPS for the devices of your own network, with a certificate
of the server's own; 0: off), KPUI_BACKUPS (true: the server backs itself up every day; SQLite
only) and KPUI_BACKUPS_DIR (where to; empty: backups in the data directory)."""

        /** Parses [args]; throws [IllegalArgumentException] with a message for people. */
        public fun parse(args: Array<String>): CommandLine {
            var result = CommandLine()
            val rest = args.iterator()
            while (rest.hasNext()) {
                result = when (val arg = rest.next()) {
                    "--dev" -> result.copy(dev = true)
                    "--help", "-h" -> result.copy(help = true)
                    "--config" -> {
                        require(rest.hasNext()) { "--config needs a file" }
                        result.copy(configFile = File(rest.next()))
                    }
                    "admin" -> {
                        val command = buildList { while (rest.hasNext()) add(rest.next()) }
                        require(command.isNotEmpty()) { "admin needs a command: create-user or invite" }
                        result.copy(admin = command)
                    }
                    "setup" -> result.copy(setup = buildList { while (rest.hasNext()) add(rest.next()) })
                    else -> throw IllegalArgumentException("Unknown argument: $arg")
                }
            }
            return result
        }
    }
}

/** The server's settings, from the defaults, a file and the environment, in rising order. */
public data class ServerConfig(
    val host: String,
    val port: Int,
    /** Where the SQLite database (and later the blobs) live. */
    val dataDir: Path,
    val db: DatabaseConfig,
    val dev: Boolean,
    /**
     * Whether a reverse proxy in front appends the client's address to `X-Forwarded-For`. Only
     * rate limits use it; without it, every client behind the proxy shares the proxy's limits.
     */
    val trustForwardedHeaders: Boolean = false,
    /** Where the apps reach the server, without a trailing slash. Only `admin first-account` shows it. */
    val publicUrl: String = "http://localhost:$port",
    /** How long the server keeps tombstones, mutation results, expired sessions and unreferenced blobs. */
    val retention: RetentionConfig = RetentionConfig(),
    /** The limits of blobs. */
    val blobs: BlobsConfig = BlobsConfig(),
    /** The S3 store for blobs, or null to keep them in [dataDir]'s `blobs`. */
    val s3: S3Config? = null,
    /** Which push endpoints the server posts to, and how often. */
    val push: PushConfig = PushConfig(),
    /** The relying party of passkeys, or null while no domain is set and passkeys are off. */
    val passkeys: PasskeysConfig? = null,
    /** What the server decodes as a picture, and how many at once. */
    val photos: PhotosConfig = PhotosConfig(),
    /** The OpenID Connect provider, or null while the server's address is not set and it is off. */
    val oidc: OidcConfig? = null,
    /** The feedback service, or null while no repository is set and it is off. */
    val feedback: FeedbackConfig? = null,
    /** The Matrix homeserver beside the server, or null while its address is not set. */
    val chat: ChatConfig? = null,
    /** Whether an admin may watch the server at `/live`. */
    val liveView: Boolean = false,
    /** The port of [HomeNetwork], or null while it is off. */
    val homeNetworkPort: Int? = null,
    /** Where the server keeps the [Backups] it makes of itself, or null while it makes none. */
    val backupsDir: Path? = null,
) {
    public companion object {
        /** Environment variables and the settings they override. */
        private val ENVIRONMENT = mapOf(
            "KPUI_HTTP_HOST" to "kpui.http.host",
            "KPUI_HTTP_PORT" to "kpui.http.port",
            "KPUI_HTTP_TRUST_FORWARDED_HEADERS" to "kpui.http.trust-forwarded-headers",
            "KPUI_PUBLIC_URL" to "kpui.http.public-url",
            "KPUI_DATA_DIR" to "kpui.data-dir",
            "KPUI_DB_URL" to "kpui.db.url",
            "KPUI_DB_USER" to "kpui.db.user",
            "KPUI_DB_PASSWORD" to "kpui.db.password",
            "KPUI_DB_MAX_POOL_SIZE" to "kpui.db.max-pool-size",
            "KPUI_RETENTION_TOMBSTONES" to "kpui.retention.tombstones",
            "KPUI_RETENTION_MUTATION_RESULTS" to "kpui.retention.mutation-results",
            "KPUI_RETENTION_EXPIRED" to "kpui.retention.expired",
            "KPUI_RETENTION_UNREFERENCED_BLOBS" to "kpui.retention.unreferenced-blobs",
            "KPUI_BLOBS_STORE" to "kpui.blobs.store",
            "KPUI_BLOBS_MAX_SIZE" to "kpui.blobs.max-size",
            "KPUI_BLOBS_QUOTA" to "kpui.blobs.quota",
            "KPUI_S3_ENDPOINT" to "kpui.blobs.s3.endpoint",
            "KPUI_S3_REGION" to "kpui.blobs.s3.region",
            "KPUI_S3_BUCKET" to "kpui.blobs.s3.bucket",
            "KPUI_S3_ACCESS_KEY" to "kpui.blobs.s3.access-key",
            "KPUI_S3_SECRET_KEY" to "kpui.blobs.s3.secret-key",
            "KPUI_S3_PREFIX" to "kpui.blobs.s3.prefix",
            "KPUI_S3_PATH_STYLE" to "kpui.blobs.s3.path-style",
            "KPUI_PUSH_ALLOWED_HOSTS" to "kpui.push.allowed-hosts",
            "KPUI_PUSH_MIN_INTERVAL" to "kpui.push.min-interval",
            "KPUI_PUSH_CONTACT" to "kpui.push.contact",
            "KPUI_PASSKEYS_RP_ID" to "kpui.passkeys.rp-id",
            "KPUI_PASSKEYS_RP_NAME" to "kpui.passkeys.rp-name",
            "KPUI_PASSKEYS_ORIGINS" to "kpui.passkeys.origins",
            "KPUI_PASSKEYS_ANDROID_APPS" to "kpui.passkeys.android-apps",
            "KPUI_PHOTOS_MAX_SIZE" to "kpui.photos.max-size",
            "KPUI_PHOTOS_MAX_PIXELS" to "kpui.photos.max-pixels",
            "KPUI_PHOTOS_MAX_PROGRESSIVE_PIXELS" to "kpui.photos.max-progressive-pixels",
            "KPUI_PHOTOS_CONCURRENT" to "kpui.photos.concurrent",
            "KPUI_OIDC_ISSUER" to "kpui.oidc.issuer",
            "KPUI_OIDC_CLIENT_ID" to "kpui.oidc.client-id",
            "KPUI_OIDC_CLIENT_SECRET" to "kpui.oidc.client-secret",
            "KPUI_OIDC_REDIRECT_URIS" to "kpui.oidc.redirect-uris",
            "KPUI_FEEDBACK_GITHUB_REPOSITORY" to "kpui.feedback.github-repository",
            "KPUI_FEEDBACK_GITHUB_TOKEN" to "kpui.feedback.github-token",
            "KPUI_FEEDBACK_GITHUB_API" to "kpui.feedback.github-api",
            "KPUI_FEEDBACK_PER_HOUR" to "kpui.feedback.per-hour",
            "KPUI_FEEDBACK_PER_HOUR_TOTAL" to "kpui.feedback.per-hour-total",
            "KPUI_FEEDBACK_CONTACT_RETENTION" to "kpui.feedback.contact-retention",
            "KPUI_CHAT_URL" to "kpui.chat.url",
            "KPUI_CHAT_HOMESERVER" to "kpui.chat.homeserver",
            "KPUI_CHAT_SERVER_NAME" to "kpui.chat.server-name",
            "KPUI_CHAT_TOKEN" to "kpui.chat.token",
            "KPUI_LIVE_VIEW" to "kpui.live-view.enabled",
            "KPUI_HOME_NETWORK_PORT" to "kpui.home-network.port",
            "KPUI_BACKUPS" to "kpui.backups.enabled",
            "KPUI_BACKUPS_DIR" to "kpui.backups.dir",
        )

        /** Loads the settings for [commandLine], with [environment] over everything else. */
        public fun load(commandLine: CommandLine, environment: Map<String, String> = System.getenv()): ServerConfig {
            val defaults = ConfigFactory.parseResources(ServerConfig::class.java.classLoader, "kpui-defaults.conf")
            // Development serves passkeys for localhost, which browsers treat as a secure origin.
            val dev = if (commandLine.dev) ConfigFactory.parseMap(mapOf("kpui.http.host" to "127.0.0.1", "kpui.passkeys.rp-id" to "localhost")) else ConfigFactory.empty()
            val file = commandLine.configFile?.let {
                require(it.isFile) { "No such configuration file: $it" }
                ConfigFactory.parseFile(it)
            } ?: ConfigFactory.empty()
            val overrides = buildMap {
                ENVIRONMENT.forEach { (variable, path) -> environment[variable]?.let { put(path, it) } }
                // A secret in a file keeps it out of `docker inspect` and the process list.
                environment["KPUI_DB_PASSWORD_FILE"]?.let { put("kpui.db.password", File(it).readText().trimEnd('\n', '\r')) }
                environment["KPUI_S3_SECRET_KEY_FILE"]?.let { put("kpui.blobs.s3.secret-key", File(it).readText().trimEnd('\n', '\r')) }
                environment["KPUI_OIDC_CLIENT_SECRET_FILE"]?.let { put("kpui.oidc.client-secret", File(it).readText().trimEnd('\n', '\r')) }
                environment["KPUI_FEEDBACK_GITHUB_TOKEN_FILE"]?.let { put("kpui.feedback.github-token", File(it).readText().trimEnd('\n', '\r')) }
                environment["KPUI_CHAT_TOKEN_FILE"]?.let { put("kpui.chat.token", File(it).readText().trimEnd('\n', '\r')) }
            }
            val config = ConfigFactory.parseMap(overrides)
                .withFallback(file).withFallback(dev).withFallback(defaults)
                .resolve().getConfig("kpui")
            return from(config, commandLine.dev)
        }

        private fun from(config: Config, dev: Boolean): ServerConfig {
            val dataDir = Path.of(config.getString("data-dir")).toAbsolutePath().normalize()
            val url = config.getString("db.url").ifBlank { "jdbc:sqlite:${dataDir.resolve("kpui.db")}" }
            return ServerConfig(
                host = config.getString("http.host"),
                port = config.getInt("http.port"),
                dataDir = dataDir,
                db = DatabaseConfig(
                    url = url,
                    user = config.getString("db.user").ifBlank { null },
                    password = config.getString("db.password").ifBlank { null },
                    maxPoolSize = config.getInt("db.max-pool-size"),
                ),
                dev = dev,
                trustForwardedHeaders = config.getBoolean("http.trust-forwarded-headers"),
                publicUrl = config.getString("http.public-url").trim().trimEnd('/').ifEmpty { "http://localhost:${config.getInt("http.port")}" }.also {
                    require(it.startsWith("https://") || it.startsWith("http://")) { "kpui.http.public-url is an http: or https: address" }
                },
                retention = RetentionConfig(
                    tombstones = config.getDuration("retention.tombstones"),
                    mutationResults = config.getDuration("retention.mutation-results"),
                    expired = config.getDuration("retention.expired"),
                    unreferencedBlobs = config.getDuration("retention.unreferenced-blobs"),
                ),
                blobs = BlobsConfig(
                    maxBlobSize = config.getBytes("blobs.max-size"),
                    quotaPerAccount = config.getBytes("blobs.quota").takeIf { it > 0 },
                ),
                s3 = when (val store = config.getString("blobs.store")) {
                    "file" -> null
                    "s3" -> S3Config(
                        endpoint = config.getString("blobs.s3.endpoint").ifBlank { throw IllegalArgumentException("kpui.blobs.s3.endpoint is needed for the s3 store") },
                        region = config.getString("blobs.s3.region"),
                        bucket = config.getString("blobs.s3.bucket").ifBlank { throw IllegalArgumentException("kpui.blobs.s3.bucket is needed for the s3 store") },
                        accessKey = config.getString("blobs.s3.access-key"),
                        secretKey = config.getString("blobs.s3.secret-key"),
                        prefix = config.getString("blobs.s3.prefix"),
                        pathStyle = config.getBoolean("blobs.s3.path-style"),
                    )
                    else -> throw IllegalArgumentException("kpui.blobs.store is file or s3, not $store")
                },
                push = PushConfig(
                    allowedHosts = config.getString("push.allowed-hosts").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
                    minInterval = config.getDuration("push.min-interval"),
                    contact = config.getString("push.contact").trim().ifEmpty { null }?.also {
                        require(it.startsWith("mailto:") || it.startsWith("https://")) { "kpui.push.contact is a mailto: or https: address" }
                    },
                ),
                passkeys = passkeys(config),
                photos = PhotosConfig(
                    maxBytes = config.getBytes("photos.max-size"),
                    maxPixels = config.getLong("photos.max-pixels"),
                    maxProgressivePixels = config.getLong("photos.max-progressive-pixels"),
                    concurrent = config.getInt("photos.concurrent").also { require(it >= 1) { "kpui.photos.concurrent is at least 1" } },
                ),
                oidc = oidc(config),
                feedback = config.getString("feedback.github-repository").trim().ifEmpty { null }?.let { repository ->
                    FeedbackConfig(
                        repository = repository,
                        token = config.getString("feedback.github-token").trim(),
                        api = config.getString("feedback.github-api").trim(),
                        perHour = config.getInt("feedback.per-hour"),
                        perHourTotal = config.getInt("feedback.per-hour-total"),
                        contactRetention = config.getDuration("feedback.contact-retention"),
                    )
                },
                chat = chat(config),
                liveView = config.getBoolean("live-view.enabled"),
                homeNetworkPort = homeNetworkPort(config),
                backupsDir = backupsDir(config, url, dataDir),
            )
        }

        /** Where the backups go: nowhere while they are off, and only from SQLite with its files beside it. */
        private fun backupsDir(config: Config, url: String, dataDir: Path): Path? {
            if (!config.getBoolean("backups.enabled")) return null
            require(Dialect.of(url) == Dialect.SQLITE) { "kpui.backups is for SQLite: back up PostgreSQL with pg_dump (deploy/backup.sh)" }
            require(config.getString("blobs.store") == "file") { "kpui.backups cannot back up an S3 store: use deploy/backup.sh and the bucket's own backup" }
            return config.getString("backups.dir").trim().ifEmpty { null }?.let { Path.of(it).toAbsolutePath().normalize() } ?: dataDir.resolve("backups")
        }

        /** The home network's port: off with 0, and never together with a reverse proxy's headers. */
        private fun homeNetworkPort(config: Config): Int? {
            val port = config.getInt("home-network.port")
            if (port == 0) return null
            require(port in 1..65535 && port != config.getInt("http.port")) { "kpui.home-network.port is a port of its own, or 0" }
            // Whoever comes in there directly could write any address into the header, and be
            // another client to the sign-in limits every time.
            require(!config.getBoolean("http.trust-forwarded-headers")) { "kpui.home-network.port is for a server without a reverse proxy: turn kpui.http.trust-forwarded-headers off" }
            return port
        }

        /** The Matrix homeserver: off without its address; with one, people sign in there through this server. */
        private fun chat(config: Config): ChatConfig? {
            val url = config.getString("chat.url").trim().ifEmpty { return null }
            require(config.getString("oidc.issuer").isNotBlank()) { "kpui.oidc.issuer is needed with kpui.chat.url: people sign in at the homeserver with their accounts here" }
            return ChatConfig(
                url = url,
                homeserver = config.getString("chat.homeserver").trim().ifEmpty { url },
                serverName = config.getString("chat.server-name").trim(),
                token = config.getString("chat.token").trim(),
                identityProvider = config.getString("oidc.client-id").trim(),
            )
        }

        /** The OpenID Connect provider: off without an issuer; with one, its client must be complete. */
        private fun oidc(config: Config): OidcConfig? {
            val issuer = config.getString("oidc.issuer").trim().ifEmpty { return null }
            val id = config.getString("oidc.client-id").trim()
            require(id.isNotEmpty()) { "kpui.oidc.client-id is needed with kpui.oidc.issuer" }
            val redirectUris = config.getString("oidc.redirect-uris").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            return OidcConfig(issuer, listOf(OidcClient(id, config.getString("oidc.client-secret"), redirectUris)))
        }

        /**
         * The passkeys' relying party: off without a domain. Without origins, the domain's own
         * https origin (and for localhost, the server's http one) may use them.
         */
        private fun passkeys(config: Config): PasskeysConfig? {
            val rpId = config.getString("passkeys.rp-id").trim().lowercase().ifEmpty { return null }
            fun list(path: String) = config.getString(path).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val origins = list("passkeys.origins").map { it.lowercase().trimEnd('/') }.toSet().ifEmpty {
                if (rpId == "localhost") setOf("http://localhost:${config.getInt("http.port")}") else setOf("https://$rpId")
            }
            return PasskeysConfig(
                rpId = rpId,
                rpName = config.getString("passkeys.rp-name").trim(),
                origins = origins,
                androidApps = list("passkeys.android-apps").map(AndroidApp::parse),
            )
        }
    }
}
