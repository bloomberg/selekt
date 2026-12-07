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

package com.bloomberg.selekt.jdbc.statement

import com.bloomberg.selekt.jdbc.driver.SelektDriver
import java.nio.file.Path
import java.sql.Connection
import java.sql.Statement
import java.util.Properties
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcInsertUpdateCountTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun insertCountsIncludeEveryChangedRow(prepared: Boolean, execute: Boolean) = withConnection { connection ->
        val statements = listOf(
            "INSERT INTO items VALUES (1), (2), (3)" to 3,
            "INSERT INTO items SELECT id + 3 FROM items" to 3,
            "INSERT OR IGNORE INTO items VALUES (1)" to 0,
            "INSERT INTO items VALUES (1) ON CONFLICT DO NOTHING" to 0,
            "INSERT OR IGNORE INTO items VALUES (1), (7), (8)" to 2,
            "INSERT INTO items SELECT id + 10 FROM items WHERE id < 0" to 0
        )
        statements.forEach { (sql, expected) ->
            assertEquals(expected, update(connection, sql, prepared, execute), sql)
        }
    }

    @Test
    fun statementBatchReportsInsertSelectAndIgnoredCounts() = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE target(id INTEGER PRIMARY KEY)")
            statement.executeUpdate("INSERT INTO items VALUES (1), (2), (3), (4), (5)")
            statement.addBatch("INSERT INTO target SELECT id FROM items")
            statement.addBatch("INSERT OR IGNORE INTO target VALUES (1)")
            assertContentEquals(intArrayOf(5, 0), statement.executeBatch())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "INSERT OR IGNORE INTO items VALUES (?), (?), (?)",
        "INSERT INTO items VALUES (?), (?), (?) ON CONFLICT DO NOTHING"
    ])
    fun preparedBatchReportsSuccessForMixedInsertAndNoOpEntries(sql: String) = withConnection { connection ->
        connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { statement ->
            val entries = listOf(intArrayOf(1, 2, 3), intArrayOf(1, 2, 3), intArrayOf(3, 4, 5), intArrayOf(1, 2, 3))
            entries.forEach { values ->
                values.forEachIndexed { index, value -> statement.setInt(index + 1, value) }
                statement.addBatch()
            }

            assertContentEquals(IntArray(entries.size) { Statement.SUCCESS_NO_INFO }, statement.executeBatch())
            statement.generatedKeys.use { keys -> assertFalse(keys.next()) }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id FROM items ORDER BY id").use { rows ->
                val ids = buildList { while (rows.next()) add(rows.getInt(1)) }
                assertEquals(listOf(1, 2, 3, 4, 5), ids)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun ignoredInsertDoesNotReuseThePreviousGeneratedKey(prepared: Boolean) = withConnection { connection ->
        val sql = "INSERT OR IGNORE INTO items VALUES (11), (12), (13)"
        if (prepared) {
            connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { statement ->
                assertIgnoredInsertClearsKey(statement) { statement.executeUpdate() }
            }
        } else {
            connection.createStatement().use { statement ->
                assertIgnoredInsertClearsKey(statement) { statement.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS) }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun multiRowInsertKeepsTheLastGeneratedKey(prepared: Boolean) = withConnection { connection ->
        val sql = "INSERT INTO items VALUES (11), (12), (13)"
        if (prepared) {
            connection.prepareStatement(sql).use { statement ->
                assertEquals(3, statement.executeUpdate())
                statement.generatedKeys.use { keys ->
                    assertTrue(keys.next())
                    assertEquals(13L, keys.getLong(1))
                }
            }
        } else {
            connection.createStatement().use { statement ->
                assertEquals(3, statement.executeUpdate(sql))
                statement.generatedKeys.use { keys ->
                    assertTrue(keys.next())
                    assertEquals(13L, keys.getLong(1))
                }
            }
        }
    }

    private fun assertIgnoredInsertClearsKey(statement: Statement, insert: () -> Int) {
        assertEquals(3, insert())
        statement.generatedKeys.use { keys ->
            assertTrue(keys.next())
            assertEquals(13L, keys.getLong(1))
            assertFalse(keys.next())
        }
        assertEquals(0, insert())
        statement.generatedKeys.use { keys -> assertFalse(keys.next()) }
    }

    private fun update(connection: Connection, sql: String, prepared: Boolean, execute: Boolean): Int = if (prepared) {
        connection.prepareStatement(sql).use { statement ->
            if (execute) {
                assertFalse(statement.execute())
                statement.updateCount
            } else {
                statement.executeUpdate()
            }
        }
    } else {
        connection.createStatement().use { statement ->
            if (execute) {
                assertFalse(statement.execute(sql))
                statement.updateCount
            } else {
                statement.executeUpdate(sql)
            }
        }
    }

    private fun withConnection(block: (Connection) -> Unit) {
        val url = "jdbc:sqlite:${directory.resolve("counts.db")}"
        assertNotNull(SelektDriver().connect(url, Properties())).use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            block(connection)
        }
    }
}
