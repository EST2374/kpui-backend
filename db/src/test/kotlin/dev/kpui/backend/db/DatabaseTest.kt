package dev.kpui.backend.db

import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DatabaseTest {
    @Test
    fun migratingTwiceChangesNothing() = runBlocking {
        val config = TestDatabases.newConfig()
        TestDatabases.open(config).use { it.migrate() }
        TestDatabases.open(config).use { db ->
            assertTrue(db.isReady())
            assertEquals(0, db.read { count(it) })
        }
    }

    @Test
    fun aFailedWriteLeavesNothingBehind() = runBlocking {
        TestDatabases.open().use { db ->
            assertFailsWith<IllegalStateException> {
                db.write { connection ->
                    connection.createStatement().use { it.executeUpdate("INSERT INTO server_state (name, value) VALUES ('a', 'b')") }
                    error("fails after the insert")
                }
            }
            assertEquals(0, db.read { count(it) })
        }
    }

    @Test
    fun theEpochStaysUntilItIsRenewed() = runBlocking {
        val config = TestDatabases.newConfig()
        val first = TestDatabases.open(config).use { ServerState.epoch(it) }
        TestDatabases.open(config).use { db ->
            assertEquals(first, ServerState.epoch(db), "a restart keeps the epoch")
            val renewed = ServerState.renewEpoch(db)
            assertNotEquals(first, renewed)
            assertEquals(renewed, ServerState.epoch(db))
        }
    }

    @Test
    fun aClosedDatabaseIsNotReady() = runBlocking {
        val db = TestDatabases.open()
        db.close()
        assertFalse(db.isReady())
    }

    @Test
    fun aFailureDoesNotQuoteWhatIsStored() = runBlocking {
        TestDatabases.open().use { db ->
            fun insert(connection: java.sql.Connection) =
                connection.createStatement().use { it.executeUpdate("INSERT INTO server_state (name, value) VALUES ('anna', 'b')") }
            db.write(::insert)
            val failure = assertFailsWith<java.sql.SQLException> { db.write(::insert) }
            assertFalse("anna" in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun theDialectComesFromTheUrl() {
        assertEquals(Dialect.SQLITE, Dialect.of("jdbc:sqlite:/tmp/kpui.db"))
        assertEquals(Dialect.POSTGRESQL, Dialect.of("jdbc:postgresql://db/kpui"))
        assertFailsWith<IllegalArgumentException> { Dialect.of("jdbc:mysql://db/kpui") }
    }

    @Test
    fun theConfigurationNeverPrintsItsPassword() {
        val config = DatabaseConfig("jdbc:postgresql://db/kpui", "kpui", "secret-password")
        assertFalse("secret" in config.toString())
    }

    private fun count(connection: java.sql.Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM server_state").use { it.next(); it.getInt(1) }
        }
}
