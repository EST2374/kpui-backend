package dev.kpui.backend.db

import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

/** Named values the server keeps about itself (`server_state`). */
public object ServerState {
    private const val EPOCH = "epoch"

    /**
     * The installation's epoch, made on the first call. Sync tokens carry it; a restore replaces
     * it ([renewEpoch]), and tokens with another epoch make clients resync.
     */
    public suspend fun epoch(db: Database): String = db.write { connection ->
        get(connection, EPOCH) ?: UUID.randomUUID().toString().also { set(connection, EPOCH, it, insert = true) }
    }

    /** The epoch without making one: null before the first [epoch]. Reads only. */
    public suspend fun currentEpoch(db: Database): String? = db.read { get(it, EPOCH) }

    /** Replaces the epoch, after a restore. Returns the new one. */
    public suspend fun renewEpoch(db: Database): String = db.write { connection ->
        val epoch = UUID.randomUUID().toString()
        set(connection, EPOCH, epoch, insert = get(connection, EPOCH) == null)
        epoch
    }

    /** The value [name], or null if the server has none. */
    public suspend fun value(db: Database, name: String): String? = db.read { get(it, name) }

    /**
     * The value [name], made by [make] and stored if the server has none yet. Two callers at once
     * agree on one value: the second sees what the first stored.
     */
    public suspend fun valueOrPut(db: Database, name: String, make: () -> String): String = try {
        db.write { connection ->
            get(connection, name) ?: make().also { set(connection, name, it, insert = true) }
        }
    } catch (failure: SQLException) {
        // PostgreSQL lets two transactions both find nothing; the one that inserts second fails
        // on the primary key and takes the first one's value.
        value(db, name) ?: throw failure
    }

    private fun get(connection: Connection, name: String): String? =
        connection.prepareStatement("SELECT value FROM server_state WHERE name = ?").use { statement ->
            statement.setString(1, name)
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    private fun set(connection: Connection, name: String, value: String, insert: Boolean) {
        val sql = if (insert) {
            "INSERT INTO server_state (value, name) VALUES (?, ?)"
        } else {
            "UPDATE server_state SET value = ? WHERE name = ?"
        }
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, value)
            statement.setString(2, name)
            statement.executeUpdate()
        }
    }
}
