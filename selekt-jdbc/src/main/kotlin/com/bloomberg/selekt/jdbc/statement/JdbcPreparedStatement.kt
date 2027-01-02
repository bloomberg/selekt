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
import com.bloomberg.selekt.ChunkedParameterRows
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.ParameterRow
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.jdbc.SelektPreparedStatement
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.result.JdbcResultSet
import com.bloomberg.selekt.jdbc.util.TemporalValues
import com.bloomberg.selekt.jdbc.util.TypeMapping
import com.bloomberg.selekt.jdbc.util.decimalText
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.Reader
import java.math.BigDecimal
import java.net.URL
import java.sql.BatchUpdateException
import java.sql.Blob
import java.sql.Clob
import java.sql.Date
import java.sql.NClob
import java.sql.ParameterMetaData
import java.sql.PreparedStatement
import java.sql.Ref
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.RowId
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLXML
import java.sql.Statement
import java.sql.Time
import java.sql.Timestamp
import java.util.Calendar
import kotlin.concurrent.withLock

private const val INITIAL_BATCH_CHUNK_SIZE = 1024

internal const val MAX_RETAINED_BATCH_RESULT_SIZE = 16_384

private const val MAX_STREAM_LENGTH = 1_000_000_000

private const val READER_BUFFER_SIZE = 8_192

@Suppress("LongParameterList")
internal class PreparedStatementCacheEntry(
    val sql: String,
    resultSetType: Int,
    resultSetConcurrency: Int,
    resultSetHoldability: Int,
    val parameterCount: Int,
    val readOnly: Boolean,
    val returnsRows: Boolean = readOnly
) : JdbcStatementState(resultSetType, resultSetConcurrency, resultSetHoldability) {
    val isWalCheckpoint = sql.isWalCheckpoint()
    val isTransactionControl = sql.isTransactionControl()
    val parameterRow = ParameterRow(parameterCount)
    val batchRows = ChunkedParameterRows(parameterCount, INITIAL_BATCH_CHUNK_SIZE)
    var totalBatchCount = 0
    private var successArray: IntArray? = null
    private var previousSuccessArray: IntArray? = null

    override fun reset() {
        super.reset()
        parameterRow.clear()
        batchRows.clear()
        totalBatchCount = 0
        successArray = successArray?.takeIf { it.size <= MAX_RETAINED_BATCH_RESULT_SIZE }
        previousSuccessArray = previousSuccessArray?.takeIf { it.size <= MAX_RETAINED_BATCH_RESULT_SIZE }
    }

    fun successArray(batchSize: Int): IntArray {
        val current = successArray
        val previous = previousSuccessArray
        val result = when {
            current?.size == batchSize -> current
            previous?.size == batchSize -> previous
            else -> IntArray(batchSize) { Statement.SUCCESS_NO_INFO }
        }
        if (result !== current) {
            previousSuccessArray = current
            successArray = result
        }
        result.fill(Statement.SUCCESS_NO_INFO)
        return result
    }
}

private fun validatedStreamLength(length: Long): Int {
    if (length !in 0L..MAX_STREAM_LENGTH) {
        throw SQLException("Stream length $length is out of range (0, $MAX_STREAM_LENGTH)")
    }
    return length.toInt()
}

private fun validatedStreamLength(length: Int): Int = validatedStreamLength(length.toLong())

private fun Reader.readBounded(
    maxChars: Int
): String = buildString(minOf(maxChars, READER_BUFFER_SIZE)) {
    val buffer = CharArray(capacity())
    var remaining = maxChars
    while (remaining > 0) {
        val toRead = minOf(remaining, buffer.size)
        val read = read(buffer, 0, toRead)
        if (read == -1) {
            break
        }
        appendRange(buffer, 0, read)
        remaining -= read
    }
}

