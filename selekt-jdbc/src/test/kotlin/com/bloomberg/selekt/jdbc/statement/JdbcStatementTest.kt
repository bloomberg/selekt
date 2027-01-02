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

import com.bloomberg.selekt.CancellationSignal
import com.bloomberg.selekt.ICursor
import com.bloomberg.selekt.ISQLStatement
import com.bloomberg.selekt.ISQLRawStatement
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.SQLInsertResult
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.connection.testSharedDatabase
import com.bloomberg.selekt.jdbc.result.JdbcResultSet
import com.bloomberg.selekt.jdbc.util.ConnectionURL
import java.sql.ResultSet
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.whenever
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

internal class JdbcStatementTest {
    private lateinit var mockDatabase: SQLDatabase
    private lateinit var mockConnection: JdbcConnection
    private lateinit var mockCursor: ICursor
    private lateinit var statement: JdbcStatement

    @BeforeEach
    fun setUp() {
        mockDatabase = mock<SQLDatabase> {
            whenever(
                it.query(any<String>(), any<Array<Any?>>(), any<CancellationSignal>())
            ) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<Array<Any?>>(1)
                )
            }
            whenever(
                it.queryForwardOnly(any<String>(), any<Array<Any?>>(), any<CancellationSignal>())
            ) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<Array<Any?>>(1)
                )
            }
            whenever(it.queryForwardOnly(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<Array<Any?>>(1)
                )
            }
        }
        mockCursor = mock<ICursor> {
            whenever(it.isForwardOnly) doReturn true
        }
        whenever(mockDatabase.executeInsertWithResult(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
            val rowId = mockDatabase.compileStatement(invocation.getArgument<String>(0), null).use {
                it.executeInsert()
            }
            SQLInsertResult(1, rowId)
        }
        val connectionURL = ConnectionURL.parse("jdbc:sqlite:/tmp/test.db")
        val properties = Properties()
        mockConnection = JdbcConnection(testSharedDatabase(mockDatabase), connectionURL, properties)
        statement = JdbcStatement(mockConnection, mockDatabase)
    }

    @Test
    fun executeQuery() {
        val sql = "SELECT * FROM users"
        whenever(mockDatabase.query(sql, emptyArray())) doReturn mockCursor
        statement.executeQuery(sql).run {
            assertNotNull(this)
            assertTrue(this is JdbcResultSet)
            assertEquals(this, this@JdbcStatementTest.statement.resultSet)
        }
    }

    @Test
    fun schemaAttachmentControlDetection() {
        listOf(
            "ATTACH DATABASE 'other.db' AS other",
            "detach database other",
            " ;\uFEFF/* audit */ -- comment\r\nAtTaCh 'other.db' AS other"
        ).forEach { sql -> assertTrue(sql.isSchemaAttachmentControl(), sql) }
        listOf(
            "-- ATTACH 'other.db' AS other\nSELECT 1",
            "/* DETACH other */ SELECT 1",
            "ATTACHMENT",
            "SELECT 'ATTACH'"
        ).forEach { sql -> assertFalse(sql.isSchemaAttachmentControl(), sql) }
    }

    @Test
    fun executeUpdate() {
        val sql = "INSERT INTO users (name) VALUES ('test')"
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn mockStatement
        assertEquals(1, statement.executeUpdate(sql))
        assertEquals(1, statement.updateCount)
    }

    @Test
    fun insertCountDoesNotExecuteAnAdditionalQuery() {
        val sql = "INSERT INTO users (name) VALUES ('test')"
        val insert = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 42L
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn insert

        assertEquals(1, statement.executeUpdate(sql))

        verify(mockDatabase, never()).compileStatement("SELECT changes()", null)
    }

    @ParameterizedTest
    @ValueSource(longs = [2_147_483_646L, 2_147_483_652L])
    fun scriptCountUsesA64BitCounterBeforeTakingTheDifference(before: Long) {
        val sql = "UPDATE users SET name='updated';"
        val update = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doReturn 1
        }
        val counter = mock<ISQLStatement>()
        whenever(counter.simpleQueryForLong()).thenReturn(before, before + 4L)
        whenever(mockDatabase.compileStatement(sql, null)) doReturn update
        whenever(mockDatabase.prepare(sql)) doReturn mock<ISQLRawStatement>()
        whenever(mockDatabase.compileStatement("SELECT total_changes()", null)) doReturn counter

        assertEquals(4, statement.executeUpdate(sql + sql))
        assertEquals(4, statement.updateCount)
    }

    @Test
    fun scriptCountThrowsInsteadOfNarrowingAnOversizedDifference() {
        val sql = "UPDATE users SET name='updated';"
        val update = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doReturn 1
        }
        val counter = mock<ISQLStatement>()
        val before = Int.MAX_VALUE.toLong() + 5L
        whenever(counter.simpleQueryForLong()).thenReturn(before, before + Int.MAX_VALUE.toLong() + 1L)
        whenever(mockDatabase.compileStatement(sql, null)) doReturn update
        whenever(mockDatabase.prepare(sql)) doReturn mock<ISQLRawStatement>()
        whenever(mockDatabase.compileStatement("SELECT total_changes()", null)) doReturn counter

        assertFailsWith<SQLException> { statement.executeUpdate(sql + sql) }
    }

    @Test
    fun executeUpdateMapsCancellation() {
        val sql = "INSERT INTO users (name) VALUES ('test')"
        val cancelled = mock<ISQLStatement> {
            whenever(it.executeInsert()) doThrow OperationCancelledException("cancelled")
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn cancelled

        assertFailsWith<SQLException> { statement.executeUpdate(sql) }
    }

    @Test
    fun executeUpdateOfReadOnlyStatementDoesNotBeginManualTransaction() {
        val readOnlySql = "SELECT 1"
        val writeSql = "UPDATE users SET name = 'x'"
        val readOnly = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        val write = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doReturn 1
        }
        whenever(mockDatabase.compileStatement(readOnlySql, null)) doReturn readOnly
        whenever(mockDatabase.compileStatement(writeSql, null)) doReturn write
        mockConnection.autoCommit = false

        assertEquals(0, statement.executeUpdate(readOnlySql))
        verify(mockDatabase, never()).beginImmediateTransaction()

        assertEquals(1, statement.executeUpdate(writeSql))
        verify(mockDatabase).beginImmediateTransaction()
    }

    @Test
    fun executeUpdateOfReadOnlyStatementReportsNoChanges() {
        val sql = "PRAGMA user_version"
        val readOnly = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn readOnly

        assertEquals(0, statement.executeUpdate(sql))
        assertEquals(-1L, statement.generatedKeys.let { keys ->
            if (keys.next()) keys.getLong(1) else -1L
        })
    }

    @Test
    fun executeWithQuery() {
        val sql = "SELECT COUNT(*) FROM users"
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn readOnlyStatement
        whenever(mockDatabase.query(sql, emptyArray())) doReturn mockCursor
        assertTrue(statement.execute(sql))
        assertNotNull(statement.resultSet)
        assertEquals(-1, statement.updateCount)
    }

    @Test
    fun executeMapsCancellationBeforeQueryCursorIsCreated() {
        val sql = "SELECT * FROM users"
        val cancelled = OperationCancelledException("cancelled")
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn readOnlyStatement
        lateinit var signal: CancellationSignal
        whenever(
            mockDatabase.queryForwardOnly(eq(sql), eq(emptyArray()), any<CancellationSignal>())
        ) doAnswer {
            signal = it.getArgument(2)
            throw cancelled
        }

        val thrown = assertFailsWith<SQLTimeoutException> { statement.execute(sql) }
        assertSame(cancelled, thrown.cause)
        assertEquals("HYT00", thrown.sqlState)
        assertNull(statement.resultSet)
        statement.cancel()
        assertFalse(signal.isCancelled)
    }

    @Test
    fun executeMapsCancellationDuringStatementCompilation() {
        val cancelled = OperationCancelledException("cancelled")
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doThrow cancelled

        val thrown = assertFailsWith<SQLTimeoutException> { statement.execute("SELECT 1") }
        assertSame(cancelled, thrown.cause)
        assertEquals("HYT00", thrown.sqlState)
        assertNull(statement.resultSet)
    }

    @Test
    fun executeWithUpdate() {
        val sql = "UPDATE users SET name = 'updated'"
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doReturn 3
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn mockStatement
        assertFalse(statement.execute(sql))
        assertNull(statement.resultSet)
        assertEquals(3, statement.updateCount)
    }

    @Test
    fun executeMapsCancellationForWrite() {
        val sql = "UPDATE users SET name = 'updated'"
        val cancelled = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn false
            whenever(it.executeUpdateDelete()) doThrow OperationCancelledException("cancelled")
        }
        whenever(mockDatabase.compileStatement(sql, null)) doReturn cancelled

        assertFailsWith<SQLException> { statement.execute(sql) }
    }

    @Test
    fun executeBatch() {
        statement.apply {
            addBatch("INSERT INTO users (name) VALUES ('user1')")
            addBatch("INSERT INTO users (name) VALUES ('user2')")
        }
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn mockStatement
        statement.executeBatch().run {
            assertEquals(2, size)
            assertEquals(1, this[0])
            assertEquals(1, this[1])
        }
    }

    @Test
    fun clearBatch() {
        assertEquals(0, statement.apply {
            addBatch("INSERT INTO users (name) VALUES ('test')")
            clearBatch()
        }.executeBatch().size)
    }

    @Test
    fun closure(): Unit = statement.run {
        assertFalse(isClosed)
        close()
        assertTrue(isClosed)
        assertFailsWith<SQLException> {
            executeQuery("SELECT 1")
        }
    }

    @Test
    fun maxFieldSize(): Unit = statement.run {
        assertEquals(0, maxFieldSize)
        maxFieldSize = 1000
        assertEquals(1000, maxFieldSize)
        assertFailsWith<SQLException> {
            maxFieldSize = -1
        }
    }

    @Test
    fun maxRows(): Unit = statement.run {
        assertEquals(0, maxRows)
        maxRows = 100
        assertEquals(100, maxRows)
        assertFailsWith<SQLException> {
            maxRows = -1
        }
    }

    @Test
    fun maxRowsLimitsRowsWithoutRewritingSql() {
        val sql = "SELECT * FROM users"
        statement.maxRows = 5
        whenever(mockDatabase.query(eq(sql), any<Array<Any?>>())) doReturn mockCursor
        whenever(mockCursor.moveToNext()) doReturn true
        statement.executeQuery(sql).use { resultSet ->
            repeat(5) {
                assertTrue(resultSet.next())
            }
            assertFalse(resultSet.next())
            assertFalse(resultSet.next())
        }
        verify(mockDatabase).query(eq(sql), eq(emptyArray<Any?>()))
        verify(mockCursor, times(5)).moveToNext()
    }

    @Test
    fun maxRowsDoesNotAppendLimitWhenZero() {
        statement.maxRows = 0
        whenever(mockDatabase.query(eq("SELECT * FROM users"), any<Array<Any?>>()))
            .doReturn(mockCursor)
        statement.executeQuery("SELECT * FROM users")
        verify(mockDatabase).query(eq("SELECT * FROM users"), any<Array<Any?>>())
    }

    @Test
    fun maxRowsDoesNotInterpretOrModifySql() {
        statement.maxRows = 5
        listOf(
            "SELECT 'LIMIT 1' FROM users",
            "SELECT * FROM users -- LIMIT 1",
            "SELECT * FROM users WHERE id IN (SELECT id FROM users LIMIT 1)",
            "SELECT * FROM users LIMIT 10;"
        ).forEach { sql ->
            whenever(mockDatabase.query(eq(sql), any<Array<Any?>>())) doReturn mockCursor
            statement.executeQuery(sql).close()
            verify(mockDatabase).query(eq(sql), eq(emptyArray<Any?>()))
        }
    }

    @Test
    fun readOnlyForwardOnlyQueryStreams() {
        val sql = "SELECT * FROM users"
        val compiledStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        mockConnection.isReadOnly = true
        whenever(mockDatabase.compileStatement(sql, emptyArray())) doReturn compiledStatement
        whenever(
            mockDatabase.queryForwardOnly(eq(sql), eq(emptyArray<Any?>()), any<CancellationSignal>())
        ) doReturn mockCursor
        statement.executeQuery(sql).close()
        verify(mockDatabase).queryForwardOnly(eq(sql), eq(emptyArray<Any?>()), any<CancellationSignal>())
        verify(mockDatabase, never()).query(eq(sql), any<Array<Any?>>(), any<CancellationSignal>())
    }

    @Test
    fun readOnlyForwardOnlyMaxRowsStreamsWithRowLimit() {
        val sql = "SELECT * FROM users"
        val compiledStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        mockConnection.isReadOnly = true
        statement.maxRows = 5
        whenever(mockDatabase.compileStatement(sql, emptyArray())) doReturn compiledStatement
        whenever(
            mockDatabase.queryForwardOnly(eq(sql), eq(emptyArray<Any?>()), any<CancellationSignal>())
        ) doReturn mockCursor
        whenever(mockCursor.moveToNext()) doReturn true
        statement.executeQuery(sql).use { resultSet ->
            repeat(5) {
                assertTrue(resultSet.next())
            }
            assertFalse(resultSet.next())
        }
        verify(mockDatabase).queryForwardOnly(eq(sql), eq(emptyArray<Any?>()), any<CancellationSignal>())
        verify(mockDatabase, never()).queryUpTo(
            eq(sql),
            eq(emptyArray<Any?>()),
            eq(5),
            any<CancellationSignal>()
        )
        verify(mockCursor, times(5)).moveToNext()
    }

    @Test
    fun readOnlyManualTransactionMaxRowsBoundsBufferedExecution() {
        val sql = "SELECT * FROM users"
        val compiledStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        mockConnection.isReadOnly = true
        mockConnection.autoCommit = false
        statement.maxRows = 5
        whenever(mockDatabase.compileStatement(sql, emptyArray())) doReturn compiledStatement
        whenever(
            mockDatabase.queryUpTo(eq(sql), eq(emptyArray<Any?>()), eq(5), any<CancellationSignal>())
        ) doReturn mockCursor

        statement.executeQuery(sql).close()

        verify(mockDatabase).queryUpTo(eq(sql), eq(emptyArray<Any?>()), eq(5), any<CancellationSignal>())
        verify(mockDatabase, never()).queryForwardOnly(
            eq(sql),
            eq(emptyArray<Any?>()),
            any<CancellationSignal>()
        )
    }

    @Test
    fun scrollableMaxRowsUsesBoundedBufferedQuery() {
        val sql = "SELECT * FROM users"
        val scrollable = JdbcStatement(
            mockConnection,
            mockDatabase,
            ResultSet.TYPE_SCROLL_SENSITIVE,
            ResultSet.CONCUR_READ_ONLY
        ).apply { maxRows = 5 }
        whenever(
            mockDatabase.queryUpTo(eq(sql), eq(emptyArray<Any?>()), eq(5), any<CancellationSignal>())
        ) doReturn mockCursor

        scrollable.executeQuery(sql).close()

        verify(mockDatabase).queryUpTo(eq(sql), eq(emptyArray<Any?>()), eq(5), any<CancellationSignal>())
    }

    @Test
    fun escapeProcessing(): Unit = statement.run {
        assertTrue(escapeProcessing)
        setEscapeProcessing(false)
        assertFalse(escapeProcessing)
    }

    @Test
    fun queryTimeout(): Unit = statement.run {
        assertEquals(0, queryTimeout)
        queryTimeout = 30
        assertEquals(30, queryTimeout)
        assertFailsWith<SQLException> {
            queryTimeout = -1
        }
    }

    @Test
    fun fetchDirection(): Unit = statement.run {
        assertEquals(ResultSet.FETCH_FORWARD, fetchDirection)
        fetchDirection = ResultSet.FETCH_FORWARD
        assertEquals(ResultSet.FETCH_FORWARD, fetchDirection)
        assertFailsWith<SQLException> {
            fetchDirection = ResultSet.FETCH_REVERSE
        }
    }

    @Test
    fun fetchSize(): Unit = statement.run {
        assertEquals(0, fetchSize)
        fetchSize = 100
        assertEquals(100, fetchSize)
        assertFailsWith<SQLException> {
            fetchSize = -1
        }
    }

    @Test
    fun resultSetConcurrency() {
        assertEquals(ResultSet.CONCUR_READ_ONLY, statement.resultSetConcurrency)
    }

    @Test
    fun resultSetType() {
        assertEquals(ResultSet.TYPE_FORWARD_ONLY, statement.resultSetType)
    }

    @Test
    fun resultSetHoldability() {
        assertEquals(ResultSet.CLOSE_CURSORS_AT_COMMIT, statement.resultSetHoldability)
    }

    @Test
    fun getConnection() {
        assertEquals(mockConnection, statement.connection)
    }

    @Test
    fun getWarnings() {
        assertNull(statement.warnings)
    }

    @Test
    fun clearWarnings() {
        statement.clearWarnings()
        assertNull(statement.warnings)
    }

    @Test
    fun cancellation() {
        val signal = statement.activateCancellationSignal()
        statement.cancel()
        assertTrue(signal.isCancelled)
        statement.deactivateCancellationSignal()
    }

    @Test
    fun exhaustedResultSetDeactivatesCancellationSignalWithoutClosingResultSet() {
        val sql = "SELECT * FROM users"
        lateinit var signal: CancellationSignal
        whenever(
            mockDatabase.queryForwardOnly(eq(sql), eq(emptyArray()), any<CancellationSignal>())
        ) doAnswer {
            signal = it.getArgument(2)
            mockCursor
        }
        whenever(mockCursor.moveToNext()) doReturn false

        val resultSet = statement.executeQuery(sql)
        assertFalse(resultSet.next())
        assertFalse(resultSet.isClosed)
        statement.cancel()
        assertFalse(signal.isCancelled)
        resultSet.close()
    }

    @Test
    fun failedResultSetDeactivatesCancellationSignal() {
        val sql = "SELECT * FROM users"
        lateinit var signal: CancellationSignal
        whenever(
            mockDatabase.queryForwardOnly(eq(sql), eq(emptyArray()), any<CancellationSignal>())
        ) doAnswer {
            signal = it.getArgument(2)
            mockCursor
        }
        whenever(mockCursor.moveToNext()) doThrow IllegalStateException("step failed")

        val resultSet = statement.executeQuery(sql)
        assertFailsWith<SQLException> { resultSet.next() }
        statement.cancel()
        assertFalse(signal.isCancelled)
        resultSet.close()
    }

    @Test
    fun getMoreResults(): Unit = statement.run {
        assertFalse(getMoreResults())
        assertFalse(getMoreResults(Statement.CLOSE_CURRENT_RESULT))
    }

    @Test
    fun getGeneratedKeys() {
        statement.generatedKeys.run {
            assertNotNull(this)
            assertFalse(next(), "No insert performed, generated keys should have no valid row")
        }
    }

    @Test
    fun getGeneratedKeysAfterInsert() {
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 42L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn mockStatement
        statement.executeUpdate("INSERT INTO users (name) VALUES ('test')")
        statement.generatedKeys.run {
            assertTrue(next())
            assertEquals(42L, getLong(1))
            assertFalse(next())
        }
    }

    @Test
    fun getGeneratedKeysResetAfterNonInsert() {
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 42L
            whenever(it.simpleQueryForLong()) doReturn 1L
            whenever(it.executeUpdateDelete()) doReturn 1
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn mockStatement
        statement.executeUpdate("INSERT INTO users (name) VALUES ('test')")
        statement.executeUpdate("DELETE FROM users WHERE id = 1")
        statement.generatedKeys.run {
            assertFalse(next(), "Generated keys should be empty after non-INSERT")
        }
    }

    @Test
    fun executeUpdateWithGeneratedKeys() {
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn mockStatement
        assertEquals(1, statement.executeUpdate("INSERT INTO users (name) VALUES ('test')", Statement.RETURN_GENERATED_KEYS))
    }

    @Test
    fun executeWithGeneratedKeys() {
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn mockStatement
        assertFalse(statement.execute("INSERT INTO users (name) VALUES ('test')", Statement.RETURN_GENERATED_KEYS))
    }

    @Test
    fun wrapperInterface(): Unit = statement.run {
        assertTrue(isWrapperFor(JdbcStatement::class.java))
        assertFalse(isWrapperFor(String::class.java))
        val unwrapped = unwrap(JdbcStatement::class.java)
        assertSame(this, unwrapped)
        assertFailsWith<SQLException> {
            unwrap(String::class.java)
        }
    }

    @Test
    fun poolable(): Unit = statement.run {
        assertFalse(isPoolable)
        isPoolable = true
        assertTrue(isPoolable)
    }

    @Test
    fun closeOnCompletion(): Unit = statement.run {
        assertFalse(isCloseOnCompletion)
        closeOnCompletion()
        assertTrue(isCloseOnCompletion)
    }

    @Test
    fun closeOnCompletionClosesStatementWhenResultSetCloses() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.closeOnCompletion()
        val resultSet = statement.executeQuery("SELECT * FROM users")
        assertFalse(statement.isClosed)
        resultSet.close()
        assertTrue(statement.isClosed)
        assertNull(statement.resultSet)
        verify(mockCursor).close()
    }

    @Test
    fun closeOnCompletionPreventsReexecutionAfterImplicitResultSetClose() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.closeOnCompletion()
        statement.executeQuery("SELECT * FROM users")
        assertFailsWith<SQLException> {
            statement.executeQuery("SELECT * FROM users")
        }
        assertTrue(statement.isClosed)
        verify(mockCursor).close()
        verify(mockDatabase, times(1)).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun resultSetCloseDoesNotCloseStatementByDefault() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.executeQuery("SELECT * FROM users").close()
        assertFalse(statement.isClosed)
        assertNull(statement.resultSet)
    }

    @Test
    fun closeOnCompletionWaitsForEveryDependentResultSet() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.closeOnCompletion()
        val generatedKeys = statement.generatedKeys
        val queryResult = statement.executeQuery("SELECT * FROM users")
        queryResult.close()
        assertFalse(statement.isClosed)
        generatedKeys.close()
        assertTrue(statement.isClosed)
    }

    @Test
    fun closingDependentResultSetMoreThanOnceIsHarmless() {
        statement.closeOnCompletion()
        val generatedKeys = statement.generatedKeys
        generatedKeys.close()
        generatedKeys.close()
        assertTrue(statement.isClosed)
    }

    @Test
    fun explicitCloseClosesDependentsWithoutCloseOnCompletionRecursion() {
        var cursorClosed = false
        val statefulCursor = mock<ICursor> {
            whenever(it.isClosed()) doAnswer { cursorClosed }
            whenever(it.close()) doAnswer {
                cursorClosed = true
            }
        }
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn statefulCursor
        statement.closeOnCompletion()
        val resultSet = statement.executeQuery("SELECT * FROM users")
        statement.close()
        assertTrue(statement.isClosed)
        assertTrue(resultSet.isClosed)
        verify(statefulCursor).close()
    }

    @Test
    fun invalidOperationsAfterClose(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            executeUpdate("INSERT INTO users (name) VALUES ('test')")
        }
        assertFailsWith<SQLException> {
            execute("SELECT 1")
        }
        assertFailsWith<SQLException> {
            addBatch("INSERT INTO users (name) VALUES ('test')")
        }
        assertFailsWith<SQLException> {
            executeBatch()
        }
    }

    @Test
    fun queryTypeDetection() {
        val queries = listOf(
            "SELECT * FROM users" to true,
            "  select count(*) from users  " to true,
            "WITH cte AS (SELECT * FROM users) SELECT * FROM cte" to true,
            "INSERT INTO users (name) VALUES ('test')" to false,
            "UPDATE users SET name = 'updated'" to false,
            "DELETE FROM users WHERE id = 1" to false,
            "CREATE TABLE test (id INTEGER)" to false,
            "DROP TABLE test" to false
        )
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        val queryMap = queries.toMap()
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doAnswer { invocation ->
            val sql = invocation.getArgument<String>(0)
            mock<ISQLStatement> {
                whenever(it.isReadOnly) doReturn (queryMap[sql] ?: false)
                whenever(it.executeUpdateDelete()) doReturn 1
                whenever(it.executeInsert()) doReturn 1L
                whenever(it.simpleQueryForLong()) doReturn 1L
            }
        }
        queries.forEach { (sql, isQuery) ->
            val result = statement.execute(sql)
            assertEquals(isQuery, result, "SQL: $sql should ${if (isQuery) {
                "produce a result set"
            } else {
                "be an update"
            }}")
        }
    }

    @Test
    fun pragmaQuery() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn readOnlyStatement
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        assertTrue(statement.execute("PRAGMA table_info(users)"))
        assertNotNull(statement.resultSet)
    }

    @Test
    fun explainQuery() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn readOnlyStatement
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        assertTrue(statement.execute("EXPLAIN SELECT * FROM users"))
        assertNotNull(statement.resultSet)
    }

    @Test
    fun executeUpdateOverloads() {
        val sqlStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn sqlStatement
        statement.run {
            assertEquals(1, executeUpdate("INSERT INTO users (name) VALUES ('test')", Statement.NO_GENERATED_KEYS))
            assertEquals(1, executeUpdate("INSERT INTO users (name) VALUES ('test')", intArrayOf(1)))
            assertEquals(1, executeUpdate("INSERT INTO users (name) VALUES ('test')", arrayOf("id")))
        }
    }

    @Test
    fun executeOverloads() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn readOnlyStatement
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.run {
            assertTrue(execute("SELECT * FROM users", Statement.NO_GENERATED_KEYS))
            assertTrue(execute("SELECT * FROM users", intArrayOf(1)))
            assertTrue(execute("SELECT * FROM users", arrayOf("id")))
        }
    }

    @Test
    fun setCursorName() {
        assertFailsWith<SQLException> {
            statement.setCursorName("test")
        }
    }

    @Test
    fun cannotUnwrapToSQLDatabase() {
        assertFailsWith<SQLException> { statement.unwrap(SQLDatabase::class.java) }
    }

    @Test
    fun isNotWrapperForSQLDatabase() {
        assertFalse(statement.isWrapperFor(SQLDatabase::class.java))
    }

    @Test
    fun currentResultSetClearedOnClose() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.run {
            executeQuery("SELECT * FROM users")
            assertNotNull(resultSet)
            close()
            assertNull(resultSet)
        }
    }

    @Test
    fun executeBatchClosesCurrentResultSet() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.executeQuery("SELECT * FROM users")
        assertTrue(statement.executeBatch().isEmpty())
        verify(mockCursor).close()
        assertNull(statement.resultSet)
    }

    @Test
    fun getResultSetAfterUpdate() {
        val sqlStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn sqlStatement
        statement.run {
            executeUpdate("INSERT INTO users (name) VALUES ('test')")
            assertNull(resultSet)
        }
    }

    @Test
    fun getUpdateCountAfterQuery() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doReturn mockCursor
        statement.run {
            executeQuery("SELECT * FROM users")
            assertEquals(-1, updateCount)
        }
    }

    @Test
    fun closeIdempotent(): Unit = statement.run {
        assertFalse(isClosed)
        close()
        assertTrue(isClosed)
        close()
        assertTrue(isClosed)
    }

    @Test
    fun executeQueryException() {
        whenever(mockDatabase.query(any<String>(), any<Array<Any?>>())) doThrow RuntimeException("Database error")
        assertFailsWith<SQLException> {
            statement.executeQuery("SELECT * FROM users")
        }
    }

    @Test
    fun executeUpdateException() {
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doThrow RuntimeException("Database error")
        assertFailsWith<SQLException> {
            statement.executeUpdate("INSERT INTO users (name) VALUES ('test')")
        }
    }

    @Test
    fun executeBatchWithException() {
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doThrow RuntimeException("Database error")
        statement.run {
            addBatch("INSERT INTO users (name) VALUES ('test')")
            assertFailsWith<SQLException> {
                executeBatch()
            }
        }
    }

    @Test
    fun executeBatchMapsCancellation() {
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doThrow
            OperationCancelledException("cancelled")
        statement.addBatch("INSERT INTO users VALUES (1)")

        assertFailsWith<SQLException> { statement.executeBatch() }
    }

    @Test
    fun addBatchWithBlankSql(): Unit = statement.run {
        assertFailsWith<SQLException> {
            addBatch("")
        }
        assertFailsWith<SQLException> {
            addBatch("   ")
        }
    }

    @Test
    fun executeBatchWithSelectStatement() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(mockDatabase.compileStatement(any<String>(), isNull())) doReturn readOnlyStatement
        statement.run {
            addBatch("SELECT * FROM users")
            assertFailsWith<SQLException> {
                executeBatch()
            }
        }
    }

    @Test
    fun executeBatchClearsOnFailure() {
        val sqlStatement = mock<ISQLStatement> {
            whenever(it.executeInsert()) doReturn 1L
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        mockDatabase.apply {
            whenever(compileStatement("INSERT INTO users (name) VALUES ('test')", null)) doReturn sqlStatement
            whenever(compileStatement("INVALID SQL", null)) doThrow SQLException("Syntax error")
        }
        statement.run {
            addBatch("INSERT INTO users (name) VALUES ('test')")
            addBatch("INVALID SQL")
            assertFailsWith<SQLException> {
                executeBatch()
            }
            assertEquals(0, executeBatch().size)
        }
    }

    @Test
    fun setPoolableWhenClosed(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            isPoolable = true
        }
    }

    @Test
    fun setMaxFieldSizeWhenClosed(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            maxFieldSize = 100
        }
    }

    @Test
    fun addBatchWhenClosed(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            addBatch("INSERT INTO users (name) VALUES ('test')")
        }
    }

    @Test
    fun clearBatchWhenClosed(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            clearBatch()
        }
    }

    @Test
    fun closeOnCompletionWhenClosed(): Unit = statement.run {
        close()
        assertFailsWith<SQLException> {
            closeOnCompletion()
        }
    }
}
