/*
 * Copyright 2026 Bloomberg Finance L.P.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.bloomberg.selekt.jdbc.framework

import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

internal class JdbcCteReturningIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest(name = "{0}, {1}, {2}, executeQuery={3}")
    @MethodSource("returningCases")
    fun cteWritesReturnRowsAndPreserveTransactionSemantics(
        driver: DriverUnderTest,
        mutation: Mutation,
        prefix: CtePrefix,
        executeQuery: Boolean
    ) {
        driver.pool(directory.resolve("cte-returning.db")).use { pool ->
            pool.connection.use { connection ->
                driver.assertDriver(connection)
                createSchema(connection, mutation)
                connection.autoCommit = false
                val sql = "${prefix.sql} ${mutation.sql}"
                val returning = "$sql RETURNING id AS changed_id, value * 2 AS doubled, '$MARKER' AS marker"
                connection.prepareStatement(returning).use { statement ->
                    assertEquals(1, statement.parameterMetaData.parameterCount)
                    statement.setInt(1, 1)
                    assertEquals(returnedRows(mutation), fetchRows(statement, executeQuery))
                    assertEquals(storedRows(mutation), storedRows(connection))
                    connection.rollback()
                    assertEquals(initialRows(mutation), storedRows(connection))
                    // No matches still produce a ResultSet with the same columns.
                    statement.setInt(1, 0)
                    assertEquals(emptyList<List<Any>>(), fetchRows(statement, executeQuery))
                    assertEquals(initialRows(mutation), storedRows(connection))
                    connection.rollback()
                }
                connection.prepareStatement(sql).use { statement ->
                    statement.setInt(1, 1)
                    assertFalse(statement.execute())
                    assertEquals(3, statement.updateCount)
                    assertEquals(storedRows(mutation), storedRows(connection))
                }
                connection.rollback()
                // Closing and preparing again exercises Selekt's cached classification as well.
                connection.prepareStatement(returning).use { statement ->
                    statement.setInt(1, 1)
                    assertEquals(returnedRows(mutation), fetchRows(statement, executeQuery))
                }
                connection.commit()
            }
            pool.connection.use { connection -> assertEquals(storedRows(mutation), storedRows(connection)) }
        }
    }

    @ParameterizedTest
    @MethodSource("unsupportedCases")
    fun sqliteRejectsWritesInsideCteBodies(driver: DriverUnderTest, mutation: Mutation) {
        driver.pool(directory.resolve("unsupported-cte.db")).use { pool ->
            pool.connection.use { connection ->
                createSchema(connection, mutation)
                val failure = assertThrows<SQLException> {
                    connection.prepareStatement("WITH written AS (${mutation.sql} RETURNING id) SELECT id FROM written")
                        .use { error("SQLite accepted a data-modifying CTE body") }
                }
                assertTrue(failure.message.orEmpty().contains("syntax error", ignoreCase = true))
                assertEquals(initialRows(mutation), storedRows(connection))
            }
        }
    }

    private fun createSchema(connection: Connection, mutation: Mutation) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE seed (id INTEGER PRIMARY KEY)")
            statement.executeUpdate("INSERT INTO seed VALUES (7), (8), (9)")
            statement.executeUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY, value INTEGER NOT NULL)")
            if (mutation != Mutation.INSERT) {
                statement.executeUpdate("INSERT INTO items SELECT id, 10 FROM seed")
            }
        }
    }

    private fun fetchRows(statement: PreparedStatement, executeQuery: Boolean): List<List<Any>> {
        val result = if (executeQuery) {
            statement.executeQuery()
        } else {
            assertTrue(statement.execute())
            statement.resultSet.also { assertNotNull(it) }
        }
        assertEquals(-1, statement.updateCount)
        val rows = result.use {
            assertEquals(3, it.metaData.columnCount)
            assertEquals("changed_id", it.metaData.getColumnLabel(1))
            assertEquals("doubled", it.metaData.getColumnLabel(2))
            assertEquals("marker", it.metaData.getColumnLabel(3))
            buildList {
                while (it.next()) {
                    add(listOf(it.getInt(1), it.getInt(2), it.getString(3)))
                }
            }
        }
        assertFalse(statement.moreResults)
        assertEquals(-1, statement.updateCount)
        return rows.sortedBy { it[0] as Int }
    }

    private fun storedRows(connection: Connection): List<List<Int>> = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT id, value FROM items ORDER BY id").use { result ->
            buildList {
                while (result.next()) {
                    add(listOf(result.getInt(1), result.getInt(2)))
                }
            }
        }
    }

    private fun initialRows(mutation: Mutation): List<List<Int>> =
        if (mutation == Mutation.INSERT) emptyList() else (7..9).map { listOf(it, 10) }

    private fun storedRows(mutation: Mutation): List<List<Int>> = when (mutation) {
        Mutation.INSERT -> (7..9).map { listOf(it, 10) }
        Mutation.UPDATE -> (7..9).map { listOf(it, 11) }
        Mutation.DELETE -> emptyList()
    }

    private fun returnedRows(mutation: Mutation): List<List<Any>> =
        (7..9).map { listOf(it, if (mutation == Mutation.UPDATE) 22 else 20, MARKER) }

    internal enum class Mutation(val sql: String) {
        INSERT("INSERT INTO items(id, value) SELECT id, 10 FROM selected"),
        UPDATE("UPDATE items SET value = value + 1 WHERE id IN (SELECT id FROM selected)"),
        DELETE("DELETE FROM items WHERE id IN (SELECT id FROM selected)")
    }

    internal enum class CtePrefix(val sql: String) {
        ORDINARY("/* leading comment */ WITH selected(id) AS (SELECT id FROM seed WHERE ? > 0)"),
        RECURSIVE("WITH RECURSIVE selected(id) AS " +
            "(SELECT 7 WHERE ? > 0 UNION ALL SELECT id + 1 FROM selected WHERE id < 9)"),
        MATERIALIZED("WITH input(id) AS MATERIALIZED (SELECT id FROM seed WHERE ? > 0), " +
            "selected(id) AS NOT MATERIALIZED (SELECT id FROM input)")
    }

    private companion object {
        const val MARKER = "RETURNING ? /* literal */"

        @JvmStatic
        fun returningCases(): List<Arguments> = DriverUnderTest.entries.flatMap { driver ->
            Mutation.entries.flatMap { mutation ->
                CtePrefix.entries.flatMap { prefix ->
                    listOf(false, true).map { executeQuery -> Arguments.of(driver, mutation, prefix, executeQuery) }
                }
            }
        }

        @JvmStatic
        fun unsupportedCases(): List<Arguments> = DriverUnderTest.entries.flatMap { driver ->
            Mutation.entries.map { mutation -> Arguments.of(driver, mutation) }
        }
    }
}
