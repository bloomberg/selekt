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
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.ParameterRow
import com.bloomberg.selekt.SQL_ERROR
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.result.GeneratedKeysResultSet
import com.bloomberg.selekt.jdbc.result.JdbcResultSet
import com.bloomberg.selekt.jdbc.result.RowLimitedCursor
import java.sql.BatchUpdateException
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLWarning
import java.sql.Statement
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock

private val emptyIntArray = IntArray(0)

internal fun isInsertSql(sql: String): Boolean = sql.trimStart().run {
    startsWith("INSERT", ignoreCase = true) || startsWith("REPLACE", ignoreCase = true)
}

private fun String.leadingTokenIndex(startIndex: Int = 0, skipEmptyStatements: Boolean = true): Int {
    var index = startIndex
    while (index < length) {
        index = when {
            this[index] in " \t\n\r\u000C" -> indexAfterWhitespace(index + 1)
            this[index] == '\uFEFF' -> index + 1
            skipEmptyStatements && this[index] == ';' -> index + 1
            startsWith("--", index) -> indexAfterLineComment(index + 2)
            startsWith("/*", index) -> indexAfterBlockComment(index + 2)
            else -> return index
        }
    }
    return index
}

private fun String.indexAfterWhitespace(startIndex: Int): Int {
    var index = startIndex
    while (index < length && (this[index] == ' ' || this[index] in '\t'..'\r')) {
        ++index
    }
    return index
}

private fun String.indexAfterLineComment(startIndex: Int): Int {
    var index = startIndex
    while (index < length && this[index] != '\n') {
        ++index
    }
    return if (index < length) { index + 1 } else { index }
}

private fun String.indexAfterBlockComment(startIndex: Int): Int {
    val end = indexOf("*/", startIndex)
    return if (end < 0) { length } else { end + 2 }
}

private fun String.tokenEqualsAt(index: Int, token: String): Boolean {
    val end = index + token.length
    return end <= length && regionMatches(index, token, 0, token.length, ignoreCase = true) &&
        (end == length || !this[end].isSqliteIdentifierCharacter())
}