private fun InputStream.readBounded(
    maxBytes: Int
): ByteArray {
    val buffer = ByteArray(READER_BUFFER_SIZE)
    val output = ByteArrayOutputStream(minOf(maxBytes, READER_BUFFER_SIZE))
    var remaining = maxBytes
    while (remaining > 0) {
        val count = read(buffer, 0, minOf(remaining, buffer.size))
        if (count == -1) {
            break
        }
        output.write(buffer, 0, count)
        remaining -= count
    }
    return output.toByteArray()
}

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private fun prepareCacheEntry(
    connection: JdbcConnection,
    database: SQLDatabase,
    sql: String,
    resultSetType: Int,
    resultSetConcurrency: Int,
    resultSetHoldability: Int
): PreparedStatementCacheEntry = try {
    connection.withSession {
        // SQLite's parser supplies result shape (sqlite3_column_count) independently of write status
        // (sqlite3_stmt_readonly), including WITH/RECURSIVE ... INSERT/UPDATE/DELETE ... RETURNING
        // and RETURNING expressions. CTE bodies are queries (SELECT/VALUES); SQLite rejects DML inside them.
        // Result shape is available before execution, even if no rows will match.
        // Text scans serve JDBC connection policies and the simple INSERT/REPLACE generated-key path;
        // they do not decide whether a prepared statement returns rows.
        database.prepare(sql).use { statement ->
            PreparedStatementCacheEntry(
                sql,
                resultSetType,
                resultSetConcurrency,
                resultSetHoldability,
                statement.parameterCount,
                statement.isReadOnly,
                statement.columnCount > 0
            )
        }
    }
} catch (e: Exception) {
    throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
}

