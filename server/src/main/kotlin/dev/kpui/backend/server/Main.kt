package dev.kpui.backend.server

import dev.kpui.backend.blobs.FileBlobStore
import dev.kpui.backend.blobs.S3BlobStore
import dev.kpui.backend.db.Database
import dev.kpui.backend.db.ServerState
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import kotlin.system.exitProcess

/** Starts the server: settings, database and schema, then HTTP. */
public fun main(args: Array<String>) {
    val commandLine = try {
        CommandLine.parse(args)
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        System.err.println(CommandLine.USAGE)
        exitProcess(2)
    }
    if (commandLine.help) {
        println(CommandLine.USAGE)
        return
    }
    commandLine.setup?.let { options ->
        if ("--help" in options) return println(Setup.USAGE)
        val image = System.getenv("KPUI_IMAGE") ?: "kpui-backend:dev"
        val directory = Path.of(System.getenv("KPUI_SETUP_DIR") ?: "/setup")
        exitProcess(Setup(directory, image, System.`in`.bufferedReader(), utf8(FileDescriptor.out), utf8(FileDescriptor.err)).run(options))
    }
    // Before the first logger exists: development logs are lines for people, not JSON.
    if (commandLine.dev) System.setProperty("logback.configurationFile", "logback-dev.xml")
    else if (commandLine.admin != null) System.setProperty("logback.configurationFile", "logback-admin.xml")
    val log = LoggerFactory.getLogger("dev.kpui.backend.server")

    val config = ServerConfig.load(commandLine)
    Files.createDirectories(config.dataDir)
    val db = Database.connect(config.db)
    val backups = config.backupsDir?.let { Backups(db, it, config.dataDir) }
    // Before a new version changes the database: the way back from an update.
    if (backups != null && db.isOlderThanSchema()) {
        try {
            runBlocking { backups.make() }
        } catch (e: IOException) {
            log.error("Backing up before the update of the database failed", e)
        } catch (e: SQLException) {
            log.error("Backing up before the update of the database failed", e)
        }
    }
    migrateWhenReachable(db, log)
    runBlocking { ServerState.epoch(db) }
    val blobStore = config.s3?.let { S3BlobStore(it) } ?: FileBlobStore(config.dataDir.resolve("blobs"))
    val homeNetwork = config.homeNetworkPort?.let { HomeNetwork.open(it, config.dataDir.resolve(Backups.HOME_NETWORK)) }
    val services = Services(
        db,
        trustForwardedHeaders = config.trustForwardedHeaders,
        retentionConfig = config.retention,
        blobStore = blobStore,
        uploadsDir = config.dataDir.resolve("uploads"),
        blobsConfig = config.blobs,
        pushConfig = config.push,
        passkeys = config.passkeys,
        photosConfig = config.photos,
        oidcConfig = config.oidc,
        feedbackConfig = config.feedback,
        chatConfig = config.chat,
        liveView = config.liveView,
        homeNetwork = homeNetwork,
        backups = backups,
    )

    commandLine.admin?.let { command ->
        val code = runBlocking { 
            val firstAccount = FirstAccount(config.publicUrl, draw = System.console() != null)
            AdminCommand.run(services, command, System.`in`.bufferedReader(), utf8(FileDescriptor.out), utf8(FileDescriptor.err), firstAccount)
        }
        db.close()
        exitProcess(code)
    }
    runBlocking {
        if (commandLine.dev) {
            val created = DevSeed.apply(services.auth, File("dev/seed.conf"))
            if (created.isNotEmpty()) log.info("Created the development accounts {}", created.joinToString())
        }
        // The way to the first account without a mail server: a token on the console, valid a day
        // and replaced at every start until it is used. Printed, not logged, as it is a secret.
        services.auth.renewSetupToken()?.let { token ->
            println("No account exists yet. Register the first one, an admin, with this setup token (valid 24 hours):")
            println("  $token")
            if (config.liveView) println("In a browser: http://localhost:${config.port}/live#setup=$token")
        }
    }

    homeNetwork?.let { home ->
        // For the start script and people alike; neither the addresses nor the code are a secret.
        println("In your own network: ${home.addresses.joinToString(" or ").ifEmpty { "no network now, port ${home.port}" }}")
        println("The apps ask you to compare this code: ${home.code}")
        try {
            ServiceDiscovery(home).start()
        } catch (e: IOException) {
            // The apps still reach the server by its address.
            log.warn("The apps cannot search for this server in the network: {}", e.message)
        }
    }

    val server = httpServer(services, config.host, config.port, homeNetwork)
    val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    services.retention.start(jobs)
    services.push.start(jobs)
    services.chat.start(jobs)
    backups?.start(jobs)
    server.monitor.subscribe(ApplicationStopped) {
        jobs.cancel()
        db.close()
    }
    log.atInfo()
        .addKeyValue("host", config.host)
        .addKeyValue("port", config.port)
        .addKeyValue("database", config.db.dialect.name.lowercase())
        .addKeyValue("blobs", if (config.s3 != null) "s3" else "file")
        .addKeyValue("passkeys", config.passkeys?.rpId ?: "off")
        .log("kpui-backend starting")
    server.start(wait = true)
}

/** A container has no locale, and Java would write a question mark for everything but ASCII. */
private fun utf8(descriptor: FileDescriptor) = PrintStream(FileOutputStream(descriptor), true, Charsets.UTF_8)

/** The HTTP server on [host] and [port], and with [homeNetwork] on its port too, encrypted; not started yet. */
internal fun httpServer(services: Services, host: String, port: Int, homeNetwork: HomeNetwork?): EmbeddedServer<*, *> =
    embeddedServer(
        Netty,
        configure = {
            connector {
                this.host = host
                this.port = port
            }
            homeNetwork?.let { home ->
                val password = HomeNetwork.PASSWORD.toCharArray()
                sslConnector(home.identity, HomeNetwork.ALIAS, { password }, { password }) { this.port = home.port }
            }
        },
    ) {
        kpuiModule(services)
    }

/**
 * Migrates the schema, waiting up to a minute for the database: under Compose, PostgreSQL may
 * still be starting when the server is.
 */
private fun migrateWhenReachable(db: Database, log: org.slf4j.Logger) {
    val deadline = System.nanoTime() + 60_000_000_000
    while (true) {
        try {
            db.migrate()
            return
        } catch (e: Exception) {
            if (System.nanoTime() > deadline) throw e
            log.warn("Database not reachable yet, retrying in 2 s: {}", e.javaClass.simpleName)
            Thread.sleep(2_000)
        }
    }
}
