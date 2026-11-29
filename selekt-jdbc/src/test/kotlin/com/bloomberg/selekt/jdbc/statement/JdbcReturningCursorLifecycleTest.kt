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

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class JdbcReturningCursorLifecycleTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest(name = "{0}, {1}, autoCommit={2}")
    @MethodSource("cases")
    fun returningCursorKeepsTheWriteAtomicAndReleasesItsLease(
        mutation: Mutation,
        outcome: Outcome,
        autoCommit: Boolean
    ) {
        withSource { source ->
            source.connection.use { connection ->
                createSchema(connection, mutation)
                connection.autoCommit = autoCommit
                val cacheEntry = exerciseCursor(connection, mutation, outcome)
                if (!autoCommit) {
                    connection.rollback()
                }
                val rolledBack = !autoCommit || outcome == Outcome.CANCEL || outcome == Outcome.SQL_FAILURE
                assertRows(connection, mutation, changed = !rolledBack)
                verifyReuse(connection, mutation, cacheEntry.takeIf { outcome == Outcome.CANCEL })
                // Borrow another session while the first remains open: a leaked primary lease would block this.
                verifyOtherBorrower(source, mutation)
            }
        }
    }

    private fun exerciseCursor(
        connection: Connection,
        mutation: Mutation,
        outcome: Outcome
    ): PreparedStatementCacheEntry {
        val projection = if (outcome == Outcome.SQL_FAILURE) "abs(-9223372036854775808)" else "id"
        return connection.prepareStatement("${mutation.sql} RETURNING $projection").use { statement ->
            val cacheEntry = assertIs<JdbcPreparedStatement>(statement).cacheEntry
            statement.executeQuery().use { result -> consumeRows(statement, result, outcome) }
            cacheEntry
        }
    }

    private fun consumeRows(statement: PreparedStatement, result: ResultSet, outcome: Outcome) {
        if (outcome == Outcome.SQL_FAILURE) {
            assertFailsWith<SQLException> { result.next() }
            return
        }
        val ids = mutableListOf<Int>()
        repeat(3) {
            assertTrue(result.next())
            ids.add(result.getInt(1))
        }
        when (outcome) {
            Outcome.EXHAUST -> {
                while (result.next()) { ids.add(result.getInt(1)) }
                assertEquals((1..ROW_COUNT).toList(), ids.sorted())
            }
            Outcome.CLOSE_EARLY -> Unit
            Outcome.CALLER_FAILURE -> assertFailsWith<SQLException> { result.getInt(0) }
            Outcome.CANCEL -> {
                statement.cancel()
                assertFailsWith<SQLTimeoutException> { drain(result) }
            }
            Outcome.SQL_FAILURE -> error("Handled before fetching")
        }
    }

    private fun verifyReuse(
        connection: Connection,
        mutation: Mutation,
        cancelledEntry: PreparedStatementCacheEntry?
    ) {
        // Preparing the same valid SQL must work after cancellation/error and cache return.
        connection.autoCommit = true
        resetItems(connection, mutation)
        connection.prepareStatement("${mutation.sql} RETURNING id").use { statement ->
            if (cancelledEntry != null) {
                assertSame(cancelledEntry, assertIs<JdbcPreparedStatement>(statement).cacheEntry,
                    "Cancellation must allow the exact SQL and cached entry to be reused")
            }
            statement.executeQuery().use { result ->
                var count = 0
                while (result.next()) { ++count }
                assertEquals(ROW_COUNT, count)
            }
        }
        assertRows(connection, mutation, changed = true)
    }

    private fun verifyOtherBorrower(source: SelektDataSource, mutation: Mutation) {
        source.connection.use { borrower ->
            borrower.createStatement().use { it.executeUpdate("INSERT INTO recovery VALUES (1)") }
            assertRows(borrower, mutation, changed = true)
        }
    }

    private fun withSource(block: (SelektDataSource) -> Unit) {
        val source = SelektDataSource().apply {
            databasePath = directory.resolve("returning-lifecycle.db").toString()
            cursorWindowSize = 2
        }
        try {
            block(source)
        } finally {
            source.close()
        }
    }

    private fun createSchema(connection: Connection, mutation: Mutation) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE seed (id INTEGER PRIMARY KEY)")
            statement.executeUpdate("WITH RECURSIVE seq(id) AS (VALUES (1) UNION ALL " +
                "SELECT id + 1 FROM seq WHERE id < $ROW_COUNT) INSERT INTO seed SELECT id FROM seq")
            statement.executeUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY, value INTEGER NOT NULL)")
            statement.executeUpdate("CREATE TABLE recovery (id INTEGER PRIMARY KEY)")
        }
        resetItems(connection, mutation)
    }

    private fun resetItems(connection: Connection, mutation: Mutation) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("DELETE FROM items")
            if (mutation != Mutation.INSERT) {
                statement.executeUpdate("INSERT INTO items SELECT id, 0 FROM seed")
            }
        }
    }

    private fun assertRows(connection: Connection, mutation: Mutation, changed: Boolean) {
        val expected = when {
            !changed && mutation == Mutation.INSERT -> emptyList()
            changed && mutation == Mutation.DELETE -> emptyList()
            else -> (1..ROW_COUNT).map { it to if (changed && mutation == Mutation.UPDATE) 1 else 0 }
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT id, value FROM items ORDER BY id").use { result ->
                val actual = buildList { while (result.next()) { add(result.getInt(1) to result.getInt(2)) } }
                assertEquals(expected, actual)
            }
        }
    }

    private fun drain(result: ResultSet) {
        @Suppress("Detekt.UnconditionalJumpStatementInLoop")
        while (result.next()) { continue }
    }

    internal enum class Mutation(val sql: String) {
        INSERT("INSERT INTO items SELECT id, 0 FROM seed"),
        UPDATE("UPDATE items SET value = value + 1"),
        DELETE("DELETE FROM items")
    }

    internal enum class Outcome {
        EXHAUST, CLOSE_EARLY, CALLER_FAILURE, CANCEL, SQL_FAILURE
    }

    private companion object {
        const val ROW_COUNT = 2_000

        @JvmStatic
        fun cases(): List<Arguments> = Mutation.entries.flatMap { mutation ->
            Outcome.entries.flatMap { outcome ->
                listOf(false, true).map { autoCommit -> Arguments.of(mutation, outcome, autoCommit) }
            }
        }
    }
}
