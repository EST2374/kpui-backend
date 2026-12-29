package dev.kpui.backend.server

import java.io.BufferedReader
import java.io.IOException
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import kotlin.io.path.exists
import kotlin.io.path.readLines

/** What an installation consists of; [Setup] asks for it and writes it down as `.env`. */
internal data class Installation(
    /** The domain the apps reach the server at, or null for a server that only this computer reaches. */
    val domain: String?,
    /** For Let's Encrypt; null when another reverse proxy than Caddy terminates TLS. */
    val email: String? = null,
    val postgres: Boolean = false,
    /** SeaweedFS beside the server for files and photos. */
    val s3: Boolean = false,
    /** The push server's own name, or null for none. */
    val ntfyDomain: String? = null,
    /** The chat's homeserver, or null for none. */
    val chat: Chat? = null,
) {
    /** The homeserver: what stands after the colon in everybody's Matrix id, and its own name in DNS. */
    data class Chat(val serverName: String, val domain: String?)

    /** Whether Caddy runs here, rather than another reverse proxy or none. */
    val caddy: Boolean get() = email != null

    /** The names that have to lead to this host. */
    val domains: List<String> get() = listOfNotNull(domain, ntfyDomain, chat?.domain)

    /** The file `.env` for this installation of [image], with secrets from [secret]. */
    fun environment(image: String, secret: () -> String): String {
        val profiles = listOfNotNull(
            "caddy".takeIf { caddy }, "postgres".takeIf { postgres }, "s3".takeIf { s3 },
            "ntfy".takeIf { ntfyDomain != null }, "matrix".takeIf { chat != null },
        )
        return buildString {
            fun section(comment: String, vararg settings: Pair<String, String>) {
                appendLine().appendLine(comment.prependIndent("# "))
                settings.forEach { (name, value) -> appendLine("$name=$value") }
            }
            appendLine("# Written by `kpui-backend setup`. It holds this server's secrets: keep it to yourself, and keep")
            appendLine("# a copy with the backups. The server gets every KPUI_* setting named here; the others are in")
            appendLine("# `docker compose exec server kpui-backend --help`. After a change: docker compose up -d")
            section("The version that runs, and what runs beside the server (compose.yaml lists the parts).", "KPUI_IMAGE" to image, "COMPOSE_PROFILES" to profiles.joinToString(","))
            if (domain != null) {
                section(
                    "Where the apps reach the server. Passkeys belong to this name: changing it later makes\nthem useless.",
                    "KPUI_DOMAIN" to domain, "KPUI_PUBLIC_URL" to "https://$domain", "KPUI_PASSKEYS_RP_ID" to domain,
                    // Only the proxy reaches the server, and it sets X-Forwarded-For.
                    "KPUI_HTTP_TRUST_FORWARDED_HEADERS" to "true",
                )
            }
            if (email != null) section("Let's Encrypt writes to this address when something is wrong with the certificates.", "KPUI_ACME_EMAIL" to email)
            if (postgres) {
                section(
                    "PostgreSQL. It takes the password at its first start; changing it here alone locks the server out.",
                    "KPUI_DB_URL" to "jdbc:postgresql://postgres:5432/kpui", "KPUI_DB_USER" to "kpui", "KPUI_DB_PASSWORD" to secret(),
                )
            }
            if (s3) {
                section(
                    "Files and photos in the S3 server beside this one.",
                    "KPUI_BLOBS_STORE" to "s3", "KPUI_S3_ENDPOINT" to "http://s3:8333", "KPUI_S3_BUCKET" to "kpui",
                    "KPUI_S3_ACCESS_KEY" to "kpui", "KPUI_S3_SECRET_KEY" to secret(),
                )
            }
            if (!postgres && !s3) section("A backup every day into the data volume. Copy them off this host: ./backup.sh", "KPUI_BACKUPS" to "true")
            if (ntfyDomain != null) {
                section("The push server. The server may post to it by its name here and where the domain leads home.", "KPUI_NTFY_DOMAIN" to ntfyDomain, "KPUI_PUSH_ALLOWED_HOSTS" to "ntfy,$ntfyDomain")
            }
            if (chat != null) {
                val own = chat.domain?.let { "https://$it" } ?: "http://localhost:8008"
                section(
                    "The chat's homeserver. KPUI_CHAT_SERVER_NAME ends everybody's Matrix id and can NEVER be changed.",
                    "KPUI_CHAT_SERVER_NAME" to chat.serverName, "KPUI_CHAT_URL" to own, "KPUI_CHAT_HOMESERVER" to "http://matrix:8008",
                    "KPUI_CHAT_TOKEN" to secret(),
                    "KPUI_OIDC_ISSUER" to (domain?.let { "https://$it" } ?: "http://server:8080"), "KPUI_OIDC_CLIENT_ID" to "matrix",
                    "KPUI_OIDC_CLIENT_SECRET" to secret(), "KPUI_OIDC_REDIRECT_URIS" to "$own/_tuwunel/sso/callback/matrix",
                )
                if (chat.domain != null) section("Its name, and that a proxy tells it the clients' addresses.", "KPUI_MATRIX_DOMAIN" to chat.domain, "KPUI_MATRIX_IP_SOURCE" to "rightmost_x_forwarded_for")
            }
        }
    }
}

