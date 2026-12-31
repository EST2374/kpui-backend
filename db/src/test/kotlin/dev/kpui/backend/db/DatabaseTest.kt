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
    fun refreshesStoredBeforeAreRoundedToTheirDay() = runBlocking {
        TestDatabases.open().use { db ->
            val day = 1_768_435_200_000 // 2026-01-15T00:00:00Z
            db.write { connection ->
                connection.update("INSERT INTO accounts (id, username, display_name, password_hash, role, created_at) VALUES ('a', 'alice', 'Alice', '-', 'member', 0)")
                connection.update(
                    """INSERT INTO sessions (id, account_id, name, platform, created_at, last_seen_on, access_hash, access_expires_at, refresh_hash, refresh_expires_at)
                       VALUES ('s', 'a', 'Phone', 'android', 0, '2026-01-15', 'x', 0, 'y', 0)""",
                )
                for (time in listOf(day, day + 1, day + 86_399_999, day + 86_400_000)) {
                    connection.update("INSERT INTO used_refresh_tokens (token_hash, session_id, used_at) VALUES (?, 's', ?)", "$time", time)
                }
                // The migration itself, on rows like those of an older server.
                connection.update(Database::class.java.getResource("/db/migration/common/V17__used_refresh_tokens_by_day.sql")!!.readText())
            }
            val days = db.read { connection -> connection.queryList("SELECT used_at FROM used_refresh_tokens ORDER BY used_at") { it.getLong(1) } }
            assertEquals(listOf(day, day, day, day + 86_400_000), days)
        }
    }

    @Test
    fun aClosedDatabaseIsNotReady() = runBlocking {
        val db = TestDatabases.open()
        db.close()
        assertFalse(db.isReady())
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
