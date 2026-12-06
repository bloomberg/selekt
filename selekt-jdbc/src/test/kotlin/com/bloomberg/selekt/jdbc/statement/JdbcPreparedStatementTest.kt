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
import com.bloomberg.selekt.ISQLRawStatement
import com.bloomberg.selekt.ISQLStatement
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.ParameterRow
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.jdbc.SelektPreparedStatement
import com.bloomberg.selekt.jdbc.isWrapperFor
import com.bloomberg.selekt.jdbc.unwrap
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.connection.testSharedDatabase
import com.bloomberg.selekt.jdbc.lob.JdbcBlob
import com.bloomberg.selekt.jdbc.result.JdbcResultSet
import com.bloomberg.selekt.jdbc.util.ConnectionURL
import java.io.InputStream
import java.io.Reader
import java.math.BigDecimal
import java.net.URI
import java.sql.Clob
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.sql.Date
import java.sql.NClob
import java.sql.PreparedStatement
import java.sql.Ref
import java.sql.ResultSet
import java.sql.RowId
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.SQLXML
import java.sql.Statement
import java.sql.Time
import java.sql.Timestamp
import java.sql.Types
import java.util.Properties
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq

internal class JdbcPreparedStatementTest {
    private lateinit var database: SQLDatabase
    private lateinit var connection: JdbcConnection
    private lateinit var cursor: ICursor
    private lateinit var preparedStatement: JdbcPreparedStatement

