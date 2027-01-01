package dev.kpui.backend.db

import dev.kpui.backend.testing.TestDatabases
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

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
    fun otherWorkThatBlocksKeepsNothingFromTheDatabase() = runBlocking {
        TestDatabases.open().use { db ->
            val done = CountDownLatch(1)
            // More than Dispatchers.IO has threads. They end by themselves, as a read that waits for
            // one of these threads cannot even be cancelled, and the test would hang instead of failing.
            val blocking = List(200) { launch(Dispatchers.IO) { done.await(BLOCKED, TimeUnit.SECONDS) } }
            try {
                withTimeout(5.seconds) {
                    assertEquals(0, db.read { count(it) })
                    db.write { connection ->
                        connection.createStatement().use { it.executeUpdate("INSERT INTO server_state (name, value) VALUES ('a', 'b')") }
                    }
                    assertEquals(1, db.read { count(it) })
                }
            } finally {
                done.countDown()
                blocking.joinAll()
            }
        }
    }

    @Test
    fun writesThatWaitForTheirTurnKeepNoReadWaiting() = runBlocking {
        val config = TestDatabases.newConfig()
        assumeTrue(config.dialect == Dialect.SQLITE, "PostgreSQL reads and writes with the same connections")
        TestDatabases.open(config).use { db ->
            val done = CountDownLatch(1)
            val writes = List(100) { launch { db.write { done.await(BLOCKED, TimeUnit.SECONDS) } } }
            yield()
            try {
                withTimeout(5.seconds) { assertEquals(0, db.read { count(it) }) }
            } finally {
                done.countDown()
                writes.joinAll()
            }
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

    private companion object {
        /** Seconds; longer than what is measured meanwhile may take. */
        const val BLOCKED = 10L
    }

    private fun count(connection: java.sql.Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM server_state").use { it.next(); it.getInt(1) }
        }
}