/**
 * `kpui-backend setup`, run from the image in the directory that becomes the installation: asks
 * what it should be, looks whether the domain leads here, and writes the Compose file and `.env`
 * with its secrets. It starts nothing: for that it would need Docker's socket, which is as much as
 * being root on the host. `docker compose up -d --wait` is the next command, and
 * `admin first-account` the last (docs/DEPLOYMENT.md, "First start").
 *
 * In a directory that has a `.env` it asks nothing and changes no answer or secret: it writes the
 * files of its own version and names its own image, which is how an update brings them along.
 */
internal class Setup(
    private val directory: Path,
    private val image: String,
    private val input: BufferedReader,
    private val out: PrintStream,
    private val err: PrintStream,
    private val network: Network = Network.Real,
    private val secret: () -> String = ::randomSecret,
) {
    /** What the setup sees of the network, for the tests to stand in for. */
    interface Network {
        /** The addresses that DNS gives for [name]; none if it does not know it. */
        fun addressesOf(name: String): List<InetAddress>

        /** This host's own addresses. */
        fun ownAddresses(): List<InetAddress>

        /** Whether a program listens on [port] here already. */
        fun isTaken(port: Int): Boolean

        object Real : Network {
            override fun addressesOf(name: String) = try {
                InetAddress.getAllByName(name).toList()
            } catch (_: UnknownHostException) {
                emptyList()
            }

            override fun ownAddresses() = NetworkInterface.networkInterfaces().flatMap { it.inetAddresses() }.toList()

            override fun isTaken(port: Int) = try {
                Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500) }
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    /** Runs with the options in [args]; returns the process's exit code. */
    fun run(args: List<String>): Int = try {
        val env = directory.resolve(".env")
        when {
            !Files.isDirectory(directory) -> throw Problem("There is no $directory. Give this container a directory of the host: -v \"\$PWD:/setup\"")
            !Files.isWritable(directory) -> throw Problem("$directory cannot be written. Run the container as yourself: -u \"\$(id -u):\$(id -g)\"")
            env.exists() -> refresh(env, args)
            else -> install(env, args)
        }
        0
    } catch (e: Problem) {
        err.println(e.message)
        1
    }

    private class Problem(message: String) : Exception(message)

    private fun install(env: Path, args: List<String>) {
        val installation = if (args.isEmpty()) ask() else parse(args)
        out.println()
        val warnings = check(installation)
        warnings.forEach { out.println("! $it") }
        if (warnings.isNotEmpty() && args.isEmpty() && !yes("Write the files all the same?", default = true)) throw Problem("Nothing was written.")
        writeFiles()
        // Created with its mode, not changed to it afterwards: nobody reads the secrets in between.
        Files.createFile(env, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(env, installation.environment(image, secret))
        out.println("Wrote compose.yaml and .env, which holds the secrets this server needs.")
        out.println()
        out.println("Now start it, and make the first account:")
        out.println()
        out.println("  docker compose up -d --wait")
        out.println("  docker compose exec server kpui-backend admin first-account")
    }

    /** An installation that is there gets this version's files and image; its settings stay. */
    private fun refresh(env: Path, args: List<String>) {
        if (args.isNotEmpty()) throw Problem("$directory has an installation already: change its .env, or remove that file to begin anew. Its data stays in Docker's volumes, and PostgreSQL's keeps the old password.")
        val lines = env.readLines()
        val setting = "KPUI_IMAGE=$image"
        val before = lines.firstOrNull { it.startsWith("KPUI_IMAGE=") }
        // In place, which keeps the file's mode and owner.
        Files.writeString(env, (if (before == null) lines + setting else lines.map { if (it == before) setting else it }).joinToString("\n", postfix = "\n"))
        writeFiles()
        out.println("This directory has an installation; its settings stay as they are.")
        out.println(if (before == null || before == setting) "It runs $image." else "It ran ${before.substringAfter('=')} and gets $image.")
        out.println("Back up first (./backup.sh <new directory>), then: docker compose up -d --wait")
    }

    private fun writeFiles() {
        for ((name, mode) in FILES) {
            val target = directory.resolve(name)
            Files.createDirectories(target.parent)
            val content = checkNotNull(Setup::class.java.getResourceAsStream("/deploy/$name")) { "$name is missing in this build" }
            // Readable for all, whatever the umask: containers read them as other users.
            content.use { Files.write(target, it.readBytes()) }
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(mode))
        }
    }

    // ---- questions ----

    private fun ask(): Installation {
        out.println("This sets up kpui-backend in this directory. Enter takes the answer in brackets.")
        out.println()
        val domain = answer("Domain the apps will reach the server at, such as kpui.example.org (empty: this computer only)", "") { it.isEmpty() || isDomain(it) }
            .lowercase().ifEmpty { null }
        val email = when {
            domain == null -> null
            !yes("Get certificates from Let's Encrypt with Caddy? (no: another reverse proxy runs here)", default = true) -> null
            else -> answer("E-mail address for Let's Encrypt", null) { isEmail(it) }
        }
        val postgres = yes("PostgreSQL instead of SQLite? SQLite is enough for a few dozen people", default = false)
        // Not asked: a second disk for the files is rare, and --s3 is there for it.
        val ntfy = if (domain != null && yes("A push server of your own? Without one, phones use any UnifiedPush server, such as ntfy.sh", default = false)) {
            answer("Its name", "ntfy.$domain") { isDomain(it) && it != domain }.lowercase()
        } else null
        val chat = if (yes("The chat's homeserver?", default = false)) {
            Installation.Chat(
                serverName = answer("What Matrix ids end with, as in @anna:example.org. It can never be changed", domain ?: "localhost") { isDomain(it) || it == "localhost" }.lowercase(),
                domain = domain?.let { own -> answer("The homeserver's name", "matrix.$own") { isDomain(it) && it != own && it != ntfy }.lowercase() },
            )
        } else null
        return Installation(domain, email, postgres, s3 = false, ntfy, chat)
    }

    private fun answer(question: String, default: String?, accept: (String) -> Boolean): String {
        repeat(5) {
            out.print(question + (if (default.isNullOrEmpty()) "" else " [$default]") + ": ")
            out.flush()
            val line = input.readLine() ?: throw Problem("\nNobody answers. Run the container with -it, or give the answers as options: setup --help")
            val answer = line.trim().ifEmpty { default }
            if (answer != null && accept(answer)) return answer
            out.println(if (line.isBlank()) "This one is needed." else "\"${line.trim()}\" does not work here.")
        }
        throw Problem("Nothing was written.")
    }

    private fun yes(question: String, default: Boolean): Boolean =
        answer("$question (y/n)", if (default) "y" else "n") { it.lowercase() in listOf("y", "yes", "n", "no") }.lowercase().startsWith("y")

    // ---- options ----

    private fun parse(args: List<String>): Installation {
        val values = mutableMapOf<String, String>()
        val rest = args.iterator()
        while (rest.hasNext()) {
            val option = rest.next()
            when (option) {
                in SWITCHES -> values[option] = ""
                in OPTIONS -> values[option] = if (rest.hasNext()) rest.next().lowercase() else throw Problem("$option needs a value")
                else -> throw Problem("Unknown option: $option\n$USAGE")
            }
        }
        val domain = values["--domain"]
        val email = values["--email"]
        if ((domain == null) == ("--local" !in values)) throw Problem("Say either --domain <name> or --local")
        if (domain == null && (email != null || "--ntfy" in values || "--own-proxy" in values || "--matrix-domain" in values)) throw Problem("--email, --own-proxy, --ntfy and --matrix-domain need --domain")
        if (domain != null && (email == null) == ("--own-proxy" !in values)) throw Problem("Say either --email <address>, for Let's Encrypt, or --own-proxy")
        if (email != null && !isEmail(email)) throw Problem("$email is not an e-mail address")
        if ("--matrix-domain" in values && "--chat" !in values) throw Problem("--matrix-domain needs --chat")
        val names = listOfNotNull(domain, values["--ntfy"], values["--matrix-domain"], values["--chat"]?.takeIf { it != "localhost" })
        names.firstOrNull { !isDomain(it) }?.let { throw Problem("$it is not a domain") }
        val installation = Installation(
            domain, email, "--postgres" in values, "--s3" in values, values["--ntfy"],
            values["--chat"]?.let { Installation.Chat(it, domain?.let { own -> values["--matrix-domain"] ?: "matrix.$own" }) },
        )
        if (installation.domains.toSet().size != installation.domains.size) throw Problem("The server, the push server and the homeserver each need a name of their own")
        return installation
    }

    // ---- the network ----

    /** What would keep the installation from working, in words; the host may still be on its way there. */
    private fun check(installation: Installation): List<String> = buildList {
        val own = network.ownAddresses().map { it.hostAddress.substringBefore('%') }.toSet()
        for (name in installation.domains) {
            val found = network.addressesOf(name).map { it.hostAddress.substringBefore('%') }
            when {
                found.isEmpty() -> add("$name has no DNS record yet. Make an A record (and AAAA for IPv6) with this host's address, or there will be no certificate.")
                installation.caddy && found.none { it in own } ->
                    add("$name leads to ${found.joinToString()}, which is not an address of this host. That is right only if a router or load balancer passes ports 80 and 443 on to it.")
                installation.caddy && found.any { it !in own } ->
                    add("$name also leads to ${found.filter { it !in own }.joinToString()}, which is not an address of this host. Let's Encrypt may ask there.")
            }
        }
        val ports = if (installation.caddy) listOf(80, 443, 8080) else listOf(8080)
        for (port in ports.filter(network::isTaken)) {
            add(
                if (port == 8080) "Another program listens on port 8080. Set KPUI_PORT=<a free one> in .env before you start."
                else "Another program listens on port $port, which Caddy needs. If it is a reverse proxy, begin again with --own-proxy.",
            )
        }
    }

    companion object {
        /** What an installation consists of besides `.env`, with the modes; the image has them from `deploy/`. */
        val FILES: Map<String, String> = linkedMapOf(
            "compose.yaml" to "rw-r--r--", "Caddyfile" to "rw-r--r--", "matrix/tuwunel.toml" to "rw-r--r--",
            "backup.sh" to "rwxr-xr-x", "restore.sh" to "rwxr-xr-x",
        )

        private val SWITCHES = setOf("--local", "--own-proxy", "--postgres", "--s3")
        private val OPTIONS = setOf("--domain", "--email", "--ntfy", "--chat", "--matrix-domain")

        const val USAGE: String = """Usage: kpui-backend setup [options], in the image, with the installation's directory at /setup:
  docker run --rm -it --network host -u "$(id -u):$(id -g)" -v "${'$'}PWD:/setup" <image> setup
Without options it asks. With them it does not:
  --domain <name>         where the apps reach the server, or --local for this computer only
  --email <address>       for certificates from Let's Encrypt, or --own-proxy when another
                          reverse proxy terminates TLS
  --postgres              PostgreSQL instead of SQLite
  --s3                    files and photos in an S3 server beside this one
  --ntfy <name>           a push server under a name of its own
  --chat <name>           the chat's homeserver; Matrix ids end with this name, for ever
  --matrix-domain <name>  the homeserver's own name (matrix.<domain> otherwise)
In a directory with an installation it brings the files of its version and keeps the settings."""

        private val LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

        internal fun isDomain(text: String): Boolean {
            val labels = text.lowercase().split('.')
            return text.length <= 253 && labels.size >= 2 && labels.all { LABEL.matches(it) } && labels.last().any { it.isLetter() }
        }

        // Only what cannot break .env or the Caddyfile; whether it arrives, Let's Encrypt finds out.
        internal fun isEmail(text: String): Boolean = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+").matches(text) && isDomain(text.substringAfter('@'))

        /** 32 random bytes in hex: nothing in them needs quoting in `.env`, a URL or a shell. */
        private fun randomSecret(): String {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
