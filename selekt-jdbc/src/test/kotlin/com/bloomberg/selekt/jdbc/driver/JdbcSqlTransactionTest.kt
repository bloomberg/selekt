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
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcSqlTransactionTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["BEGIN", "-- start\nBEGIN IMMEDIATE", "/* start */ BEGIN DEFERRED TRANSACTION"])
    fun statementRollbackDiscardsWrites(begin: String) {
        connect().use { connection ->
            createSchema(connection)
            connection.createStatement().use { statement ->
                statement.execute(begin)
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                statement.execute("/* end */ ROLLBACK")
            }
            assertEquals(0, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun preparedTransactionControlHonoursRollback(commit: Boolean) {
        connect().use { connection ->
            createSchema(connection)
            connection.prepareStatement("BEGIN").use { assertFalse(it.execute()) }
            connection.prepareStatement("INSERT INTO items VALUES (?)").use {
                it.setInt(1, 1)
                it.executeUpdate()
            }
            connection.prepareStatement(if (commit) { "COMMIT" } else { "ROLLBACK" }).use {
                assertFalse(it.execute())
            }
            assertEquals(if (commit) { 1 } else { 0 }, count(connection))
        }
    }

    @Test
    fun statementUpdateAndExecuteShareTransactionState() {
        connect().use { connection ->
            createSchema(connection)
            connection.createStatement().use { statement ->
                assertEquals(0, statement.executeUpdate("BEGIN"))
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                assertFalse(statement.execute("END TRANSACTION"))
            }
            assertEquals(1, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun nestedSqlBeginFailsWithoutChangingTheOuterTransaction(execution: Int) {
        connect().use { connection ->
            createSchema(connection)
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            val failure = assertFailsWith<SQLException> {
                control(connection, "/* nested */ BEGIN IMMEDIATE", execution)
            }
            assertEquals("25000", failure.sqlState)
            assertEquals(1, count(connection))
            control(connection, "ROLLBACK", execution)
            assertEquals(0, count(connection))
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (2)") }
            control(connection, "COMMIT", execution)
            assertEquals(1, count(connection))
        }
    }

    @ParameterizedTest
    @CsvSource("0, false", "0, true", "1, false", "1, true", "2, false", "2, true", "3, false", "3, true")
    fun sqlEndLeavesJdbcManualModeReadyForTheNextTransaction(execution: Int, commit: Boolean) {
        connect().use { connection ->
            createSchema(connection)
            connection.autoCommit = false
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            control(connection, if (commit) { "COMMIT" } else { "ROLLBACK" }, execution)
            assertFalse(connection.autoCommit)
            assertEquals(if (commit) { 1 } else { 0 }, count(connection))
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (2)") }
            connection.rollback()
            assertEquals(if (commit) { 1 } else { 0 }, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun sqlTransactionReadsItsOwnWritesWithoutPublishingThem(resultType: Int) {
        connect().use { owner ->
            createSchema(owner)
            connect().use { observer ->
                control(owner, "BEGIN", 0)
                owner.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
                assertEquals(1, count(owner, resultType))
                assertEquals(0, count(observer))
                control(owner, "COMMIT", 3)
                assertEquals(1, count(observer))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun rawSavepointsKeepTheOuterTransactionIntact(execution: Int) {
        connect().use { connection ->
            createSchema(connection)
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            control(connection, "SAVEPOINT \"first point\"", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (2)") }
            control(connection, "SAVEPOINT nested", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (3)") }
            control(connection, "ROLLBACK TRANSACTION TO SAVEPOINT \"first point\"", execution)
            assertEquals(1, count(connection))
            control(connection, "RELEASE SAVEPOINT \"first point\"", execution)
            control(connection, "END TRANSACTION", execution)
            assertEquals(1, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun invalidCommandsDoNotCommitOrReplaceTheActiveTransaction(execution: Int) {
        connect().use { connection ->
            createSchema(connection)
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            assertFailsWith<SQLException> { control(connection, "COMMIT invalid syntax", execution) }
            assertFailsWith<SQLException> { control(connection, "ROLLBACK TO missing_point", execution) }
            assertEquals(1, count(connection))
            control(connection, "ROLLBACK", execution)
            assertEquals(0, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun failedDeferredCommitRollsBackAndReleasesTheWriter(execution: Int) {
        connect().use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE parent(id INTEGER PRIMARY KEY)")
                it.executeUpdate(
                    "CREATE TABLE child(id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)"
                )
            }
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO child VALUES (1)") }
            assertFailsWith<SQLException> { control(connection, "COMMIT", execution) }
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM child").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(0, rows.getInt(1))
                }
                statement.executeUpdate("INSERT INTO parent VALUES (1)")
            }
            control(connection, "BEGIN", execution)
            connection.createStatement().use { it.executeUpdate("INSERT INTO child VALUES (1)") }
            control(connection, "COMMIT", execution)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun closeRollsBackTheSqlTransactionAndReleasesTheWriter(execution: Int) {
        connect().use { observer ->
            createSchema(observer)
            connect().use { owner ->
                control(owner, "BEGIN", execution)
                owner.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
                control(owner, "SAVEPOINT pending", execution)
                owner.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (2)") }
            }
            assertEquals(0, count(observer))
            observer.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (3)") }
            assertEquals(1, count(observer))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "false, BEGIN", "true, BEGIN", "false, BEGIN IMMEDIATE", "true, BEGIN IMMEDIATE",
        "false, BEGIN EXCLUSIVE", "true, BEGIN EXCLUSIVE", "false, COMMIT", "true, COMMIT",
        "false, ROLLBACK", "true, ROLLBACK", "false, SAVEPOINT point", "true, SAVEPOINT point"
    )
    fun transactionCommandsAreRejectedInBatches(prepared: Boolean, sql: String) {
        connect().use { connection ->
            createSchema(connection)
            if (prepared) {
                connection.prepareStatement(sql).use {
                    it.addBatch()
                    assertFailsWith<SQLException> { it.executeBatch() }
                }
            } else {
                connection.createStatement().use {
                    it.addBatch(sql)
                    assertFailsWith<SQLException> { it.executeBatch() }
                }
            }
            control(connection, "BEGIN", 0)
            control(connection, "ROLLBACK", 0)
        }
    }

    @ParameterizedTest
    @CsvSource("false, BEGIN", "true, BEGIN", "false, COMMIT", "true, COMMIT", "false, ROLLBACK", "true, ROLLBACK")
    fun queryOnlyCallsRejectControlWithoutChangingTheTransaction(prepared: Boolean, sql: String) {
        connect().use { connection ->
            createSchema(connection)
            control(connection, "BEGIN", 0)
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            if (prepared) {
                connection.prepareStatement(sql).use { assertFailsWith<SQLException> { it.executeQuery() } }
            } else {
                connection.createStatement().use { assertFailsWith<SQLException> { it.executeQuery(sql) } }
            }
            assertEquals(1, count(connection))
            control(connection, "ROLLBACK", 0)
            assertEquals(0, count(connection))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "false, ' \u000BBEGIN'", "true, ' \u000BBEGIN'", "false, '; /* start */ begin deferred'",
        "true, '; /* start */ begin deferred'", "false, '\uFEFFBEGIN'", "true, '\uFEFFBEGIN'"
    )
    fun sqliteSeparatorsDoNotRouteTransactionsToReaders(prepared: Boolean, begin: String) {
        connect().use { connection ->
            createSchema(connection)
            control(connection, begin, if (prepared) { 2 } else { 0 })
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            control(connection, "ROLLBACK", if (prepared) { 3 } else { 1 })
            assertEquals(0, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun sqlBeginCannotNestInsideAJdbcTransaction(execution: Int) {
        connect().use { connection ->
            createSchema(connection)
            connection.autoCommit = false
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            assertFailsWith<SQLException> { control(connection, "BEGIN", execution) }
            connection.rollback()
            assertEquals(0, count(connection))
        }
    }

    @Test
    fun transactionControlClearsPreviousGeneratedKeys() {
        connect().use { connection ->
            createSchema(connection)
            connection.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                statement.generatedKeys.use { assertTrue(it.next()) }
                assertFalse(statement.execute("BEGIN"))
                statement.generatedKeys.use { assertFalse(it.next()) }
                assertFalse(statement.execute("ROLLBACK"))
            }
            assertEquals(1, count(connection))
        }
    }

    private fun control(connection: Connection, sql: String, execution: Int) {
        when (execution) {
            0 -> connection.createStatement().use {
                assertFalse(it.execute(sql))
                assertEquals(0, it.updateCount)
            }
            1 -> connection.createStatement().use { assertEquals(0, it.executeUpdate(sql)) }
            2 -> connection.prepareStatement(sql).use {
                assertFalse(it.execute())
                assertEquals(0, it.updateCount)
            }
            else -> connection.prepareStatement(sql).use { assertEquals(0, it.executeUpdate()) }
        }
    }

    private fun createSchema(connection: Connection) {
        connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
    }

    private fun count(connection: Connection, resultType: Int = ResultSet.TYPE_FORWARD_ONLY): Int =
        connection.createStatement(resultType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.executeQuery("SELECT count(*) FROM items").use { rows ->
                assertTrue(rows.next())
                rows.getInt(1)
            }
        }

    private fun connect(): Connection = assertNotNull(SelektDriver().connect(
        "jdbc:sqlite:${directory.resolve("transactions.db")}", Properties()
    ))
}
