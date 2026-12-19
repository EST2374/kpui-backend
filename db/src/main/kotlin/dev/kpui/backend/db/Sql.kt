package dev.kpui.backend.db

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/*
 * Small helpers over JDBC, so that the modules write their queries as plain portable SQL with `?`
 * parameters and nothing in between. Parameters are String, Int, Long, Boolean or null.
 */

/** Runs an INSERT, UPDATE or DELETE and returns the number of rows it changed. */
public fun Connection.update(sql: String, vararg params: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.bind(params)
        statement.executeUpdate()
    }

/** Runs a query and maps every row. */
public fun <T> Connection.queryList(sql: String, vararg params: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(params)
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(map(rows)) }
        }
    }

/** Runs a query and maps its first row, or returns null if it has none. */
public fun <T> Connection.queryOne(sql: String, vararg params: Any?, map: (ResultSet) -> T): T? =
    prepareStatement(sql).use { statement ->
        statement.bind(params)
        statement.maxRows = 1
        statement.executeQuery().use { rows -> if (rows.next()) map(rows) else null }
    }

/** The column [name] as a Long, or null if it is NULL. */
public fun ResultSet.getLongOrNull(name: String): Long? = getLong(name).takeUnless { wasNull() }

private fun PreparedStatement.bind(params: Array<out Any?>) {
    params.forEachIndexed { index, value ->
        val position = index + 1
        when (value) {
            null -> setNull(position, Types.NULL)
            is String -> setString(position, value)
            is Int -> setInt(position, value)
            is Long -> setLong(position, value)
            is Boolean -> setBoolean(position, value)
            else -> throw IllegalArgumentException("Unsupported SQL parameter type: ${value.javaClass.name}")
        }
    }
}
