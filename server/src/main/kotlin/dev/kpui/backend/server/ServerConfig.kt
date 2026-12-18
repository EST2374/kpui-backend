package dev.kpui.backend.server

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import dev.kpui.backend.db.DatabaseConfig
import dev.kpui.backend.privacy.RetentionConfig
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
) {
    public companion object {
        /** Usage, for `--help` and mistakes. */
        public const val USAGE: String = """Usage: kpui-backend [--dev] [--config <file>] [admin <command>]
  --dev            listen on 127.0.0.1 and log readable lines instead of JSON; create the
                   development accounts of dev/seed.conf if it exists
  --config <file>  read settings from a HOCON file (see server/src/main/resources/kpui-defaults.conf)
Administration, on the configured database, instead of serving:
  admin create-user <username> <display name> [--admin]
                   create an account; the password is read from standard input
  admin invite [--admin]
                   print an invite token for registering one account (valid 7 days)
  admin backup <file>
                   copy the SQLite database to a new file while the server runs
  admin renew-epoch
                   after restoring a backup: make every device resync in full
Environment variables override the settings: KPUI_HTTP_HOST, KPUI_HTTP_PORT,
KPUI_HTTP_TRUST_FORWARDED_HEADERS, KPUI_DATA_DIR, KPUI_DB_URL, KPUI_DB_USER, KPUI_DB_PASSWORD
(or KPUI_DB_PASSWORD_FILE), KPUI_DB_MAX_POOL_SIZE, KPUI_RETENTION_TOMBSTONES,
KPUI_RETENTION_MUTATION_RESULTS, KPUI_RETENTION_EXPIRED (durations such as 90d)."""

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
    /** How long the server keeps tombstones, mutation results and expired sessions. */
    val retention: RetentionConfig = RetentionConfig(),
) {
    public companion object {
        /** Environment variables and the settings they override. */
        private val ENVIRONMENT = mapOf(
            "KPUI_HTTP_HOST" to "kpui.http.host",
            "KPUI_HTTP_PORT" to "kpui.http.port",
            "KPUI_HTTP_TRUST_FORWARDED_HEADERS" to "kpui.http.trust-forwarded-headers",
            "KPUI_DATA_DIR" to "kpui.data-dir",
            "KPUI_DB_URL" to "kpui.db.url",
            "KPUI_DB_USER" to "kpui.db.user",
            "KPUI_DB_PASSWORD" to "kpui.db.password",
            "KPUI_DB_MAX_POOL_SIZE" to "kpui.db.max-pool-size",
            "KPUI_RETENTION_TOMBSTONES" to "kpui.retention.tombstones",
            "KPUI_RETENTION_MUTATION_RESULTS" to "kpui.retention.mutation-results",
            "KPUI_RETENTION_EXPIRED" to "kpui.retention.expired",
        )

        /** Loads the settings for [commandLine], with [environment] over everything else. */
        public fun load(commandLine: CommandLine, environment: Map<String, String> = System.getenv()): ServerConfig {
            val defaults = ConfigFactory.parseResources(ServerConfig::class.java.classLoader, "kpui-defaults.conf")
            val dev = if (commandLine.dev) ConfigFactory.parseMap(mapOf("kpui.http.host" to "127.0.0.1")) else ConfigFactory.empty()
            val file = commandLine.configFile?.let {
                require(it.isFile) { "No such configuration file: $it" }
                ConfigFactory.parseFile(it)
            } ?: ConfigFactory.empty()
            val overrides = buildMap {
                ENVIRONMENT.forEach { (variable, path) -> environment[variable]?.let { put(path, it) } }
                // A secret in a file keeps it out of `docker inspect` and the process list.
                environment["KPUI_DB_PASSWORD_FILE"]?.let { put("kpui.db.password", File(it).readText().trimEnd('\n', '\r')) }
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
                retention = RetentionConfig(
                    tombstones = config.getDuration("retention.tombstones"),
                    mutationResults = config.getDuration("retention.mutation-results"),
                    expired = config.getDuration("retention.expired"),
                ),
            )
        }
    }
}