/**
 * @since 0.28.0
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal class JdbcPreparedStatement private constructor(
    connection: JdbcConnection,
    database: SQLDatabase,
    cacheEntry: PreparedStatementCacheEntry
) : JdbcStatement(
    connection,
    database,
    cacheEntry.resultSetType,
    cacheEntry.resultSetConcurrency,
    cacheEntry.resultSetHoldability,
    cacheEntry
), PreparedStatement,
    SelektPreparedStatement {
    constructor(
        connection: JdbcConnection,
        database: SQLDatabase,
        sql: String,
        resultSetType: Int = ResultSet.TYPE_FORWARD_ONLY,
        resultSetConcurrency: Int = ResultSet.CONCUR_READ_ONLY,
        resultSetHoldability: Int = ResultSet.CLOSE_CURSORS_AT_COMMIT,
        cachedEntry: PreparedStatementCacheEntry? = null
    ) : this(
        connection,
        database,
        cachedEntry ?: prepareCacheEntry(
            connection,
            database,
            sql,
            resultSetType,
            resultSetConcurrency,
            resultSetHoldability
        )
    )

    internal val cacheEntry: PreparedStatementCacheEntry
        get() = sharedStatementState() as PreparedStatementCacheEntry
    val sql: String get() = cacheEntry.sql
    private val parameterCount: Int get() = cacheEntry.parameterCount
    private val readOnly: Boolean get() = cacheEntry.readOnly
    private val isWalCheckpoint: Boolean get() = cacheEntry.isWalCheckpoint
    private val isTransactionControl: Boolean get() = cacheEntry.isTransactionControl
    private val parameterRow: ParameterRow get() = cacheEntry.parameterRow
    private val batchRows: ChunkedParameterRows get() = cacheEntry.batchRows
    private var totalBatchCount: Int
        get() = cacheEntry.totalBatchCount
        set(value) {
            cacheEntry.totalBatchCount = value
        }

    private fun validateParameterIndex(parameterIndex: Int) {
        checkClosed()
        if (parameterIndex !in 1..parameterCount) {
            throw SQLException("Parameter index $parameterIndex is out of range (1, $parameterCount)")
        }
    }

    private fun rejectSqlArgument(): Nothing {
        checkClosed()
        throw SQLException("SQL must not be supplied to a PreparedStatement")
    }

    override fun executeQuery(sql: String): ResultSet = rejectSqlArgument()

    override fun executeUpdate(sql: String): Int = rejectSqlArgument()

    override fun executeUpdate(sql: String, autoGeneratedKeys: Int): Int = rejectSqlArgument()

    override fun executeUpdate(sql: String, columnIndexes: IntArray): Int = rejectSqlArgument()

    override fun executeUpdate(sql: String, columnNames: Array<out String>): Int = rejectSqlArgument()

    override fun execute(sql: String): Boolean = rejectSqlArgument()

    override fun execute(sql: String, autoGeneratedKeys: Int): Boolean = rejectSqlArgument()

    override fun execute(sql: String, columnIndexes: IntArray): Boolean = rejectSqlArgument()

    override fun execute(sql: String, columnNames: Array<out String>): Boolean = rejectSqlArgument()

    override fun addBatch(sql: String): Unit = rejectSqlArgument()

    override fun executeLargeUpdate(sql: String): Long = rejectSqlArgument()

    override fun executeLargeUpdate(sql: String, autoGeneratedKeys: Int): Long = rejectSqlArgument()

    override fun executeLargeUpdate(sql: String, columnIndexes: IntArray): Long = rejectSqlArgument()

    override fun executeLargeUpdate(sql: String, columnNames: Array<out String>): Long = rejectSqlArgument()

    override fun executeQuery(): ResultSet = operationLock.withLock {
        checkClosed()
        return@withLock runCatching {
            closeCurrentResultSet()
            val signal = activateCancellationSignal()
            runCatching {
                executeRead(signal)
            }.getOrElse {
                deactivateCancellationSignal()
                if (it is OperationCancelledException) {
                    throw SQLExceptionMapper.mapCancellation(it)
                }
                throw it
            }
        }.getOrElse {
            throw SQLExceptionMapper.mapException(it as? SQLException ?: SQLException(it.message, it))
        }
    }

    override fun executeUpdate(): Int = operationLock.withLock {
        checkClosed()
        connection.checkWritable()
        return@withLock try {
            closeCurrentResultSet()
            val signal = activateCancellationSignal()
            try {
                executeWrite(signal)
            } catch (e: OperationCancelledException) {
                throw SQLExceptionMapper.mapCancellation(e)
            } finally {
                deactivateCancellationSignal()
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(SQLException(e.message, e))
        }
    }

    override fun execute(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock try {
            executeInternal()
        } catch (e: OperationCancelledException) {
            throw SQLExceptionMapper.mapCancellation(e)
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(SQLException(e.message, e))
        }
    }

    private fun executeInternal(): Boolean {
        closeCurrentResultSet()
        val signal = activateCancellationSignal()
        var signalHandedOff = false
        try {
            val result = executeWithSignal(signal)
            signalHandedOff = result
            return result
        } finally {
            if (!signalHandedOff) {
                deactivateCancellationSignal()
            }
        }
    }

    private fun executeWithSignal(signal: CancellationSignal): Boolean {
        val returnsRows = cacheEntry.returnsRows || readOnly || isWalCheckpoint
        if (!isTransactionControl && returnsRows) {
            executeRead(signal)
            return true
        }
        connection.checkWritable()
        executeWrite(signal)
        return false
    }

    private fun executeRead(signal: CancellationSignal): ResultSet {
        if (isTransactionControl) {
            throw SQLException("Transaction control does not return a ResultSet")
        }
        if (!readOnly) {
            connection.checkWritable()
            if (!isWalCheckpoint && resultSetType != ResultSet.TYPE_FORWARD_ONLY) {
                throw SQLFeatureNotSupportedException("Write queries require forward-only result sets")
            }
            connection.ensureTransaction(isWalCheckpoint)
        }
        // A writable RETURNING query uses ForwardCursor to retain the primary connection and native statement
        // until exhaustion, close or step failure; the manual transaction remains owned by the JDBC session.
        val cursor = queryWithMaxRows(sql, parameterRow, signal, readOnly, isWalCheckpoint)
        return trackResultSet(
            JdbcResultSet(
                cursor,
                this,
                resultSetType,
                resultSetConcurrency,
                resultSetHoldability
            )
        )
    }

    private fun executeWrite(signal: CancellationSignal): Int {
        return try {
            withCancellation(signal, primary = true) {
                if (!isTransactionControl) {
                    connection.ensureTransaction(isWalCheckpoint)
                }
                executeBoundUpdate().also { cacheEntry.updateCount = it }
            }
        } catch (e: OperationCancelledException) {
            throw SQLExceptionMapper.mapCancellation(e)
        }
    }

    private fun executeBoundUpdate(): Int = if (isTransactionControl) {
        database.checkTransactionBegin(sql)
        database.exec(sql)
        lastGeneratedKey = -1L
        0
    } else if (isInsertSql(sql)) {
        database.executeInsertWithResult(sql, parameterRow).let {
            lastGeneratedKey = it.lastInsertedRowId
            it.changedRowCount
        }
    } else {
        database.executePreparedUpdateDelete(sql, parameterRow).also { _ ->
            lastGeneratedKey = -1L
        }
    }

    override fun close(): Unit = operationLock.withLock {
        if (closeOnce()) {
            cacheEntry.reset()
            connection.returnPreparedStatement(cacheEntry)
        }
    }

    override fun clearParameters(): Unit = operationLock.withLock {
        checkClosed()
        parameterRow.clear()
    }

    override fun addBatch(): Unit = operationLock.withLock {
        checkClosed()
        batchRows.add(parameterRow)
        ++totalBatchCount
    }

    override fun clearBatch(): Unit = operationLock.withLock {
        checkClosed()
        batchRows.clear()
        totalBatchCount = 0
    }

    override fun executeBatch(): IntArray = executeBatchShared().let { updateCounts ->
        if (updateCounts.isEmpty()) {
            updateCounts
        } else {
            updateCounts.copyOf()
        }
    }

    override fun executeBatchShared(): IntArray = operationLock.withLock {
        executeBatchInternal()
    }

    private fun executeBatchInternal(): IntArray {
        checkClosed()
        closeCurrentResultSet()
        if (totalBatchCount == 0) {
            return IntArray(0)
        }
        val signal = activateCancellationSignal()
        try {
            withCancellation(signal, primary = true) {
                checkBatchExecution()
                connection.ensureTransaction(isWalCheckpoint)
                batchRows(sql, batchRows)
            }
            return cacheEntry.successArray(totalBatchCount)
        } catch (e: Exception) {
            val mapped = if (e is OperationCancelledException) {
                SQLExceptionMapper.mapCancellation(e)
            } else {
                SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
            }
            mapped.run {
                throw BatchUpdateException(
                    message ?: "Batch execution failed",
                    sqlState,
                    errorCode,
                    IntArray(totalBatchCount) { Statement.EXECUTE_FAILED },
                    this
                )
            }
        } finally {
            deactivateCancellationSignal()
            clearBatch()
        }
    }

    private fun checkBatchExecution() {
        val unsupported = when {
            isTransactionControl -> "Transaction control is not allowed in batch execution"
            isWalCheckpoint -> "Checkpoints are not allowed in batch execution"
            database.compileStatement(sql).use { it.isReadOnly } -> "Read-only statements are not allowed in batch execution"
            else -> null
        }
        if (unsupported != null) {
            throw SQLException(unsupported)
        }
    }

    override fun setNull(parameterIndex: Int, sqlType: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setNull(parameterIndex - 1)
    }

    override fun setNull(parameterIndex: Int, sqlType: Int, typeName: String?): Unit = operationLock.withLock {
        setNull(parameterIndex, sqlType)
    }

    override fun setBoolean(parameterIndex: Int, x: Boolean): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setInt(parameterIndex - 1, if (x) { 1 } else { 0 })
    }

    override fun setByte(parameterIndex: Int, x: Byte): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setInt(parameterIndex - 1, x.toInt())
    }

    override fun setShort(parameterIndex: Int, x: Short): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setInt(parameterIndex - 1, x.toInt())
    }

    override fun setInt(parameterIndex: Int, x: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setInt(parameterIndex - 1, x)
    }

    override fun setLong(parameterIndex: Int, x: Long): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setLong(parameterIndex - 1, x)
    }

    override fun setFloat(parameterIndex: Int, x: Float): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setDouble(parameterIndex - 1, x.toDouble())
    }

    override fun setDouble(parameterIndex: Int, x: Double): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setDouble(parameterIndex - 1, x)
    }

    override fun setBigDecimal(parameterIndex: Int, x: BigDecimal?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.let(::decimalText))
    }

    override fun setString(parameterIndex: Int, x: String?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x)
    }

    override fun setBytes(parameterIndex: Int, x: ByteArray?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x)
    }

    override fun setDate(parameterIndex: Int, x: Date?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.toString())
    }

    override fun setDate(parameterIndex: Int, x: Date?, cal: Calendar?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, TemporalValues.formatDate(x, cal))
    }

    override fun setTime(parameterIndex: Int, x: Time?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.toString())
    }

    override fun setTime(parameterIndex: Int, x: Time?, cal: Calendar?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, TemporalValues.formatTime(x, cal))
    }

    override fun setTimestamp(parameterIndex: Int, x: Timestamp?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.toString())
    }

    override fun setTimestamp(parameterIndex: Int, x: Timestamp?, cal: Calendar?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, TemporalValues.formatTimestamp(x, cal))
    }

    override fun setObject(parameterIndex: Int, x: Any?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setAny(parameterIndex - 1, TypeMapping.convertToSQLite(x))
    }

    override fun setObject(parameterIndex: Int, x: Any?, targetSqlType: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setAny(parameterIndex - 1, TypeMapping.convertToSQLite(x))
    }

    override fun setObject(
        parameterIndex: Int,
        x: Any?,
        targetSqlType: Int,
        scaleOrLength: Int
    ): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setAny(parameterIndex - 1, TypeMapping.convertToSQLite(x))
    }

    override fun setAsciiStream(parameterIndex: Int, x: InputStream?, length: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(
            parameterIndex - 1,
            x?.readNBytes(validatedStreamLength(length))?.toString(Charsets.US_ASCII)
        )
    }

    override fun setAsciiStream(parameterIndex: Int, x: InputStream?, length: Long): Unit = operationLock.withLock {
        setAsciiStream(parameterIndex, x, validatedStreamLength(length))
    }

    override fun setAsciiStream(parameterIndex: Int, x: InputStream?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.readNBytes(MAX_STREAM_LENGTH)?.toString(Charsets.US_ASCII))
    }

    @Deprecated("Deprecated in Java", ReplaceWith("setCharacterStream(parameterIndex, x, length)"))
    override fun setUnicodeStream(parameterIndex: Int, x: InputStream?, length: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.readNBytes(validatedStreamLength(length))?.toString(Charsets.UTF_16))
    }

    override fun setBinaryStream(parameterIndex: Int, x: InputStream?, length: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.readNBytes(validatedStreamLength(length)))
    }

    override fun setBinaryStream(parameterIndex: Int, x: InputStream?, length: Long): Unit = operationLock.withLock {
        setBinaryStream(parameterIndex, x, validatedStreamLength(length))
    }

    override fun setBinaryStream(parameterIndex: Int, x: InputStream?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, x?.readNBytes(MAX_STREAM_LENGTH))
    }

    override fun setCharacterStream(parameterIndex: Int, reader: Reader?, length: Int): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, reader?.readBounded(validatedStreamLength(length)))
    }

    override fun setCharacterStream(parameterIndex: Int, reader: Reader?, length: Long): Unit = operationLock.withLock {
        setCharacterStream(parameterIndex, reader, validatedStreamLength(length))
    }

    override fun setCharacterStream(parameterIndex: Int, reader: Reader?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        parameterRow.setObject(parameterIndex - 1, reader?.readBounded(MAX_STREAM_LENGTH))
    }

    override fun setRef(parameterIndex: Int, x: Ref?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setBlob(parameterIndex: Int, x: Blob?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (x == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            x.binaryStream.use { setBlob(parameterIndex, it, x.length()) }
        }
    }

    override fun setBlob(parameterIndex: Int, inputStream: InputStream?, length: Long): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (inputStream == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            parameterRow.setObject(parameterIndex - 1, inputStream.readBounded(validatedStreamLength(length)))
        }
    }

    override fun setBlob(parameterIndex: Int, inputStream: InputStream?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (inputStream == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            parameterRow.setObject(parameterIndex - 1, inputStream.readBounded(MAX_STREAM_LENGTH))
        }
    }

    override fun setClob(parameterIndex: Int, x: Clob?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (x == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            val content = x.getSubString(1, validatedStreamLength(x.length()))
            parameterRow.setObject(parameterIndex - 1, content)
        }
    }

    override fun setClob(parameterIndex: Int, reader: Reader?, length: Long): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (reader == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            parameterRow.setObject(parameterIndex - 1, reader.readBounded(validatedStreamLength(length)))
        }
    }

    override fun setClob(parameterIndex: Int, reader: Reader?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        if (reader == null) {
            parameterRow.setNull(parameterIndex - 1)
        } else {
            parameterRow.setObject(parameterIndex - 1, reader.readBounded(MAX_STREAM_LENGTH))
        }
    }

    override fun setArray(parameterIndex: Int, x: java.sql.Array?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setURL(parameterIndex: Int, x: URL?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setRowId(parameterIndex: Int, x: RowId?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNString(parameterIndex: Int, value: String?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNCharacterStream(
        parameterIndex: Int,
        value: Reader?,
        length: Long
    ): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNCharacterStream(parameterIndex: Int, value: Reader?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNClob(parameterIndex: Int, value: NClob?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNClob(parameterIndex: Int, reader: Reader?, length: Long): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setNClob(parameterIndex: Int, reader: Reader?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun setSQLXML(parameterIndex: Int, xmlObject: SQLXML?): Unit = operationLock.withLock {
        validateParameterIndex(parameterIndex)
        throw SQLFeatureNotSupportedException()
    }

    override fun getMetaData(): ResultSetMetaData {
        throw SQLFeatureNotSupportedException("Metadata not available for prepared statements")
    }

    override fun getParameterMetaData(): ParameterMetaData = operationLock.withLock {
        val parameters = arrayOfNulls<Any>(parameterCount)
        parameterRow.materializeTo(parameters)
        return@withLock JdbcParameterMetaData(parameterCount, parameters)
    }
}
