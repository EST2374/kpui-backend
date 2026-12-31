package dev.kpui.backend.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import java.nio.file.Path
import java.sql.Connection

/** The two databases the server runs on. */
public enum class Dialect(
    /** The folder under `db/migration` with this dialect's own migrations. */
    public val migrationFolder: String,
) {
    /** The default: one file, for a family's installation. */
    SQLITE("sqlite"),

    /** For more users, and what hosters offer. */
    POSTGRESQL("postgresql"),
    ;

    public companion object {
        /** The dialect of a JDBC [url]. */
        public fun of(url: String): Dialect = when {
            url.startsWith("jdbc:sqlite:") -> SQLITE
            url.startsWith("jdbc:postgresql:") -> POSTGRESQL
            // Only the driver's name: the rest of a URL can carry a password.
            else -> throw IllegalArgumentException("Only SQLite and PostgreSQL are supported, not ${url.removePrefix("jdbc:").substringBefore(':').take(32)}")
        }
    }
}

/** Where the database is and how to sign in to it. */
public data class DatabaseConfig(
    /** A JDBC URL: `jdbc:sqlite:/path/kpui.db` or `jdbc:postgresql://host/db`. */
    val url: String,
    val user: String? = null,
    val password: String? = null,
    /** Connections for reading (PostgreSQL: for everything). */
    val maxPoolSize: Int = 10,
) {
    /** The dialect of [url]. */
    val dialect: Dialect get() = Dialect.of(url)

    override fun toString(): String = "DatabaseConfig(dialect=$dialect, maxPoolSize=$maxPoolSize)"
}

/**
 * The server's database. Work runs in [read] or [write] blocks on a JDBC connection, off the
 * caller's thread.
 *
 * On SQLite every write goes through one connection, because SQLite allows one writer at a time
 * and a single writer queues writes in the pool instead of failing them with `SQLITE_BUSY`;
 * reads use a pool of their own beside it (WAL mode lets them run during a write). On PostgreSQL
 * both use the same pool.
 *
 * Each pool has threads of its own, as many as connections. On the threads that everything else
 * blocks (files, S3, other servers), enough of that work would keep the database from everybody.
 * And with a set for each pool, writes that wait for the one SQLite writer keep no read waiting.
 *
 * The blocks are not suspending on purpose: a transaction must never wait for anything but the
 * database while it holds the (SQLite) writer.
 */
public class Database private constructor(
    private val config: DatabaseConfig,
    private val writer: HikariDataSource,
    private val reader: HikariDataSource,
) : AutoCloseable {

    /** The dialect, for the few queries that differ. */
    public val dialect: Dialect = config.dialect

    // A view of the IO dispatcher is not bound by its 64 threads: it gets more beside them.
    private val readerThreads = Dispatchers.IO.limitedParallelism(reader.maximumPoolSize)
    private val writerThreads = if (writer === reader) readerThreads else Dispatchers.IO.limitedParallelism(writer.maximumPoolSize)

    /** Runs [block] on a connection for reading. Writing there is a bug that SQLite does not stop. */
    public suspend fun <T> read(block: (Connection) -> T): T = withContext(readerThreads) {
        reader.connection.use(block)
    }

    /** Runs [block] in a transaction, committed when it returns and rolled back when it throws. */
    public suspend fun <T> write(block: (Connection) -> T): T = withContext(writerThreads) {
        writer.connection.use { connection ->
            connection.autoCommit = false
            try {
                block(connection).also { connection.commit() }
            } catch (failure: Throwable) {
                connection.rollback()
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /** Writes a consistent copy of an SQLite database to the new file [file], while it is in use. */
    public suspend fun copyTo(file: Path) {
        check(dialect == Dialect.SQLITE) { "PostgreSQL is backed up with pg_dump" }
        read { connection ->
            // VACUUM INTO reads one snapshot, whatever is written meanwhile.
            connection.prepareStatement("VACUUM INTO ?").use {
                it.setString(1, file.toString())
                it.execute()
            }
        }
    }

    /** Whether the database answers a trivial query within a second. */
    public suspend fun isReady(): Boolean = try {
        read { connection ->
            connection.createStatement().use { statement ->
                statement.queryTimeout = 1
                statement.executeQuery("SELECT 1").use { it.next() }
            }
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Brings the schema up to date: the portable migrations in `db/migration/common` and the
     * dialect's own, if it has any. Run once at start, before serving.
     */
    public fun migrate() {
        flyway().migrate()
    }

    /** Whether [migrate] would change a database that already holds something. */
    public fun isOlderThanSchema(): Boolean = flyway().info().let { it.current() != null && it.pending().isNotEmpty() }

    private fun flyway(): Flyway {
        val locations = buildList {
            add("classpath:db/migration/common")
            val dialectFolder = "db/migration/${dialect.migrationFolder}"
            if (Database::class.java.classLoader.getResource(dialectFolder) != null) add("classpath:$dialectFolder")
        }
        // Flyway gets connections of its own instead of the pools: it may hold two at a time,
        // and SQLite's writer pool has one. On SQLite they switch the file to WAL first, as the
        // pools' connections would, and wait for locks like those do.
        val url = if (dialect == Dialect.SQLITE) {
            config.url + (if ('?' in config.url) "&" else "?") + "journal_mode=WAL&busy_timeout=5000"
        } else {
            config.url
        }
        return Flyway.configure()
            .dataSource(url, config.user, config.password)
            .locations(*locations.toTypedArray())
            .load()
    }

    override fun close() {
        if (reader !== writer) reader.close()
        writer.close()
    }

    /** Whether [close] was called. */
    public val isClosed: Boolean get() = writer.isClosed

    public companion object {
        /** Opens the pools; nothing is migrated yet (see [migrate]). */
        public fun connect(config: DatabaseConfig): Database {
            return when (config.dialect) {
                Dialect.SQLITE -> Database(
                    config,
                    writer = pool(config, name = "sqlite-writer", size = 1),
                    reader = pool(config, name = "sqlite-reader", size = config.maxPoolSize),
                )
                Dialect.POSTGRESQL -> pool(config, name = "postgresql", size = config.maxPoolSize)
                    .let { Database(config, it, it) }
            }
        }

        private fun pool(config: DatabaseConfig, name: String, size: Int): HikariDataSource {
            val hikari = HikariConfig().apply {
                poolName = name
                jdbcUrl = config.url
                username = config.user
                password = config.password
                maximumPoolSize = size
                // Start without connecting: the server should come up and answer /readyz with
                // 503 while the database is still starting (Compose, Kubernetes).
                initializationFailTimeout = -1
                if (config.dialect == Dialect.POSTGRESQL) {
                    // The server's detail quotes the row ("Key (username)=(anna) already exists"),
                    // and would take what people stored into the log with every failure.
                    addDataSourceProperty("logServerErrorDetail", "false")
                }
                if (config.dialect == Dialect.SQLITE) {
                    // No connections opened ahead in the background: one switching a new file to
                    // WAL while Flyway migrates it can deadlock the two (SQLITE_BUSY at once).
                    minimumIdle = 0
                    // Passed to the SQLite driver as pragmas on every connection.
                    addDataSourceProperty("journal_mode", "WAL")
                    addDataSourceProperty("synchronous", "NORMAL")
                    addDataSourceProperty("foreign_keys", "true")
                    addDataSourceProperty("busy_timeout", "5000")
                }
            }
            return HikariDataSource(hikari)
        }
    }
}