    @BeforeEach
    @Suppress("Detekt.LongMethod")
    fun setUp() {
        database = mock<SQLDatabase> {
            whenever(it.prepare(any())) doAnswer { invocation ->
                val statementSql = invocation.getArgument<String>(0)
                val parameterCount = statementSql.count { character -> character == '?' }
                mock<ISQLRawStatement> {
                    whenever(it.parameterCount) doReturn parameterCount
                    whenever(it.isReadOnly) doReturn statementSql.trimStart().startsWith("SELECT", ignoreCase = true)
                }
            }
            whenever(it.queryForwardOnly(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<Array<Any?>>(1)
                )
            }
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
            whenever(
                it.queryForwardOnly(any<String>(), any<ParameterRow>(), any<CancellationSignal>())
            ) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<ParameterRow>(1).materialized()
                )
            }
            whenever(
                it.query(any<String>(), any<ParameterRow>(), any<CancellationSignal>())
            ) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<ParameterRow>(1).materialized()
                )
            }
            whenever(
                it.queryUpTo(any<String>(), any<ParameterRow>(), any<Int>(), any<CancellationSignal>())
            ) doAnswer { invocation ->
                it.query(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<ParameterRow>(1).materialized()
                )
            }
            whenever(it.executePreparedUpdateDelete(any<String>(), any<ParameterRow>())) doAnswer { invocation ->
                it.compileStatement(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<ParameterRow>(1).materialized()
                ).use(ISQLStatement::executeUpdateDelete)
            }
            whenever(it.executePreparedInsert(any<String>(), any<ParameterRow>())) doAnswer { invocation ->
                it.compileStatement(
                    invocation.getArgument<String>(0),
                    invocation.getArgument<ParameterRow>(1).materialized()
                ).use(ISQLStatement::executeInsert)
            }
        }
        cursor = mock<ICursor> {
            whenever(it.isForwardOnly) doReturn true
        }
        val changes = mock<ISQLStatement> {
            whenever(it.simpleQueryForLong()) doReturn 1L
        }
        whenever(database.compileStatement("SELECT changes()", null)) doReturn changes
        val connectionURL = ConnectionURL.parse("jdbc:sqlite:/tmp/test.db")
        val properties = Properties()
        connection = JdbcConnection(testSharedDatabase(database), connectionURL, properties)
        val sql = "SELECT * FROM users WHERE id = ? AND name = ?"
        preparedStatement = JdbcPreparedStatement(connection, database, sql)
    }

    private fun ParameterRow.materialized() = arrayOfNulls<Any>(size).also(::materializeTo)

    private fun updateStatement() = JdbcPreparedStatement(
        connection,
        database,
        "UPDATE users SET name = ? WHERE id = ?"
    )

    @AfterEach
    fun tearDown() {
        preparedStatement.close()
        connection.close()
    }

    @Test
    fun executeQuery() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        val resultSet = preparedStatement.apply {
            setInt(1, 42)
            setString(2, "test")
        }.executeQuery()
        assertTrue(resultSet is JdbcResultSet)
        assertSame(resultSet, preparedStatement.resultSet)
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun readOnlyForwardOnlyQueryStreams() {
        connection.isReadOnly = true
        whenever(
            database.queryForwardOnly(
                eq(preparedStatement.sql),
                any<ParameterRow>(),
                any<CancellationSignal>()
            )
        ) doReturn cursor

        preparedStatement.apply {
            setInt(1, 42)
            setString(2, "test")
        }.executeQuery().close()

        verify(database).queryForwardOnly(
            eq(preparedStatement.sql),
            any<ParameterRow>(),
            any<CancellationSignal>()
        )
        verify(database, never()).query(
            eq(preparedStatement.sql),
            any<Array<Any?>>(),
            any<CancellationSignal>()
        )
    }

    @Test
    fun closeClosesCurrentResultSetBeforePooling() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.executeQuery()
        preparedStatement.close()
        verify(cursor).close()
        assertNull(preparedStatement.resultSet)
        assertTrue(preparedStatement.isClosed)
    }

    @Test
    fun executeQueryClosesPreviousResultSet() {
        var firstCursorClosed = false
        val firstCursor = mock<ICursor> {
            whenever(it.isClosed()) doAnswer { firstCursorClosed }
            whenever(it.close()) doAnswer {
                firstCursorClosed = true
            }
        }
        val secondCursor = mock<ICursor>()
        whenever(database.query(any<String>(), any<Array<Any?>>()))
            .thenReturn(firstCursor, secondCursor)
        val firstResultSet = preparedStatement.executeQuery()
        val secondResultSet = preparedStatement.executeQuery()
        verify(firstCursor).close()
        assertSame(secondResultSet, preparedStatement.resultSet)
        assertTrue(firstResultSet.isClosed)
    }

    @Test
    fun closeOnCompletionClosesAndPoolsPreparedStatement() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.closeOnCompletion()
        preparedStatement.executeQuery().close()
        assertTrue(preparedStatement.isClosed)
        val reopened = connection.prepareStatement(preparedStatement.sql)
        assertNotSame(preparedStatement, reopened)
        assertTrue(preparedStatement.isClosed)
        assertFalse(reopened.isCloseOnCompletion)
        reopened.close()
    }

    @Test
    fun maxRowsLimitsRowsWithoutChangingParametersOrSql() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        whenever(cursor.moveToNext()) doReturn true
        preparedStatement.apply {
            setInt(1, 42)
            setString(2, "test")
            maxRows = 5
        }.executeQuery().use { resultSet ->
            repeat(5) {
                assertTrue(resultSet.next())
            }
            assertFalse(resultSet.next())
        }
        val args = argumentCaptor<Array<Any?>>()
        verify(database).query(
            eq("SELECT * FROM users WHERE id = ? AND name = ?"),
            args.capture()
        )
        assertContentEquals(arrayOf<Any?>(42, "test"), args.firstValue)
        verify(cursor, times(5)).moveToNext()
    }

    @Test
    fun maxRowsDoesNotInterpretLimitInSql() {
        val sql = "SELECT 'LIMIT 1' FROM users WHERE id = ? LIMIT 5"
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, sql).use { statement ->
            statement.setInt(1, 42)
            statement.maxRows = 3
            statement.executeQuery().close()
            val args = argumentCaptor<Array<Any?>>()
            verify(database).query(eq(sql), args.capture())
            assertContentEquals(arrayOf<Any?>(42), args.firstValue)
        }
    }

    @Test
    fun maxRowsDoesNotModifyParameterizedLimit() {
        val sql = "SELECT * FROM users WHERE id = ? LIMIT ?"
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, sql).use { statement ->
            statement.setInt(1, 42)
            statement.setInt(2, 5)
            statement.maxRows = 3
            statement.executeQuery().close()
            val args = argumentCaptor<Array<Any?>>()
            verify(database).query(eq(sql), args.capture())
            assertContentEquals(arrayOf<Any?>(42, 5), args.firstValue)
        }
    }

    @Test
    fun maxRowsDoesNotModifySqlWithTrailingSemicolon() {
        val sql = "SELECT * FROM users WHERE id = ? LIMIT ?;"
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, sql).use { statement ->
            statement.setInt(1, 42)
            statement.setInt(2, 5)
            statement.maxRows = 3
            statement.executeQuery().close()
            val args = argumentCaptor<Array<Any?>>()
            verify(database).query(eq(sql), args.capture())
            assertContentEquals(arrayOf<Any?>(42, 5), args.firstValue)
        }
    }

    @Test
    fun executeUpdate() {
        val mockStatement = mock<ISQLStatement>()
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn mockStatement
        whenever(mockStatement.executeUpdateDelete()) doReturn 2
        updateStatement().use { statement ->
            assertEquals(2, statement.apply {
                setString(1, "updated")
                setInt(2, 42)
            }.executeUpdate())
        }
        verify(database).compileStatement(any<String>(), any<Array<Any?>>())
        verify(mockStatement).executeUpdateDelete()
        verify(mockStatement).close()
    }

    @Test
    fun execute() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn readOnlyStatement
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        assertTrue(preparedStatement.apply {
            setInt(1, 42)
            setString(2, "test")
        }.execute())
        assertNotNull(preparedStatement.resultSet)
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun executeUpdateClosesPreviousResultSet() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.executeQuery()
        val updateStatement = mock<ISQLStatement>()
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn updateStatement
        preparedStatement.executeUpdate()
        verify(cursor).close()
        assertNull(preparedStatement.resultSet)
    }

    @Test
    fun executeBatchClosesPreviousResultSet() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.executeQuery()
        assertTrue(preparedStatement.executeBatch().isEmpty())
        verify(cursor).close()
        assertNull(preparedStatement.resultSet)
    }

    @Test
    fun closeClosesOpenResultSetBeforeCachingPreparation() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.executeQuery()
        preparedStatement.close()
        verify(cursor).close()
        assertTrue(preparedStatement.isClosed)
    }

    @Test
    fun cachedPreparationUsesASeparateStatementHandle() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.executeQuery()
        preparedStatement.close()
        val reused = connection.prepareStatement(preparedStatement.sql)
        verify(cursor).close()
        assertNotSame(preparedStatement, reused)
        assertTrue(preparedStatement.isClosed)
        assertFalse(reused.isClosed)
    }

    @Test
    fun executeWithUpdateStatement() {
        val mockStatement = mock<ISQLStatement>()
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn mockStatement
        whenever(mockStatement.executeUpdateDelete()) doReturn 1
        assertFalse(JdbcPreparedStatement(
            connection,
            database,
            "UPDATE users SET name = ? WHERE id = ?"
        ).apply {
            setString(1, "updated")
            setInt(2, 42)
        }.use(PreparedStatement::execute))
        verify(database).compileStatement(any<String>(), any<Array<Any?>>())
        verify(mockStatement).executeUpdateDelete()
    }

    @Test
    fun executeQueryWithException() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doThrow RuntimeException("Query failed")
        assertFailsWith<SQLException> {
            preparedStatement.apply {
                setInt(1, 42)
                setString(2, "test")
            }.executeQuery()
        }
    }

    @Test
    fun executeMapsCancellationBeforeQueryCursorIsCreated() {
        val cancelled = OperationCancelledException("cancelled")
        lateinit var signal: CancellationSignal
        whenever(
            database.queryForwardOnly(eq(preparedStatement.sql), any<ParameterRow>(), any<CancellationSignal>())
        ) doAnswer {
            signal = it.getArgument(2)
            throw cancelled
        }

        val thrown = assertFailsWith<SQLTimeoutException> { preparedStatement.execute() }
        assertSame(cancelled, thrown.cause)
        assertEquals("HYT00", thrown.sqlState)
        assertNull(preparedStatement.resultSet)
        preparedStatement.cancel()
        assertFalse(signal.isCancelled)
    }

    @Test
    fun executeQueryMapsCancellation() {
        whenever(
            database.queryForwardOnly(any<String>(), any<Array<Any?>>(), any<CancellationSignal>())
        ) doThrow OperationCancelledException("cancelled")

        assertFailsWith<SQLException> { preparedStatement.executeQuery() }
    }

    @Test
    fun executeUpdateWithException() {
        val mockStatement = mock<ISQLStatement>()
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn mockStatement
        whenever(mockStatement.executeUpdateDelete()) doThrow RuntimeException("Update failed")
        assertFailsWith<SQLException> {
            updateStatement().apply {
                setInt(1, 42)
                setString(2, "test")
            }.use(JdbcPreparedStatement::executeUpdate)
        }
        verify(mockStatement).close()
    }

    @Test
    fun executeUpdateMapsCancellation() {
        val cancelled = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doThrow OperationCancelledException("cancelled")
        }
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn cancelled

        assertFailsWith<SQLException> { updateStatement().executeUpdate() }
    }

    @Test
    fun executeWithException() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doThrow RuntimeException("Execute failed")
        assertFailsWith<SQLException> {
            preparedStatement.apply {
                setInt(1, 42)
                setString(2, "test")
            }.execute()
        }
    }

    @Test
    fun parameterBinding() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.run {
            setNull(1, Types.VARCHAR)
            setBoolean(2, true)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun dateTimeParameters() {
        val sql = "SELECT * FROM events WHERE event_date = ? AND event_time = ? AND event_timestamp = ?"
        val statement = JdbcPreparedStatement(connection, database, sql)
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        statement.apply {
            setDate(1, Date.valueOf("2026-02-04"))
            setTime(2, Time.valueOf("10:30:45"))
            setTimestamp(3, Timestamp.valueOf("2026-02-04 10:30:45"))
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setObject() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.apply {
            setObject(1, 42)
            setObject(2, "string")
        }.executeQuery()
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setObjectWithTargetType() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.apply {
            setObject(1, "42", Types.INTEGER)
            setObject(2, 42, Types.VARCHAR)
        }.executeQuery()
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun clearParameters(): Unit = preparedStatement.run {
        setInt(1, 42)
        setString(2, "test")
        clearParameters()
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        setInt(1, 100)
        executeQuery()
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun preparedStatementReuse() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.apply {
            setInt(1, 42)
            setString(2, "first")
        }.executeQuery()
        preparedStatement.apply {
            setInt(1, 100)
            setString(2, "second")
        }.executeQuery()
        preparedStatement.apply {
            clearParameters()
            setInt(1, 200)
            setString(2, "third")
        }.executeQuery()
        verify(database, times(3)).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun getParameterMetaData() {
        assertNotNull(preparedStatement.parameterMetaData)
    }

    @Test
    fun getMetaData() {
        assertFailsWith<SQLException> {
            preparedStatement.metaData
        }
    }

    @Test
    fun executeBatch() {
        val batchSql = "UPDATE users SET name = ? WHERE id = ?"
        val batchStatement = JdbcPreparedStatement(connection, database, batchSql).apply {
            setString(1, "first")
            setInt(2, 1)
            addBatch()
            setString(1, "second")
            setInt(2, 2)
            addBatch()
        }
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doAnswer { invocation ->
            invocation.getArgument<Iterable<ParameterRow>>(1).count()
        }
        batchStatement.executeBatch().run {
            assertEquals(2, size)
            assertEquals(-2, first())
            assertEquals(-2, this[1])
        }
        verify(database).batchRows(any<String>(), any<Iterable<ParameterRow>>())
    }

    @Test
    fun executeBatchReturnsCallerOwnedUpdateCounts() {
        val batchStatement = updateStatement()
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 1

        fun runBatch(): IntArray = batchStatement.run {
            repeat(3) {
                setInt(2, it)
                addBatch()
            }
            this.executeBatch()
        }

        val first = runBatch()
        first[0] = Statement.EXECUTE_FAILED
        val second = runBatch()

        assertNotSame(first, second)
        assertContentEquals(intArrayOf(Statement.EXECUTE_FAILED, -2, -2), first)
        assertContentEquals(intArrayOf(-2, -2, -2), second)
    }

    @Test
    fun executeBatchSharedCachesAndRestoresDriverOwnedUpdateCounts() {
        val batchStatement = updateStatement()
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 1

        fun executeBatchShared(batchSize: Int) = batchStatement.run {
            repeat(batchSize) {
                setInt(2, it)
                addBatch()
            }
            this.executeBatchShared()
        }

        val fullBatch = executeBatchShared(3)
        fullBatch[0] = Statement.EXECUTE_FAILED
        assertSame(fullBatch, executeBatchShared(3))
        assertContentEquals(intArrayOf(-2, -2, -2), fullBatch)

        val firstTail = executeBatchShared(2)
        assertSame(fullBatch, executeBatchShared(3))
        assertSame(fullBatch, executeBatchShared(3))

        val secondTail = executeBatchShared(1)
        assertSame(fullBatch, executeBatchShared(3))

        assertTrue(firstTail !== secondTail)
        assertContentEquals(intArrayOf(-2, -2, -2), fullBatch)
    }

    @Test
    fun unwrapSelektPreparedStatement() {
        assertTrue(preparedStatement.isWrapperFor<SelektPreparedStatement>())
        assertSame(preparedStatement, preparedStatement.unwrap<SelektPreparedStatement>())
    }

    @Test
    fun executeBatchWithChunkExpansion() {
        val batchSql = "UPDATE users SET value = ? WHERE id = ?"
        val batchStatement = JdbcPreparedStatement(connection, database, batchSql).apply {
            repeat(150) { i ->
                setInt(1, i)
                setInt(2, i)
                addBatch()
            }
        }
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doAnswer { invocation ->
            invocation.getArgument<Iterable<ParameterRow>>(1).count()
        }
        val updateCounts = batchStatement.executeBatch()
        assertEquals(150, updateCounts.size)
        verify(database).batchRows(any<String>(), any<Iterable<ParameterRow>>())
    }

    @Test
    fun invalidParameterIndex() {
        assertFailsWith<SQLException> {
            preparedStatement.setInt(0, 42)
        }
        assertFailsWith<SQLException> {
            preparedStatement.setString(-1, "test")
        }
    }

    @Test
    fun executeWithoutParameters() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn readOnlyStatement
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        assertTrue(JdbcPreparedStatement(connection, database, "SELECT COUNT(*) FROM users").execute())
    }

    @Test
    fun unsupportedMethods(): Unit = preparedStatement.run {
        assertFailsWith<SQLException> {
            setRef(1, mock<Ref>())
        }
        assertFailsWith<SQLException> {
            setArray(1, mock<java.sql.Array>())
        }
        assertFailsWith<SQLException> {
            setURL(1, URI.create("http://example.com").toURL())
        }
        assertFailsWith<SQLException> {
            setRowId(1, mock<RowId>())
        }
        assertFailsWith<SQLException> {
            setNString(1, "test")
        }
        assertFailsWith<SQLException> {
            setNCharacterStream(1, mock<Reader>())
        }
        assertFailsWith<SQLException> {
            setNClob(1, mock<NClob>())
        }
        assertFailsWith<SQLException> {
            setSQLXML(1, mock<SQLXML>())
        }
    }

    @Test
    fun sqlBearingStatementMethodsAreRejected(): Unit = preparedStatement.run {
        val replacementSql = "SELECT 1"
        val columnIndexes = intArrayOf(1)
        val columnNames = arrayOf("id")

        assertFailsWith<SQLException> { executeQuery(replacementSql) }
        assertFailsWith<SQLException> { executeUpdate(replacementSql) }
        assertFailsWith<SQLException> { executeUpdate(replacementSql, Statement.RETURN_GENERATED_KEYS) }
        assertFailsWith<SQLException> { executeUpdate(replacementSql, columnIndexes) }
        assertFailsWith<SQLException> { executeUpdate(replacementSql, columnNames) }
        assertFailsWith<SQLException> { execute(replacementSql) }
        assertFailsWith<SQLException> { execute(replacementSql, Statement.RETURN_GENERATED_KEYS) }
        assertFailsWith<SQLException> { execute(replacementSql, columnIndexes) }
        assertFailsWith<SQLException> { execute(replacementSql, columnNames) }
        assertFailsWith<SQLException> { addBatch(replacementSql) }
        assertFailsWith<SQLException> { executeLargeUpdate(replacementSql) }
        assertFailsWith<SQLException> { executeLargeUpdate(replacementSql, Statement.RETURN_GENERATED_KEYS) }
        assertFailsWith<SQLException> { executeLargeUpdate(replacementSql, columnIndexes) }
        assertFailsWith<SQLException> { executeLargeUpdate(replacementSql, columnNames) }
    }

    @Test
    fun closure(): Unit = preparedStatement.run {
        assertFalse(isClosed)
        close()
        assertTrue(isClosed)
    }

    @Test
    fun operationsAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            executeQuery()
        }
        assertFailsWith<SQLException> {
            setInt(1, 42)
        }
    }

    @Test
    fun wrapperInterface(): Unit = preparedStatement.run {
        assertTrue(isWrapperFor(JdbcPreparedStatement::class.java))
        assertFalse(isWrapperFor(String::class.java))
        assertEquals(preparedStatement, unwrap(JdbcPreparedStatement::class.java))
        assertFailsWith<SQLException> {
            preparedStatement.unwrap(String::class.java)
        }
    }

    @Test
    fun getSql() {
        assertEquals("SELECT * FROM users WHERE id = ? AND name = ?", preparedStatement.sql)
    }

    @Test
    fun parameterIndexValidation() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.apply {
            setInt(1, 42)
            setString(2, "test")
        }.executeQuery()
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun repeatExecute() {
        val mockStatement = mock<ISQLStatement> {
            whenever(it.executeUpdateDelete()) doReturn 1
        }
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn mockStatement
        val statement = updateStatement()
        val resultOne = statement.apply {
            setString(1, "first")
            setInt(2, 1)
        }.executeUpdate()
        val resultTwo = statement.apply {
            setString(1, "second")
            setInt(2, 2)
        }.executeUpdate()
        statement.close()
        assertEquals(1, resultOne)
        assertEquals(1, resultTwo)
        verify(database, times(2)).compileStatement(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setAllBasicTypes() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE a=? AND b=? AND c=? AND d=? AND e=? AND f=?"
        ).run {
            setBoolean(1, true)
            setByte(2, 42.toByte())
            setShort(3, 100.toShort())
            setLong(4, 1000L)
            setFloat(5, 1.5f)
            setDouble(6, 2.5)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setBinaryData() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE data=?"
        ).run {
            setBytes(1, byteArrayOf(1, 2, 3, 4))
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setStreams() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE a=? AND b=?"
        ).run {
            "test".byteInputStream().use { asciiStream ->
                byteArrayOf(1, 2, 3).inputStream().use { binaryStream ->
                    setAsciiStream(1, asciiStream)
                    setBinaryStream(2, binaryStream)
                }
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setCharacterStream() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE text=?"
        ).run {
            "test data".reader().use {
                setCharacterStream(1, it)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClob() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE clob_data=?"
        ).run {
            setClob(1, mock<Clob> {
                whenever(it.getSubString(any(), any())) doReturn "clob data"
                whenever(it.length()) doReturn 9L
            })
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setObjectWithScaleAndTargetType() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE value=?"
        ).run {
            setObject(1, 123.456, Types.DECIMAL, 2)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun addBatchWithoutParameters() {
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 2
        val results = JdbcPreparedStatement(
            connection,
            database,
            "UPDATE test SET value=? WHERE id=?"
        ).run {
            setInt(1, 100)
            setInt(2, 1)
            addBatch()
            setInt(1, 200)
            setInt(2, 2)
            addBatch()
            executeBatch()
        }
        assertEquals(2, results.size)
        verify(database).batchRows(any<String>(), any<Iterable<ParameterRow>>())
    }

    @Test
    fun clearBatch() {
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 0
        val results = JdbcPreparedStatement(
            connection,
            database,
            "UPDATE test SET value=? WHERE id=?"
        ).run {
            setInt(1, 100)
            setInt(2, 1)
            addBatch()
            clearBatch()
            executeBatch()
        }
        assertEquals(0, results.size)
    }

    @Test
    fun addBatchAfterClearBatchWritesFreshParameters() {
        val capturedInts = mutableListOf<Int>()
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doAnswer { invocation ->
            invocation.getArgument<Iterable<ParameterRow>>(1).forEach {
                capturedInts.add(it.ints[0])
            }
            capturedInts.size
        }
        JdbcPreparedStatement(connection, database, "INSERT INTO t VALUES(?)").run {
            setInt(1, 111)
            addBatch()
            clearBatch()
            setInt(1, 222)
            addBatch()
            executeBatch()
        }
        assertEquals(1, capturedInts.size)
        assertEquals(222, capturedInts[0])
    }

    @Test
    fun setNullWithTypeName() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE value=?"
        ).run {
            setNull(1, Types.VARCHAR, "VARCHAR")
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun executeWithUnsetParameters() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(database.compileStatement(any<String>(), any<Array<Any?>>())) doReturn readOnlyStatement
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE a=? AND b=?"
        ).run {
            setInt(1, 42)
            execute()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setAsciiStreamWithLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "test".byteInputStream().use {
                setAsciiStream(1, it, 4)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setAsciiStreamWithLongLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "test".byteInputStream().use {
                setAsciiStream(1, it, 4L)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setBinaryStreamWithLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE data=?").run {
            byteArrayOf(1, 2, 3, 4).inputStream().use {
                setBinaryStream(1, it, 4)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setBinaryStreamWithLongLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE data=?").run {
            byteArrayOf(1, 2, 3, 4).inputStream().use {
                setBinaryStream(1, it, 4L)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setUnicodeStream() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "test".byteInputStream().use {
                @Suppress("DEPRECATION")
                setUnicodeStream(1, it, 4)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setCharacterStreamWithLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "test data".reader().use {
                setCharacterStream(1, it, 9)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setCharacterStreamWithLongLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "test data".reader().use {
                setCharacterStream(1, it, 9L)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setDateWithCalendar() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE date=?").run {
            setDate(1, Date.valueOf("2026-02-04"), null)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setTimeWithCalendar() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE time=?").run {
            setTime(1, Time.valueOf("10:30:45"), null)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setTimestampWithCalendar() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE ts=?").run {
            setTimestamp(1, Timestamp.valueOf("2026-02-04 10:30:45"), null)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobWithReader() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            "clob content".reader().use {
                setClob(1, it)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobWithReaderAndLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            "clob content".reader().use {
                setClob(1, it, 12L)
            }
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobNull() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            setClob(1, null as Clob?)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobReaderNull() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            setClob(1, null as Reader?)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobReaderWithLengthNull() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            setClob(1, null as Reader?, 0L)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setClobWithReaderAndLengthReadsCorrectContent() {
        val captured = mutableListOf<Array<Any?>>()
        whenever(database.query(any<String>(), any<Array<Any?>>())) doAnswer {
            captured.add(it.getArgument<Array<Any?>>(1))
            cursor
        }
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            "hello world!".reader().use {
                setClob(1, it, 12L)
            }
            executeQuery()
        }
        assertEquals("hello world!", captured.first()[0])
    }

    @Test
    fun setClobWithReaderShorterThanLength() {
        val captured = mutableListOf<Array<Any?>>()
        whenever(database.query(any<String>(), any<Array<Any?>>())) doAnswer {
            captured.add(it.getArgument<Array<Any?>>(1))
            cursor
        }
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE clob=?").run {
            "short".reader().use {
                setClob(1, it, 100L)
            }
            executeQuery()
        }
        assertEquals("short", captured.first()[0])
    }

    @Test
    fun setBigDecimal() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE amount=?").run {
            setBigDecimal(1, BigDecimal("123.45"))
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setBigDecimalNull() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE amount=?").run {
            setBigDecimal(1, null)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setNullValues() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE a=? AND b=? AND c=? AND d=? AND e=?"
        ).run {
            setString(1, null)
            setBytes(2, null)
            setDate(3, null)
            setTime(4, null)
            setTimestamp(5, null)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun setNullStreams() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE a=? AND b=? AND c=?"
        ).run {
            setAsciiStream(1, null as InputStream?)
            setBinaryStream(2, null as InputStream?)
            setCharacterStream(3, null as Reader?)
            executeQuery()
        }
        verify(database).query(any<String>(), any<Array<Any?>>())
    }

    @Test
    fun executeBatchWithSelectStatement() {
        val readOnlyStatement = mock<ISQLStatement> {
            whenever(it.isReadOnly) doReturn true
        }
        whenever(database.compileStatement(any<String>(), isNull())) doReturn readOnlyStatement
        JdbcPreparedStatement(
            connection,
            database,
            "SELECT * FROM test WHERE id=?"
        ).run {
            setInt(1, 1)
            addBatch()
            assertFailsWith<SQLException> {
                executeBatch()
            }
        }
    }

    @Test
    fun executeBatchWithException() {
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doThrow SQLException("Batch failed")
        JdbcPreparedStatement(connection, database, "UPDATE test SET value=? WHERE id=?").run {
            setInt(1, 100)
            setInt(2, 1)
            addBatch()
            assertFailsWith<SQLException> {
                executeBatch()
            }
        }
    }

    @Test
    fun executeBatchMapsCancellation() {
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doThrow
            OperationCancelledException("cancelled")
        JdbcPreparedStatement(connection, database, "UPDATE test SET value=?").run {
            setInt(1, 1)
            addBatch()
            assertFailsWith<SQLException> { executeBatch() }
        }
    }

    @Test
    fun largeBatch() {
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 50
        val results = JdbcPreparedStatement(
            connection,
            database,
            "UPDATE test SET value=? WHERE id=?",
            ResultSet.TYPE_FORWARD_ONLY,
            ResultSet.CONCUR_READ_ONLY,
            ResultSet.CLOSE_CURSORS_AT_COMMIT
        ).run {
            for (i in 1..50) {
                setInt(1, i * 10)
                setInt(2, i)
                addBatch()
            }
            executeBatch()
        }
        assertEquals(50, results.size)
        verify(database).batchRows(any<String>(), any<Iterable<ParameterRow>>())
    }

    @Test
    fun setBlobWithNullValue(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        setBlob(1, null as java.sql.Blob?)
        clearParameters()
    }

    @Test
    fun setBlobWithBlobObject(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        val blob = JdbcBlob(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        setBlob(1, blob)
        clearParameters()
    }

    @Test
    fun setBlobWithInputStream(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        setBlob(1, "data".byteInputStream(), 4L)
        clearParameters()
    }

    @Test
    fun setBlobWithInputStreamNoLength(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        setBlob(1, "data".byteInputStream())
        clearParameters()
    }

    @Test
    fun setBlobWithInputStreamLengthOutOfRange(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        assertFailsWith<SQLException> {
            setBlob(1, "data".byteInputStream(), 1_000_000_001L)
        }
    }

    @Test
    fun setBlobWithNullInputStream(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        setBlob(1, null as java.io.InputStream?, 0L)
        clearParameters()
    }

    @Test
    fun setBlobWithNullInputStreamAndNoLength(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE blob=?"
    ).run {
        setBlob(1, null as java.io.InputStream?)
        clearParameters()
    }

    @Test
    fun unsupportedNCharacterStreamWithLength(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE text=?"
    ).run {
        assertFailsWith<SQLException> {
            setNCharacterStream(1, "data".reader(), 4L)
        }
    }

    @Test
    fun unsupportedNClobMethods(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE clob=?"
    ).run {
        assertFailsWith<SQLException> {
            setNClob(1, "data".reader(), 4L)
        }
        assertFailsWith<SQLException> {
            setNClob(1, "data".reader())
        }
    }

    @Test
    fun parameterIndexOutOfRange(): Unit = JdbcPreparedStatement(
        connection,
        database,
        "SELECT * FROM test WHERE id=?"
    ).run {
        assertFailsWith<SQLException> {
            setInt(3, 42)
        }
        assertFailsWith<SQLException> {
            setString(0, "test")
        }
    }

    @Test
    fun clearParametersAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            clearParameters()
        }
    }

    @Test
    fun addBatchAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            addBatch()
        }
    }

    @Test
    fun clearBatchAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            clearBatch()
        }
    }

    @Test
    fun executeBatchAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            executeBatch()
        }
    }

    @Test
    fun executeUpdateAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            executeUpdate()
        }
    }

    @Test
    fun executeAfterClose(): Unit = preparedStatement.run {
        close()
        assertFailsWith<SQLException> {
            execute()
        }
    }

    @Test
    fun setAsciiStreamHonoursLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
            val args = invocation.getArgument<Array<Any?>>(1)
            assertEquals("hello", args[0])
            cursor
        }
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "hello world".byteInputStream().use {
                setAsciiStream(1, it, 5)
            }
            executeQuery()
        }
    }

    @Test
    fun setBinaryStreamHonoursLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
            val args = invocation.getArgument<Array<Any?>>(1)
            assertTrue(byteArrayOf(1, 2, 3).contentEquals(args[0] as ByteArray))
            cursor
        }
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE data=?").run {
            byteArrayOf(1, 2, 3, 4, 5, 6).inputStream().use {
                setBinaryStream(1, it, 3)
            }
            executeQuery()
        }
    }

    @Test
    fun setCharacterStreamHonoursLength() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doAnswer { invocation ->
            val args = invocation.getArgument<Array<Any?>>(1)
            assertEquals("hello", args[0])
            cursor
        }
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            "hello world".reader().use {
                setCharacterStream(1, it, 5)
            }
            executeQuery()
        }
    }

    @Test
    fun setAsciiStreamNegativeLengthThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            assertFailsWith<SQLException> {
                setAsciiStream(1, "test".byteInputStream(), -1)
            }
        }
    }

    @Test
    fun setBinaryStreamNegativeLengthThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE data=?").run {
            assertFailsWith<SQLException> {
                setBinaryStream(1, byteArrayOf(1).inputStream(), -1)
            }
        }
    }

    @Test
    fun setCharacterStreamNegativeLengthThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            assertFailsWith<SQLException> {
                setCharacterStream(1, "test".reader(), -1)
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun intStreamLengthsAtMaximumAreAccepted() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE value=?").run {
            listOf(999_999_999, 1_000_000_000).forEach { length ->
                setAsciiStream(1, byteArrayOf().inputStream(), length)
                setUnicodeStream(1, byteArrayOf().inputStream(), length)
                setBinaryStream(1, byteArrayOf().inputStream(), length)
                setCharacterStream(1, "".reader(), length)
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun intStreamLengthsAboveMaximumThrowSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE value=?").run {
            listOf(1_000_000_001, Int.MAX_VALUE).forEach { length ->
                assertFailsWith<SQLException> {
                    setAsciiStream(1, "test".byteInputStream(), length)
                }
                assertFailsWith<SQLException> {
                    setUnicodeStream(1, "test".byteInputStream(), length)
                }
                assertFailsWith<SQLException> {
                    setBinaryStream(1, byteArrayOf(1).inputStream(), length)
                }
                assertFailsWith<SQLException> {
                    setCharacterStream(1, "test".reader(), length)
                }
            }
        }
    }

    @Test
    fun setAsciiStreamLongOverflowThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            assertFailsWith<SQLException> {
                setAsciiStream(1, "test".byteInputStream(), Long.MAX_VALUE)
            }
        }
    }

    @Test
    fun setBinaryStreamLongOverflowThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE data=?").run {
            assertFailsWith<SQLException> {
                setBinaryStream(1, byteArrayOf(1).inputStream(), Long.MAX_VALUE)
            }
        }
    }

    @Test
    fun setCharacterStreamLongOverflowThrowsSQLException() {
        JdbcPreparedStatement(connection, database, "SELECT * FROM test WHERE text=?").run {
            assertFailsWith<SQLException> {
                setCharacterStream(1, "test".reader(), Long.MAX_VALUE)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> readField(target: Any, name: String): T? = target.javaClass
        .getDeclaredField(name)
        .apply { isAccessible = true }
        .get(target) as T?

    @Test
    fun clearParametersScrubsParameterRowWithoutMaterializedScratchArray() {
        whenever(database.query(any<String>(), any<Array<Any?>>())) doReturn cursor
        preparedStatement.setInt(1, 42)
        preparedStatement.setString(2, "sensitive-parameter-value")
        preparedStatement.executeQuery()
        preparedStatement.clearParameters()
        val entry = preparedStatement.cacheEntry
        val row = entry.parameterRow
        assertTrue(row.tags.all { it == 0.toByte() })
        assertTrue(row.ints.all { it == 0 })
        assertTrue(row.objects.all { it == null })
        assertFailsWith<NoSuchFieldException> {
            preparedStatement.javaClass.getDeclaredField("materializedArgs")
        }
    }

    @Test
    fun returningToPoolScrubsParametersAndRetainsBoundedBatchResultArrays() {
        val statement = updateStatement()
        whenever(database.compileStatement(any<String>(), isNull())) doReturn mock<ISQLStatement>()
        whenever(database.batchRows(any<String>(), any<Iterable<ParameterRow>>())) doReturn 1
        val updateCounts = statement.run {
            setString(1, "batched-sensitive-value")
            setInt(2, 1)
            addBatch()
            executeBatchShared()
        }
        val entry = statement.cacheEntry
        val batchRowsBeforeClose = entry.batchRows
        val batchChunkBeforeClose = assertNotNull(readField<Any>(batchRowsBeforeClose, "firstChunk"))
        val alternateUpdateCounts = entry.successArray(2)
        assertSame(alternateUpdateCounts, readField<IntArray>(entry, "successArray"))
        assertSame(updateCounts, readField<IntArray>(entry, "previousSuccessArray"))
        statement.apply {
            setString(1, "pending-sensitive-value")
            close()
        }

        val parameterRow = entry.parameterRow
        assertTrue(parameterRow.tags.all { it == 0.toByte() })
        assertTrue(parameterRow.objects.all { it == null })
        val batchRows = entry.batchRows
        assertEquals(0, batchRows.size)
        assertSame(batchRowsBeforeClose, batchRows)
        assertSame(batchChunkBeforeClose, readField<Any>(batchRows, "firstChunk"))
        assertSame(alternateUpdateCounts, readField<IntArray>(entry, "successArray"))
        assertSame(updateCounts, readField<IntArray>(entry, "previousSuccessArray"))
        assertContentEquals(intArrayOf(-2), updateCounts)

        val reused = connection.prepareStatement(statement.sql) as JdbcPreparedStatement
        assertSame(entry, reused.cacheEntry)
        assertSame(updateCounts, reused.cacheEntry.successArray(1))
        reused.close()
    }

    @Test
    fun returningToPoolReleasesOnlyOversizedBatchResultArrays() {
        val statement = updateStatement()
        val entry = statement.cacheEntry
        val retained = entry.successArray(1)
        val oversized = entry.successArray(MAX_RETAINED_BATCH_RESULT_SIZE + 1)
        assertSame(oversized, readField<IntArray>(entry, "successArray"))
        assertSame(retained, readField<IntArray>(entry, "previousSuccessArray"))

        statement.close()

        assertNull(readField<IntArray>(entry, "successArray"))
        assertSame(retained, readField<IntArray>(entry, "previousSuccessArray"))
    }
}
