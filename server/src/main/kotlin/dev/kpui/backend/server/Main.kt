package dev.kpui.backend.server

import dev.kpui.backend.db.Database
import dev.kpui.backend.db.ServerState
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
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
    // Before the first logger exists: development logs are lines for people, not JSON.
    if (commandLine.dev) System.setProperty("logback.configurationFile", "logback-dev.xml")
    val log = LoggerFactory.getLogger("dev.kpui.backend.server")

    val config = ServerConfig.load(commandLine)
    Files.createDirectories(config.dataDir)
    val db = Database.connect(config.db)
    migrateWhenReachable(db, log)
    runBlocking { ServerState.epoch(db) }

    val server = embeddedServer(Netty, port = config.port, host = config.host) {
        kpuiModule(Services(db))
    }
    server.monitor.subscribe(ApplicationStopped) { db.close() }
    log.atInfo()
        .addKeyValue("host", config.host)
        .addKeyValue("port", config.port)
        .addKeyValue("database", config.db.dialect.name.lowercase())
        .log("kpui-backend starting")
    server.start(wait = true)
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
