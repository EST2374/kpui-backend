package dev.kpui.backend.server

import dev.kpui.backend.db.Database
import dev.kpui.backend.testing.TestDatabases
import dev.kpui.backend.testing.validatingAgainstContract
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication

/** What a test of the server gets: the database, a client checked against the contract, and a plain one. */
class ServerTest(
    val db: Database,
    /** Fails the test on any response the contract does not describe. */
    val client: HttpClient,
    /** For responses outside the contract on purpose (unknown routes). */
    val plainClient: HttpClient,
    val builder: ApplicationTestBuilder,
)

/** Runs [block] against the whole server on a fresh test database (SQLite or PostgreSQL by -Pdb). */
fun serverTest(block: suspend ServerTest.() -> Unit) {
    TestDatabases.open().use { db ->
        testApplication {
            application { kpuiModule(Services(db)) }
            val client = createClient { install(ContentNegotiation) { json(KpuiJson) } }.validatingAgainstContract()
            ServerTest(db, client, createClient { }, this).block()
        }
    }
}
