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

package com.bloomberg.selekt.jdbc.driver

import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcSessionLocalStateTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun temporaryTablesRemainVisible(prepared: Boolean) {
        connect().use { connection ->
            execute(connection, "/* local */ CREATE TEMP TABLE staged(value INTEGER)", prepared)
            execute(connection, "INSERT INTO staged VALUES (1), (2)", prepared)
            assertEquals("2", scalar(connection, "SELECT count(*) FROM staged", prepared))
            connection.autoCommit = false
            execute(connection, "INSERT INTO staged VALUES (3)", prepared)
            connection.rollback()
            assertEquals("2", scalar(connection, "SELECT count(*) FROM staged", prepared))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun attachedSchemasRemainVisible(prepared: Boolean) {
        connect().use { connection ->
            execute(connection, "ATTACH DATABASE ':memory:' AS auxiliary", prepared)
            execute(connection, "CREATE TABLE auxiliary.items(value INTEGER)", prepared)
            execute(connection, "INSERT INTO auxiliary.items VALUES (7)", prepared)
            assertEquals("7", scalar(connection, "SELECT value FROM auxiliary.items", prepared))
            execute(connection, "DETACH DATABASE auxiliary", prepared)
            assertFailsWith<SQLException> { scalar(connection, "SELECT value FROM auxiliary.items", prepared) }
        }
    }

    @Test
    fun journalModeAssignmentReturnsItsRowsOnThePrimary() {
        connect().use { connection ->
            assertEquals("delete", scalar(connection, "PRAGMA journal_mode=DELETE", false))
            assertEquals("delete", scalar(connection, "PRAGMA journal_mode", false))
        }
    }

    @Test
    fun connectionScopedPragmasAffectLaterStatements() {
        connect().use { connection ->
            execute(connection, "PRAGMA foreign_keys=OFF", false)
            assertEquals("0", scalar(connection, "PRAGMA foreign_keys", false))
        }
    }

    @Test
    fun pinningKeepsAnExistingReaderCursorValid() {
        connect().use { connection ->
            execute(connection, "CREATE TABLE items(value INTEGER)", false)
            execute(connection, "INSERT INTO items VALUES (1), (2)", false)
            connection.createStatement().use { reader ->
                reader.executeQuery("SELECT value FROM items ORDER BY value").use { rows ->
                    assertTrue(rows.next())
                    execute(connection, "CREATE TEMP TABLE staged(value INTEGER)", false)
                    assertEquals("0", scalar(connection, "SELECT count(*) FROM staged", false))
                    assertTrue(rows.next())
                    assertEquals(2, rows.getInt(1))
                }
            }
        }
    }

    @Test
    fun closingPinnedConnectionReleasesThePrimary() {
        connect().use { first ->
            connect().use { second ->
                execute(first, "CREATE TEMP TABLE staged(value INTEGER)", false)
                val failure = assertFailsWith<SQLException> {
                    execute(second, "CREATE TABLE blocked(value INTEGER)", false)
                }
                assertTrue(failure.message.orEmpty().contains("pinned"))
                first.close()
                execute(second, "CREATE TABLE available(value INTEGER)", false)
                assertEquals("0", scalar(second, "SELECT count(*) FROM available", false))
            }
        }
    }

    @Test
    fun executeQueryRejectsDdlWithoutExecutingIt() {
        connect().use { connection ->
            val failure = assertFailsWith<SQLException> {
                scalar(connection, "CREATE TABLE unexpected(value INTEGER)", false)
            }
            assertTrue(failure.message.orEmpty().contains("does not return a ResultSet"))
            assertEquals("0", scalar(connection, "SELECT count(*) FROM sqlite_schema WHERE name='unexpected'", false))
        }
    }

    private fun execute(connection: Connection, sql: String, prepared: Boolean) {
        if (prepared) {
            connection.prepareStatement(sql).use { it.execute() }
        } else {
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun scalar(connection: Connection, sql: String, prepared: Boolean): String? = if (prepared) {
        connection.prepareStatement(sql).use { statement ->
            statement.executeQuery().use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }
    } else {
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                assertTrue(rows.next())
                rows.getString(1)
            }
        }
    }

    private fun connect(): Connection = assertNotNull(SelektDriver().connect(
        "jdbc:sqlite:${directory.resolve("local-state.db")}", Properties()
    ))
}
