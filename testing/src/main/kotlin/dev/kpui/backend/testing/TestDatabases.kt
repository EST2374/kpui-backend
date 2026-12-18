package dev.kpui.backend.testing

import dev.kpui.backend.db.Database
import dev.kpui.backend.db.DatabaseConfig
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fresh databases for tests, of the kind Gradle chose (`-Pdb=sqlite`, the default, or
 * `-Pdb=postgres`). Every call gives an empty database of its own, so tests never see each
 * other's data and may run in any order.
 */
public object TestDatabases {
    /** `sqlite` or `postgres`. */
    public val kind: String = System.getProperty("kpui.test.db", "sqlite")

    /** The configuration of a new, empty database. */
    public fun newConfig(): DatabaseConfig = when (kind) {
        "sqlite" -> DatabaseConfig("jdbc:sqlite:" + Files.createTempDirectory("kpui-test").resolve("kpui.db"))
        "postgres" -> Postgres.newDatabase()
        else -> error("Unknown test database '$kind': use -Pdb=sqlite or -Pdb=postgres")
    }

    /** A new database with the schema migrated. The caller closes it. */
    public fun open(config: DatabaseConfig = newConfig()): Database =
        Database.connect(config).also { it.migrate() }

    /** One PostgreSQL container for the whole test JVM, with a database per test. */
    private object Postgres {
        private val container by lazy {
            PostgreSQLContainer("postgres:17-alpine").also { it.start() }
        }
        private val counter = AtomicInteger()

        fun newDatabase(): DatabaseConfig {
            val name = "kpui_test_${counter.incrementAndGet()}"
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { admin ->
                admin.createStatement().use { it.execute("CREATE DATABASE $name") }
            }
            val url = container.jdbcUrl.replace("/${container.databaseName}", "/$name")
            return DatabaseConfig(url, container.username, container.password, maxPoolSize = 4)
        }
    }
}