// SQLite accepts non-ASCII UTF-8 bytes in identifiers, including an embedded byte-order mark.
private fun Char.isSqliteIdentifierCharacter(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this in "_$" || this >= '\u0080'

internal fun String.isTransactionControl(): Boolean {
    val index = leadingTokenIndex()
    if (index == length) {
        return false
    }
    return when (this[index].uppercaseChar()) {
        'B' -> tokenEqualsAt(index, "BEGIN")
        'C' -> tokenEqualsAt(index, "COMMIT")
        'E' -> tokenEqualsAt(index, "END")
        'R' -> tokenEqualsAt(index, "ROLLBACK") || tokenEqualsAt(index, "RELEASE")
        'S' -> tokenEqualsAt(index, "SAVEPOINT")
        else -> false
    }
}

internal fun SQLDatabase.checkTransactionBegin(sql: String) {
    // The core transaction API nests with savepoints; SQL BEGIN must retain SQLite's rejection of nesting.
    if (sql.tokenEqualsAt(sql.leadingTokenIndex(), "BEGIN") && inTransaction) {
        throw SQLException("cannot start a transaction within a transaction", "25000")
    }
}

internal fun String.isSchemaAttachmentControl(): Boolean {
    val index = leadingTokenIndex()
    return tokenEqualsAt(index, "ATTACH") || tokenEqualsAt(index, "DETACH")
}

/** Classifies the first statement only; SQLite validates the complete PRAGMA syntax when preparing it. */
internal fun String.isWalCheckpoint(): Boolean {
    val first = leadingTokenIndex()
    if (!tokenEqualsAt(first, "PRAGMA")) {
        return false
    }
    var nameStart = leadingTokenIndex(first + "PRAGMA".length, skipEmptyStatements = false)
    var nameEnd = identifierEnd(nameStart)
    val separator = leadingTokenIndex(nameEnd, skipEmptyStatements = false)
    if (getOrNull(separator) == '.') {
        nameStart = leadingTokenIndex(separator + 1, skipEmptyStatements = false)
        nameEnd = identifierEnd(nameStart)
    }
    val quoted = getOrNull(nameStart) in listOf('\'', '"', '`', '[')
    val name = if (quoted && nameEnd > nameStart + 1) {
        substring(nameStart + 1, nameEnd - 1)
    } else {
        substring(nameStart, nameEnd)
    }
    return name.all { it <= '\u007F' } && name.equals("wal_checkpoint", ignoreCase = true)
}

// Direct connection-local function calls must observe the primary connection that executes JDBC writes.
// SQLite's read-only/column metadata does not expose function names. Tokenize parameters and quoted text
// as indivisible tokens; a CTE column list cannot be a call to one of these zero-argument functions.
internal fun String.readsConnectionState(): Boolean {
    var index = 0
    while (index < length) {
        val start = leadingTokenIndex(index, skipEmptyStatements = false)
        val parameterEnd = parameterEnd(start)
        if (parameterEnd > start) {
            index = parameterEnd
            continue
        }
        val end = identifierEnd(start)
        if (isConnectionFunction(start, end) && isEmptyFunctionCall(end)) {
            return true
        }
        index = maxOf(start + 1, end)
    }
    return false
}

private fun String.isConnectionFunction(start: Int, end: Int): Boolean {
    if (end <= start) {
        return false
    }
    val quoted = getOrNull(start) in listOf('"', '`', '[')
    val name = if (quoted && end > start + 1) { substring(start + 1, end - 1) } else { substring(start, end) }
    return name.equals("last_insert_rowid", ignoreCase = true) ||
        name.equals("changes", ignoreCase = true) || name.equals("total_changes", ignoreCase = true)
}

private fun String.parameterEnd(start: Int): Int = when (getOrNull(start)) {
    '?' -> {
        var end = start + 1
        while (getOrNull(end) in '0'..'9') {
            ++end
        }
        end
    }
    ':', '@', '$' -> namedParameterEnd(start + 1)
    else -> start
}

// SQLite permits Tcl-style namespace separators and a parenthesized suffix in named parameters.
private fun String.namedParameterEnd(start: Int): Int {
    var index = start
    while (index < length) {
        index = when {
            this[index].isSqliteIdentifierCharacter() -> index + 1
            startsWith("::", index) -> index + 2
            else -> break
        }
    }
    return if (getOrNull(index) == '(') { parameterSuffixEnd(index + 1) } else { index }
}

private fun String.parameterSuffixEnd(start: Int): Int {
    var index = start
    while (index < length && this[index] != ')' && this[index] !in " \t\n\r\u000B\u000C") {
        ++index
    }
    return if (getOrNull(index) == ')') { index + 1 } else { index }
}

// These functions take no arguments, whereas a CTE column list always contains identifiers.
private fun String.isEmptyFunctionCall(afterName: Int): Boolean {
    val open = leadingTokenIndex(afterName, skipEmptyStatements = false)
    if (getOrNull(open) != '(') {
        return false
    }
    val argument = leadingTokenIndex(open + 1, skipEmptyStatements = false)
    // SQLite also accepts DISTINCT/ALL before an empty scalar-function argument list.
    val modifierLength = when {
        tokenEqualsAt(argument, "DISTINCT") -> "DISTINCT".length
        tokenEqualsAt(argument, "ALL") -> "ALL".length
        else -> 0
    }
    val close = leadingTokenIndex(argument + modifierLength, skipEmptyStatements = false)
    return getOrNull(close) == ')'
}

private fun String.identifierEnd(start: Int): Int {
    val first = getOrNull(start) ?: return start
    return when (first) {
        '\'', '"', '`' -> quotedIdentifierEnd(start, first)
        '[' -> quotedIdentifierEnd(start, ']')
        else -> {
            var index = start
            while (index < length && this[index].isSqliteIdentifierCharacter()) {
                ++index
            }
            index
        }
    }
}

private fun String.quotedIdentifierEnd(start: Int, quote: Char): Int {
    var end = indexOf(quote, start + 1)
    if (quote != ']') {
        while (end >= 0 && getOrNull(end + 1) == quote) {
            end = indexOf(quote, end + 2)
        }
    }
    return if (end < 0) { length } else { end + 1 }
}

internal open class JdbcStatementState(
    internal val resultSetType: Int,
    internal val resultSetConcurrency: Int,
    internal val resultSetHoldability: Int
) {
    internal var dependentResultSets: MutableList<ResultSet>? = null
    internal var closingDependentResultSets = false
    internal var updateCount = -1
    internal var lastGeneratedKey = -1L
    internal var fetchSize = 0
    internal var maxRows = 0
    @Volatile
    internal var queryTimeout = 0
    @Volatile
    internal var currentSignal: CancellationSignal? = null
    @Volatile
    internal var currentWatchdog: ScheduledFuture<*>? = null
    internal var maxFieldSize = 0
    internal var poolable = false
    internal var closeOnCompletion = false
    internal var batchedSqlStatements: MutableList<String>? = null
    internal var escapeProcessing = true

    internal open fun reset() {
        dependentResultSets?.clear()
        closingDependentResultSets = false
        updateCount = -1
        lastGeneratedKey = -1L
        fetchSize = 0
        maxRows = 0
        queryTimeout = 0
        currentSignal = null
        currentWatchdog = null
        maxFieldSize = 0
        poolable = false
        closeOnCompletion = false
        batchedSqlStatements?.clear()
        escapeProcessing = true
    }
}

/**
 * Operations share the owning connection's lock. Cancellation remains callable during execution.
 *
 * @since 0.28.0
 */
@Suppress("TooGenericExceptionCaught")
open class JdbcStatement internal constructor(
    internal val connection: JdbcConnection,
    protected val database: SQLDatabase,
    resultSetType: Int = ResultSet.TYPE_FORWARD_ONLY,
    resultSetConcurrency: Int = ResultSet.CONCUR_READ_ONLY,
    resultSetHoldability: Int = ResultSet.CLOSE_CURSORS_AT_COMMIT,
    private val statementState: JdbcStatementState = JdbcStatementState(
        resultSetType,
        resultSetConcurrency,
        resultSetHoldability
    )
) : Statement {
    companion object {
        private val CLOSED: VarHandle = MethodHandles.lookup()
            .findVarHandle(JdbcStatement::class.java, "closed", Boolean::class.javaPrimitiveType)

        private val TIMEOUT_SCHEDULER: ScheduledExecutorService = Executors.newScheduledThreadPool(
            1,
            object : ThreadFactory {
                private val counter = AtomicInteger(0)
                override fun newThread(r: Runnable): Thread = Thread(
                    r,
                    "selekt-jdbc-timeout-${counter.incrementAndGet()}"
                ).apply { isDaemon = true }
            }
        )
    }

    internal val operationLock get() = connection.operationLock

    @Volatile
    private var closed = false
    private var currentResultSet: ResultSet? = null
    protected var lastGeneratedKey: Long
        get() = statementState.lastGeneratedKey
        set(value) {
            statementState.lastGeneratedKey = value
        }

    val escapeProcessing: Boolean
        get() = operationLock.withLock {
            checkClosed()
            statementState.escapeProcessing
        }

    protected fun sharedStatementState(): Any = statementState

    override fun executeQuery(sql: String): ResultSet = operationLock.withLock {
        checkClosed()
        if (sql.isTransactionControl()) {
            throw SQLException("Transaction control does not return a ResultSet")
        }
        try {
            closeCurrentResultSet()
            val signal = activateCancellationSignal()
            val cursor = runCatching {
                queryWithMaxRows(sql, emptyArray(), signal)
            }.getOrElse {
                deactivateCancellationSignal()
                throw it.translateCancellation()
            }
            return@withLock trackResultSet(
                JdbcResultSet(
                    cursor,
                    this,
                    statementState.resultSetType,
                    statementState.resultSetConcurrency,
                    statementState.resultSetHoldability
                )
            )
        } catch (e: Exception) {
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    /** Returns the rows changed by [sql]; update-script counts include trigger and foreign-key effects. */
    override fun executeUpdate(sql: String): Int = operationLock.withLock {
        checkClosed()
        connection.checkWritable()
        return@withLock try {
            closeCurrentResultSet()
            val signal = activateCancellationSignal()
            try {
                withCancellation(signal, primary = true) {
                    val fragments = sql.sqlScriptFragments()
                    if (fragments.size > 1) {
                        executeUpdateScript(fragments)
                    } else {
                        database.compileStatement(sql).use { executeUpdate(sql, it) }
                    }
                }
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

    private fun executeUpdateScript(fragments: List<String>): Int {
        val before = totalChanges()
        val pending = StringBuilder()
        var parseFailure: SQLException? = null
        for (fragment in fragments) {
            pending.append(fragment)
            val sql = pending.toString()
            val statement = try {
                database.compileStatement(sql)
            } catch (e: SQLException) {
                if (e.errorCode != SQL_ERROR) {
                    throw e
                }
                // A trigger body contains internal semicolons. Only SQLite decides when it is complete.
                parseFailure = e
                continue
            }
            statement.use {
                executeScriptUpdate(sql, it)
            }
            pending.setLength(0)
        }
        if (pending.isNotEmpty()) {
            throw checkNotNull(parseFailure)
        }
        val total = Math.toIntExact(totalChanges() - before)
        statementState.updateCount = total
        return total
    }

    // The SQL function returns a 64-bit counter on the primary retained by executeUpdate.
    private fun totalChanges(): Long = database.compileStatement("SELECT total_changes()").use {
        it.simpleQueryForLong()
    }

    private fun executeScriptUpdate(sql: String, statement: ISQLStatement) {
        if (statement.isReadOnly) {
            throw SQLException("Read-only statements are not supported in an update script")
        }
        database.prepare(sql).use {
            if (it.columnCount > 0) {
                throw SQLException("Statements returning rows are not supported in an update script", "HY000")
            }
        }
        executeUpdate(sql, statement)
    }

    override fun execute(sql: String): Boolean = operationLock.withLock {
        checkClosed()
        if (sql.isTransactionControl()) {
            executeUpdate(sql)
            return false
        }
        closeCurrentResultSet()
        val signal = activateCancellationSignal()
        var signalHandedOff = false
        try {
            val isReadOnly = connection.withSession {
                database.compileStatement(sql).use { it.isReadOnly }
            }
            return@withLock if (isReadOnly || sql.isWalCheckpoint()) {
                executeQueryInternal(sql, signal)
                signalHandedOff = true
                true
            } else {
                connection.checkWritable()
                withCancellation(signal, primary = true) {
                    database.compileStatement(sql).use { executeUpdate(sql, it) }
                }
                false
            }
        } catch (e: Exception) {
            throw SQLExceptionMapper.mapException(
                e.translateCancellation() as? SQLException ?: SQLException(e.message, e)
            )
        } finally {
            if (!signalHandedOff) {
                deactivateCancellationSignal()
            }
        }
    }

    private fun executeQueryInternal(sql: String, signal: CancellationSignal) {
        val cursor = queryWithMaxRows(sql, emptyArray(), signal)
        trackResultSet(
            JdbcResultSet(
                cursor,
                this,
                statementState.resultSetType,
                statementState.resultSetConcurrency,
                statementState.resultSetHoldability
            )
        )
    }

    protected fun <T : ResultSet> trackResultSet(resultSet: T): T {
        currentResultSet = resultSet
        dependentResultSets().add(resultSet)
        statementState.updateCount = -1
        return resultSet
    }

    protected fun queryWithSignal(
        sql: String,
        args: Array<Any?>,
        signal: CancellationSignal
    ): ICursor = connection.withSession {
        checkReadOnlyQuery(sql, args)
        if (sql.isWalCheckpoint()) {
            return@withSession withCancellation(signal, primary = true) {
                queryUpTo(sql, args, 1, signal)
            }
        }
        connection.ensureTransaction(sql)
        if (sql.readsConnectionState()) {
            return@withSession database.withPrimaryConnection {
                queryResult(sql, args, signal)
            }
        }
        database.queryResult(sql, args, signal)
    }

    @JvmOverloads
    protected fun queryWithSignal(
        sql: String,
        args: ParameterRow,
        signal: CancellationSignal,
        isReadOnly: Boolean,
        isWalCheckpoint: Boolean = sql.isWalCheckpoint()
    ): ICursor = connection.withSession {
        checkReadOnlySchemaControl(sql)
        if (connection.isReadOnly && !isReadOnly) {
            connection.checkWritable()
        }
        if (isWalCheckpoint) {
            return@withSession withCancellation(signal, primary = true) {
                queryUpTo(sql, args, 1, signal)
            }
        }
        connection.ensureTransaction(isWalCheckpoint)
        if (!isReadOnly || sql.readsConnectionState()) {
            return@withSession database.withPrimaryConnection {
                queryResult(sql, args, signal)
            }
        }
        database.queryResult(sql, args, signal)
    }

    private fun SQLDatabase.queryResult(sql: String, args: Array<Any?>, signal: CancellationSignal): ICursor = when {
        canStreamResults() -> queryForwardOnly(sql, args, signal)
        statementState.maxRows > 0 -> queryUpTo(sql, args, statementState.maxRows, signal)
        else -> query(sql, args, signal)
    }

    private fun SQLDatabase.queryResult(sql: String, args: ParameterRow, signal: CancellationSignal): ICursor = when {
        canStreamResults() -> queryForwardOnly(sql, args, signal)
        statementState.maxRows > 0 -> queryUpTo(sql, args, statementState.maxRows, signal)
        else -> query(sql, args, signal)
    }

    // Materialise read-only manual results so cursor lifetime does not extend beyond the transaction boundary.
    private fun canStreamResults(): Boolean = statementState.resultSetType == ResultSet.TYPE_FORWARD_ONLY &&
        (!connection.isReadOnly || connection.autoCommit)

    private fun checkReadOnlyQuery(sql: String, args: Array<Any?>) {
        if (connection.isReadOnly) {
            checkReadOnlySchemaControl(sql)
            database.compileStatement(sql, args).use { statement ->
                if (!statement.isReadOnly) {
                    connection.checkWritable()
                }
            }
        }
    }

    private fun checkReadOnlySchemaControl(sql: String) {
        if (connection.isReadOnly && sql.isSchemaAttachmentControl()) {
            connection.checkWritable()
        }
    }

    internal fun <T> withCancellation(
        signal: CancellationSignal,
        primary: Boolean,
        block: SQLDatabase.() -> T
    ): T = connection.withSession {
        database.withCancellationSignal(signal, primary = primary, block = block)
    }

    private fun executeUpdate(sql: String, statement: ISQLStatement): Int {
        checkClosed()
        return try {
            if (sql.isTransactionControl()) {
                database.checkTransactionBegin(sql)
                statement.execute()
                lastGeneratedKey = -1L
                statementState.updateCount = 0
            } else if (statement.isReadOnly) {
                lastGeneratedKey = -1L
                statementState.updateCount = 0
            } else {
                connection.ensureTransaction(sql)
                executeWrite(sql, statement)
            }
            currentResultSet = null
            statementState.updateCount
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(SQLException(e.message, e))
        }
    }

    private fun executeWrite(sql: String, statement: ISQLStatement) {
        if (isInsertSql(sql)) {
            statementState.updateCount = executeInsert(sql)
        } else {
            lastGeneratedKey = -1L
            statementState.updateCount = statement.executeUpdateDelete()
        }
    }

    private fun executeInsert(sql: String): Int = database.executeInsertWithResult(sql).let {
        lastGeneratedKey = it.lastInsertedRowId
        it.changedRowCount
    }

    override fun close(): Unit = operationLock.withLock {
        closeOnce()
    }

    protected fun closeOnce(): Boolean {
        if (!CLOSED.compareAndSet(this, false, true)) {
            return false
        }
        deactivateCancellationSignal()
        closeDependentResultSets()
        return true
    }

    override fun isClosed(): Boolean = closed

    override fun getResultSet(): ResultSet? = operationLock.withLock { currentResultSet }

    override fun getUpdateCount(): Int = operationLock.withLock {
        checkClosed()
        return@withLock statementState.updateCount
    }

    override fun getMoreResults(): Boolean = operationLock.withLock {
        checkClosed()
        currentResultSet?.close()
        statementState.updateCount = -1
        return@withLock false
    }

    override fun getMoreResults(current: Int): Boolean = getMoreResults()

    override fun getConnection(): Connection = connection

    override fun getWarnings(): SQLWarning? = null

    override fun clearWarnings() = Unit

    override fun setCursorName(name: String?) = throw SQLFeatureNotSupportedException("Named cursors not supported")

    override fun setEscapeProcessing(enable: Boolean): Unit = operationLock.withLock {
        checkClosed()
        statementState.escapeProcessing = enable
    }

    override fun setQueryTimeout(seconds: Int): Unit = operationLock.withLock {
        checkClosed()
        if (seconds < 0) {
            throw SQLException("Query timeout must be non-negative")
        }
        statementState.queryTimeout = seconds
    }

    override fun getQueryTimeout(): Int = operationLock.withLock {
        checkClosed()
        return@withLock statementState.queryTimeout
    }

    override fun cancel() {
        // A closed prepared handle may already have returned its shared state to the cache.
        // Snapshot before checking closed so cancellation cannot reach a replacement handle's signal.
        val signal = statementState.currentSignal
        checkClosed()
        signal?.cancel()
    }

    internal fun activateCancellationSignal(): CancellationSignal {
        deactivateCancellationSignal()
        val signal = CancellationSignal()
        statementState.currentSignal = signal
        val seconds = statementState.queryTimeout
        if (seconds > 0) {
            statementState.currentWatchdog = TIMEOUT_SCHEDULER.schedule(
                signal::cancel,
                seconds.toLong(),
                TimeUnit.SECONDS
            )
        }
        return signal
    }

    internal fun deactivateCancellationSignal() {
        statementState.currentWatchdog?.cancel(false)
        statementState.currentWatchdog = null
        statementState.currentSignal = null
    }

    private fun Throwable.translateCancellation(): Throwable = when {
        this is OperationCancelledException -> SQLExceptionMapper.mapCancellation(this)
        cause is OperationCancelledException -> SQLExceptionMapper.mapCancellation(cause!!, message ?: "Query was cancelled")
        else -> this
    }

    override fun setFetchDirection(direction: Int): Unit = operationLock.withLock {
        if (direction != ResultSet.FETCH_FORWARD) {
            throw SQLFeatureNotSupportedException("Only FETCH_FORWARD is supported")
        }
    }

    override fun getFetchDirection(): Int = ResultSet.FETCH_FORWARD

    override fun setFetchSize(rows: Int): Unit = operationLock.withLock {
        checkClosed()
        if (rows < 0) {
            throw SQLException("Fetch size must be non-negative")
        }
        statementState.fetchSize = rows
    }

    override fun getFetchSize(): Int = operationLock.withLock {
        checkClosed()
        return@withLock statementState.fetchSize
    }

    override fun setMaxRows(max: Int): Unit = operationLock.withLock {
        checkClosed()
        if (max < 0) {
            throw SQLException("Max rows must be non-negative")
        }
        statementState.maxRows = max
    }

    override fun getMaxRows(): Int = operationLock.withLock {
        checkClosed()
        return@withLock statementState.maxRows
    }

    override fun setMaxFieldSize(max: Int): Unit = operationLock.withLock {
        if (max < 0) {
            throw SQLException("Max field size must be non-negative")
        }
        checkClosed()
        statementState.maxFieldSize = max
    }

    override fun getMaxFieldSize(): Int = operationLock.withLock {
        checkClosed()
        return@withLock statementState.maxFieldSize
    }

    override fun getResultSetConcurrency(): Int = operationLock.withLock { statementState.resultSetConcurrency }

    override fun getResultSetType(): Int = operationLock.withLock { statementState.resultSetType }

    override fun getResultSetHoldability(): Int = operationLock.withLock { statementState.resultSetHoldability }

    override fun addBatch(sql: String): Unit = operationLock.withLock {
        checkClosed()
        if (sql.isBlank()) {
            throw SQLException("SQL statement cannot be empty")
        }
        val statements = statementState.batchedSqlStatements ?: mutableListOf<String>().also {
            statementState.batchedSqlStatements = it
        }
        statements.add(sql)
    }

    override fun clearBatch(): Unit = operationLock.withLock {
        checkClosed()
        statementState.batchedSqlStatements?.clear()
    }

    override fun executeBatch(): IntArray = operationLock.withLock {
        checkClosed()
        closeCurrentResultSet()
        return@withLock if (statementState.batchedSqlStatements.isNullOrEmpty()) {
            emptyIntArray
        } else {
            val signal = activateCancellationSignal()
            try {
                withCancellation(signal, primary = true) {
                    executeBatchStatements()
                }
            } catch (e: OperationCancelledException) {
                throw SQLExceptionMapper.mapCancellation(e)
            } finally {
                deactivateCancellationSignal()
                clearBatch()
            }
        }
    }

    private fun executeBatchStatements(): IntArray {
        val statements = checkNotNull(statementState.batchedSqlStatements)
        val results = mutableListOf<Int>()
        for (sql in statements) {
            runCatching {
                validateBatchSql(sql)
                connection.checkWritable()
                connection.ensureTransaction(sql)
                val count = if (isInsertSql(sql)) {
                    executeInsert(sql)
                } else {
                    lastGeneratedKey = -1L
                    database.compileStatement(sql).use { it.executeUpdateDelete() }
                }
                results.add(count)
            }.onFailure { e ->
                if (e is OperationCancelledException) {
                    throw e
                }
                (e as? SQLException ?: SQLException(e.message, e)).run {
                    throw BatchUpdateException(
                        message ?: "Batch execution failed",
                        sqlState,
                        errorCode,
                        results.toIntArray(),
                        this
                    )
                }
            }
        }
        return results.toIntArray()
    }

    private fun validateBatchSql(sql: String) {
        val unsupported = when {
            sql.isTransactionControl() -> "Transaction control is not allowed in batch execution"
            sql.isWalCheckpoint() -> "Checkpoints are not allowed in batch execution"
            else -> null
        }
        if (unsupported != null) {
            throw SQLException(unsupported)
        }
        database.compileStatement(sql).use {
            if (it.isReadOnly) {
                throw SQLException("Read-only statements are not allowed in batch execution")
            }
        }
    }

    override fun setPoolable(poolable: Boolean): Unit = operationLock.withLock {
        checkClosed()
        statementState.poolable = poolable
    }

    override fun isPoolable(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock statementState.poolable
    }

    override fun closeOnCompletion(): Unit = operationLock.withLock {
        checkClosed()
        statementState.closeOnCompletion = true
    }

    override fun isCloseOnCompletion(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock statementState.closeOnCompletion
    }

    override fun executeUpdate(sql: String, autoGeneratedKeys: Int): Int = executeUpdate(sql)

    override fun executeUpdate(sql: String, columnIndexes: IntArray): Int = executeUpdate(sql)

    override fun executeUpdate(sql: String, columnNames: Array<out String>): Int = executeUpdate(sql)

    override fun execute(sql: String, autoGeneratedKeys: Int): Boolean = execute(sql)

    override fun execute(sql: String, columnIndexes: IntArray): Boolean = execute(sql)

    override fun execute(sql: String, columnNames: Array<out String>): Boolean = execute(sql)

    override fun getGeneratedKeys(): ResultSet = operationLock.withLock {
        checkClosed()
        return@withLock GeneratedKeysResultSet(lastGeneratedKey, this).also(dependentResultSets()::add)
    }

    override fun <T> unwrap(iface: Class<T>): T = if (iface.isAssignableFrom(this::class.java)) {
        @Suppress("UNCHECKED_CAST")
        this as T
    } else {
        throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isAssignableFrom(this::class.java)

    protected fun queryWithMaxRows(
        sql: String,
        args: Array<Any?>,
        signal: CancellationSignal
    ): ICursor {
        val cursor = queryWithSignal(sql, args, signal)
        return if (statementState.maxRows > 0) {
            RowLimitedCursor(cursor, statementState.maxRows)
        } else {
            cursor
        }
    }

    @JvmOverloads
    protected fun queryWithMaxRows(
        sql: String,
        args: ParameterRow,
        signal: CancellationSignal,
        isReadOnly: Boolean,
        isWalCheckpoint: Boolean = sql.isWalCheckpoint()
    ): ICursor {
        val cursor = queryWithSignal(sql, args, signal, isReadOnly, isWalCheckpoint)
        return if (statementState.maxRows > 0) {
            RowLimitedCursor(cursor, statementState.maxRows)
        } else {
            cursor
        }
    }

    protected fun checkClosed() {
        if (closed) {
            throw SQLException("Statement is closed")
        }
    }

    protected fun closeCurrentResultSet() {
        val resultSet = currentResultSet ?: return
        resultSet.close()
        checkClosed()
    }

    internal fun hasOpenResultSet(): Boolean = currentResultSet?.isClosed == false

    internal fun onResultSetClosed(resultSet: ResultSet, exhausted: Boolean = false): Unit = operationLock.withLock {
        if (!isClosed) {
            val wasCurrent = currentResultSet === resultSet
            if (wasCurrent) {
                if (!exhausted) {
                    currentResultSet = null
                }
                deactivateCancellationSignal()
            }
            val resultSets = statementState.dependentResultSets
            val shouldClose = !exhausted &&
                resultSets?.remove(resultSet) == true &&
                resultSets.isEmpty() &&
                statementState.closeOnCompletion &&
                !statementState.closingDependentResultSets &&
                !isClosed
            if (shouldClose) {
                close()
            }
        }
    }

    protected fun closeDependentResultSets() {
        statementState.closingDependentResultSets = true
        try {
            statementState.dependentResultSets?.toList()?.forEach { resultSet ->
                resultSet.close()
            }
        } finally {
            statementState.dependentResultSets?.clear()
            currentResultSet = null
            statementState.closingDependentResultSets = false
        }
    }

    private fun dependentResultSets(): MutableList<ResultSet> =
        statementState.dependentResultSets ?: mutableListOf<ResultSet>().also {
            statementState.dependentResultSets = it
        }
}
