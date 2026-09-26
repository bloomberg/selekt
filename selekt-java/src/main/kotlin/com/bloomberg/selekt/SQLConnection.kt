/*
 * Copyright 2020 Bloomberg Finance L.P.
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

package com.bloomberg.selekt

import com.bloomberg.selekt.cache.LruCache
import com.bloomberg.selekt.commons.forEachByIndexUntil
import com.bloomberg.selekt.commons.forEachByPositionUntil
import com.bloomberg.selekt.commons.forUntil
import java.io.EOFException
import java.io.IOException
import java.sql.SQLException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.NotThreadSafe
import kotlin.concurrent.withLock

private const val CURSOR_ROW_OVERHEAD_BYTES = 32L
private const val CURSOR_CELL_OVERHEAD_BYTES = 16L
private const val CURSOR_FIXED_VALUE_BYTES = 8L
private const val MAX_UTF16_BYTES_PER_UTF8_BYTE = 2L

/**
 * @param isPrimary the logical pool role, independent of read-only access. Pool factories must set this explicitly,
 * including `true` for a read-only primary; the flags-based default supports direct construction.
 * @since 0.12.1
 */
@NotThreadSafe
@Suppress("Detekt.LongParameterList")
internal class SQLConnection(
    path: String,
    private val sqlite: SQLite,
    private val configuration: DatabaseConfiguration,
    flags: Int,
    private val random: IRandom,
    key: DatabaseKey?,
    override val isPrimary: Boolean = SQL_OPEN_READONLY and flags == 0,
    private val progressHandlerSetting: () -> ProgressHandlerSetting? = { null }
) : CloseableSQLExecutor {
    private val databaseHandle = sqlite.open(path, flags)
    private val preparedStatements = LruCache(configuration.maxSqlCacheSize, SQLPreparedStatement::close)
    private val leasedCachedPreparedStatements = Collections.newSetFromMap(
        IdentityHashMap<SQLPreparedStatement, Boolean>()
    )
    private var commitListener: SQLTransactionListener? = null

    @Volatile
    private var checkedOut = false

    private val progressHandlerLock = ReentrantLock()
    @GuardedBy("progressHandlerLock")
    private var installedProgressHandlerInstructionCount = 0
    @GuardedBy("progressHandlerLock")
    private var installedProgressHandler: SQLProgressHandler? = null

    override val isAutoCommit: Boolean
        get() = sqlite.getAutocommit(databaseHandle) != 0

    override val isReadOnly = SQL_OPEN_READONLY and flags != 0

    // Guarded by and exclusively used by the pool.
    override var tag = false

    private val nativeCommitListener = object : SQLCommitListener {
        override fun onCommit(): Int {
            commitListener?.onCommit()
            return 0
        }

        override fun onRollback() {
            commitListener?.onRollback()
        }
    }

    init {
        runCatching {
            key?.let {
                sqlite.keyConventionally(databaseHandle, it)
                if (configuration.sqlCipherCompatibility.migrates) {
                    sqlite.migrateToSQLCipher5(databaseHandle)
                } else {
                    sqlite.exec(
                        databaseHandle,
                        "PRAGMA cipher_compatibility=${configuration.sqlCipherCompatibility.majorVersion}"
                    )
                }
            }
            sqlite.extendedResultCodes(databaseHandle, 0)
            configuration.trace?.let { sqlite.traceV2(databaseHandle, it()) }
            sqlite.busyTimeout(databaseHandle, configuration.busyTimeoutMillis)
            configuration.journalMode?.let { configureJournalMode(path, it) }
            configuration.pageCacheSizeKiB?.let { sqlite.exec(databaseHandle, "PRAGMA cache_size=-$it") }
            configuration.mmapSizeBytes?.let { sqlite.exec(databaseHandle, "PRAGMA mmap_size=$it") }
            configuration.foreignKeys?.let { sqlite.exec(databaseHandle, "PRAGMA foreign_keys=${if (it) { 1 } else { 0 }}") }
            sqlite.exec(databaseHandle, "PRAGMA secure_delete=${configuration.secureDelete.name}")
            progressHandlerSetting()?.let { setProgressHandler(it.instructionCount, it.handler) }
        }.exceptionOrNull()?.let {
            close()
            throw it
        }
    }

    private fun configureJournalMode(path: String, requested: SQLiteJournalMode) {
        val expected = if (path.isInMemoryDatabase() && requested != SQLiteJournalMode.OFF) {
            SQLiteJournalMode.MEMORY
        } else {
            requested
        }
        val actual = withPreparedStatement("PRAGMA journal_mode=${requested.name}") {
            if (step() == SQL_ROW) columnString(0) else null
        }
        if (!expected.name.equals(actual, ignoreCase = true)) {
            throw SQLException(
                "Could not apply SQLite journal mode $requested: expected $expected, " +
                    "SQLite returned ${actual ?: "no result"}",
                "HY000"
            )
        }
    }

    override fun checkpoint(name: String?, mode: SQLCheckpointMode) {
        sqlite.walCheckpointV2(databaseHandle, name, mode())
    }

    override fun databaseConfig(op: Int, value: Int) {
        sqlite.databaseConfig(databaseHandle, op, value)
    }

    override fun close() {
        progressHandlerLock.withLock {
            try {
                optimiseQuietly()
                setProgressHandler(0, null)
                sqlite.commitHook(databaseHandle, false, null)
                sqlite.closeV2(databaseHandle)
            } finally {
                preparedStatements.evictAll()
            }
        }
    }

    override fun execute(
        sql: String,
        bindArgs: Array<out Any?>
    ) = withPreparedStatement(sql, bindArgs, SQLPreparedStatement::step)

    override fun executeForBlob(
        name: String,
        table: String,
        column: String,
        row: Long
    ) = longArrayOf(0L).also {
        sqlite.blobOpen(databaseHandle, name, table, column, row, if (isReadOnly) { 0 } else { 1 }, it)
    }.first().let {
        SQLBlob(sqlite.newBlobHandle(it), sqlite, isReadOnly)
    }

    override fun executeForChangedRowCount(
        sql: String,
        bindArgs: Array<out Any?>
    ) = withPreparedStatement(sql, bindArgs) {
        changedRowCount()
    }

    override fun executeForChangedRowCount(
        sql: String,
        bindArgs: ParameterRow
    ) = withPreparedStatement(sql, bindArgs) {
        changedRowCount()
    }

    private fun SQLPreparedStatement.changedRowCount() = if (SQL_DONE == step()) {
        sqlite.changes(databaseHandle)
    } else {
        -1
    }

    override fun executeBatchForChangedRowCount(
        sql: String,
        bindArgs: Iterable<Array<out Any?>>
    ) = withPreparedStatement(sql) {
        sqlite.withScopedIntArena {
            val changes = sqlite.totalChanges(databaseHandle)
            bindArgs.forEach {
                reset()
                bindRow(it)
                if (SQL_DONE != step()) {
                    return@withScopedIntArena -1
                }
            }
            sqlite.totalChanges(databaseHandle) - changes
        }
    }

    override fun executeBatchForChangedRowCount(
        sql: String,
        bindArgs: Sequence<Array<out Any?>>
    ) = executeBatchForChangedRowCount(sql, bindArgs.asIterable())

    @Suppress("DuplicatedCode")
    override fun executeBatchForChangedRowCountRows(
        sql: String,
        bindArgs: Iterable<ParameterRow>
    ) = withPreparedStatement(sql) {
        sqlite.withScopedIntArena {
            val changes = sqlite.totalChanges(databaseHandle)
            if (!executeBatchRows(bindArgs)) {
                return@withScopedIntArena -1
            }
            sqlite.totalChanges(databaseHandle) - changes
        }
    }

    private fun SQLPreparedStatement.executeBatchRows(
        bindArgs: Iterable<ParameterRow>
    ): Boolean = if (bindArgs is ChunkedParameterRows) {
        requireParameterCount(bindArgs.parameterCount)
        bindArgs.forEachPackedRow { tags, values, objects, offset ->
            reset()
            bindPackedRow(tags, values, objects, offset)
            SQL_DONE == step()
        }
    } else {
        val iterator = bindArgs.iterator()
        var completed = true
        while (completed && iterator.hasNext()) {
            val row = iterator.next()
            reset()
            bindRow(row)
            completed = SQL_DONE == step()
        }
        completed
    }

    @Suppress("DuplicatedCode")
    override fun executeBatchForChangedRowCount(
        sql: String,
        bindArgs: List<Array<out Any?>>
    ) = withPreparedStatement(sql) {
        sqlite.withScopedIntArena {
            val changes = sqlite.totalChanges(databaseHandle)
            bindArgs.forEachByIndexUntil { _, args ->
                reset()
                bindRow(args)
                if (SQL_DONE != step()) {
                    return@withScopedIntArena -1
                }
            }
            sqlite.totalChanges(databaseHandle) - changes
        }
    }

    @Suppress("DuplicatedCode")
    override fun executeBatchForChangedRowCount(
        sql: String,
        bindArgs: Array<out Array<out Any?>>,
        fromIndex: Int,
        toIndex: Int
    ): Int {
        require(fromIndex >= 0 && fromIndex <= toIndex && toIndex <= bindArgs.size) {
            "Invalid batch range [$fromIndex, $toIndex) for ${bindArgs.size} rows."
        }
        return withPreparedStatement(sql) {
            sqlite.withScopedIntArena {
                val changes = sqlite.totalChanges(databaseHandle)
                bindArgs.forEachByIndexUntil(fromIndex, toIndex) { _, args ->
                    reset()
                    bindRow(args)
                    if (SQL_DONE != step()) {
                        return@withScopedIntArena -1
                    }
                }
                sqlite.totalChanges(databaseHandle) - changes
            }
        }
    }

    override fun executeForCursorWindow(
        sql: String,
        bindArgs: Array<out Any?>,
        startPosition: Int,
        windowSize: Int,
        countAllRows: Boolean,
        windowByteSize: Int
    ): CursorWindowPage = withPreparedStatement(sql, bindArgs) {
        fillCursorWindowPage(startPosition, windowSize, countAllRows, windowByteSize)
    }

    override fun executeForCursorWindow(
        sql: String,
        bindArgs: ParameterRow,
        startPosition: Int,
        windowSize: Int,
        countAllRows: Boolean,
        windowByteSize: Int
    ): PreparedCursorWindow = withPreparedStatement(sql, bindArgs) {
        PreparedCursorWindow(
            columnNames,
            columnMetadata,
            fillCursorWindowPage(startPosition, windowSize, countAllRows, windowByteSize)
        )
    }

    private fun SQLPreparedStatement.fillCursorWindowPage(
        startPosition: Int,
        windowSize: Int,
        countAllRows: Boolean,
        windowByteSize: Int
    ): CursorWindowPage {
        return if (sqlite.capabilities.useNativeCursorWindow) {
            NativeCursorWindow(
                fillCursorWindow(startPosition, windowSize, countAllRows, windowByteSize),
                sqlite,
                columnCount
            ).let {
                CursorWindowPage(it, startPosition, it.totalCount)
            }
        } else {
            fillSimpleCursorWindow(startPosition, windowSize, countAllRows, windowByteSize)
        }
    }

    @Suppress("Detekt.NestedBlockDepth")
    private fun SQLPreparedStatement.fillSimpleCursorWindow(
        startPosition: Int,
        windowSize: Int,
        countAllRows: Boolean,
        windowByteSize: Int
    ): CursorWindowPage {
        val window = SimpleCursorWindow()
        var rowCount = 0
        var storedCount = 0
        var storedBytes = 0L
        var windowFull = false
        try {
            while (shouldContinueFilling(countAllRows, windowFull, storedCount, windowSize)) {
                if (SQL_ROW != step()) {
                    break
                }
                if (canStoreRow(rowCount, startPosition, windowFull, storedCount, windowSize)) {
                    val rowBytes = estimatedCursorRowBytes()
                    check(rowBytes <= windowByteSize) {
                        "Cursor row requires an estimated $rowBytes bytes, exceeding the $windowByteSize-byte window. " +
                            "Use a forward-only cursor for oversized rows."
                    }
                    if (storedCount > 0 && storedBytes + rowBytes > windowByteSize) {
                        windowFull = true
                    } else {
                        appendCurrentRowTo(window)
                        storedCount += 1
                        storedBytes += rowBytes
                    }
                }
                rowCount += 1
            }
            return CursorWindowPage(window, startPosition, rowCount)
        } catch (failure: Throwable) {
            runCatching(window::close).exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun shouldContinueFilling(
        countAllRows: Boolean,
        windowFull: Boolean,
        storedCount: Int,
        windowSize: Int
    ) = countAllRows || !windowFull && storedCount < windowSize

    private fun canStoreRow(
        rowCount: Int,
        startPosition: Int,
        windowFull: Boolean,
        storedCount: Int,
        windowSize: Int
    ) = rowCount >= startPosition && !windowFull && storedCount < windowSize

    private fun SQLPreparedStatement.appendCurrentRowTo(window: ICursorWindow) {
        check(window.allocateRow()) { "Failed to allocate a window row." }
        0.forUntil(columnCount) {
            when (columnType(it)) {
                ColumnType.STRING.sqlDataType -> window.put(checkNotNull(columnString(it)))
                ColumnType.INTEGER.sqlDataType -> window.put(columnLong(it))
                ColumnType.FLOAT.sqlDataType -> window.put(columnDouble(it))
                ColumnType.NULL.sqlDataType -> window.putNull()
                ColumnType.BLOB.sqlDataType -> window.put(columnBlob(it))
                else -> error("Unrecognised column type for column $it.")
            }
        }
    }

    private fun SQLPreparedStatement.estimatedCursorRowBytes(): Long {
        var bytes = CURSOR_ROW_OVERHEAD_BYTES + columnCount * CURSOR_CELL_OVERHEAD_BYTES
        0.forUntil(columnCount) {
            bytes += when (columnType(it)) {
                ColumnType.STRING.sqlDataType -> columnBytes(it) * MAX_UTF16_BYTES_PER_UTF8_BYTE
                ColumnType.BLOB.sqlDataType -> columnBytes(it).toLong()
                else -> CURSOR_FIXED_VALUE_BYTES
            }
        }
        return bytes
    }

    override fun executeForForwardCursor(
        sql: String,
        bindArgs: Array<out Any?>,
        additionalOnClose: (() -> Unit)?
    ): ForwardCursor {
        val statement = acquirePreparedStatement(sql)
        return runCatching {
            statement.bindArguments(bindArgs)
            forwardCursor(statement, additionalOnClose)
        }.getOrElse {
            releasePreparedStatement(statement)
            throw it
        }
    }

    override fun executeForForwardCursor(
        sql: String,
        bindArgs: ParameterRow,
        additionalOnClose: (() -> Unit)?
    ): ForwardCursor {
        val statement = acquirePreparedStatement(sql)
        return runCatching {
            statement.bindRow(bindArgs)
            forwardCursor(statement, additionalOnClose)
        }.getOrElse {
            releasePreparedStatement(statement)
            throw it
        }
    }

    private fun forwardCursor(
        statement: SQLPreparedStatement,
        additionalOnClose: (() -> Unit)?
    ) = ForwardCursor(statement) {
        try {
            releasePreparedStatement(statement)
        } finally {
            additionalOnClose?.invoke()
        }
    }

    override fun executeForInsertResult(sql: String, bindArgs: Array<out Any?>) =
        withPreparedStatement(sql, bindArgs) { insertResult() }

    override fun executeForInsertResult(sql: String, bindArgs: ParameterRow) =
        withPreparedStatement(sql, bindArgs) { insertResult() }

    override fun executeForLastInsertedRowId(sql: String, bindArgs: Array<out Any?>) =
        withPreparedStatement(sql, bindArgs) { lastInsertedRowId() }

    override fun executeForLastInsertedRowId(sql: String, bindArgs: ParameterRow) =
        withPreparedStatement(sql, bindArgs) { lastInsertedRowId() }

    private fun SQLPreparedStatement.insertResult() = changedRowCount().let { count ->
        SQLInsertResult(count, lastInsertedRowId(count))
    }

    private fun SQLPreparedStatement.lastInsertedRowId() = lastInsertedRowId(changedRowCount())

    private fun lastInsertedRowId(count: Int) = if (count > 0) { sqlite.lastInsertRowId(databaseHandle) } else { -1L }

    override fun executeForInt(sql: String, bindArgs: Array<out Any?>) = withPreparedStatement(sql, bindArgs) {
        step()
        columnInt(0)
    }

    override fun executeForLong(sql: String, bindArgs: Array<out Any?>) = withPreparedStatement(sql, bindArgs) {
        step()
        columnLong(0)
    }

    override fun executeForString(sql: String, bindArgs: Array<out Any?>) = withPreparedStatement(sql, bindArgs) {
        step()
        columnString(0)
    }

    override fun executeStreamingBlobBatch(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal?
    ): Int = withPreparedStatement(batch.insertSql) {
        require(batch.blobParameterIndex <= parameterCount) {
            "BLOB parameter index ${batch.blobParameterIndex} exceeds statement parameter count $parameterCount."
        }
        val bindArguments = arrayOfNulls<Any?>(parameterCount)
        val transferBuffer = ByteArray(batch.transferBufferSize)
        var blob: SQLBlob? = null
        val completed = try {
            sqlite.withScopedIntArena {
                var completed = 0
                rows.forEach { row ->
                    cancellationSignal?.throwIfCancelled()
                    require(row.bindArguments.size == parameterCount) {
                        "Expected $parameterCount bind arguments but ${row.bindArguments.size} were provided."
                    }
                    row.bindArguments.forEachIndexed { index, argument ->
                        bindArguments[index] = if (index + 1 == batch.blobParameterIndex) { null } else { argument }
                    }
                    reset()
                    bindRow(bindArguments)
                    bindZeroBlob(batch.blobParameterIndex, row.length)
                    check(SQL_DONE == step()) { "Streaming BLOB insert did not complete." }
                    check(sqlite.changes(databaseHandle) == 1) {
                        "Streaming BLOB SQL must insert exactly one row."
                    }
                    val insertedRowId = sqlite.lastInsertRowId(databaseHandle)
                    check(row.rowId == null || row.rowId == insertedRowId) {
                        "Inserted rowid $insertedRowId did not match supplied rowid ${row.rowId}."
                    }
                    val rowId = row.rowId ?: insertedRowId
                    val currentBlob = blob?.apply { reopen(rowId) }
                        ?: executeForBlob(batch.databaseName, batch.table, batch.column, rowId).also { blob = it }
                    check(currentBlob.size == row.length) {
                        "Inserted BLOB length ${currentBlob.size} did not match declared length ${row.length}."
                    }
                    currentBlob.writeExactly(row, transferBuffer, cancellationSignal)
                    bindArguments.fill(null)
                    ++completed
                }
                completed
            }
        } catch (failure: Throwable) {
            runCatching { blob?.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            bindArguments.fill(null)
            transferBuffer.fill(0)
        }
        blob?.close()
        completed
    }

    private fun SQLBlob.writeExactly(
        row: StreamingBlobRow,
        transferBuffer: ByteArray,
        cancellationSignal: CancellationSignal?
    ) {
        var offset = 0
        while (offset < row.length) {
            cancellationSignal?.throwIfCancelled()
            val maximum = minOf(transferBuffer.size, row.length - offset)
            val count = row.inputStream.read(transferBuffer, 0, maximum).let { read ->
                if (read != 0) {
                    read
                } else {
                    row.inputStream.read().also {
                        if (it >= 0) {
                            transferBuffer[0] = it.toByte()
                        }
                    }.coerceAtMost(1)
                }
            }
            if (count < 0) {
                throw EOFException("BLOB stream ended at $offset bytes; expected ${row.length} bytes.")
            }
            write(offset, transferBuffer, 0, count)
            offset += count
        }
        cancellationSignal?.throwIfCancelled()
        if (row.inputStream.read() >= 0) {
            throw IOException("BLOB stream contains more than the declared ${row.length} bytes.")
        }
    }

    override fun executeWithRetry(sql: String) = withPreparedStatement(sql) {
        step(configuration.busyTimeoutMillis.toLong())
    }

    override fun interrupt() {
        sqlite.interrupt(databaseHandle)
    }

    override val isInterrupted: Boolean
        get() = sqlite.isInterrupted(databaseHandle)

    override fun setProgressHandler(instructionCount: Int, handler: SQLProgressHandler?) = progressHandlerLock.withLock {
        sqlite.progressHandler(databaseHandle, instructionCount, handler)
        installedProgressHandlerInstructionCount = if (handler == null) { 0 } else { instructionCount }
        installedProgressHandler = handler
    }

    override fun setProgressHandlerIfIdle(
        instructionCount: Int,
        handler: SQLProgressHandler?
    ) = progressHandlerLock.withLock {
        if (!checkedOut) {
            setProgressHandler(instructionCount, handler)
        }
    }

    internal fun synchroniseProgressHandlerIfIdle(
        instructionCount: Int,
        handler: SQLProgressHandler?
    ) = progressHandlerLock.withLock {
        if (!checkedOut &&
            (installedProgressHandlerInstructionCount != instructionCount || installedProgressHandler != handler)
        ) {
            setProgressHandler(instructionCount, handler)
        }
    }

    override fun onBorrowed() = progressHandlerLock.withLock {
        checkedOut = true
    }

    override fun onReturned() = progressHandlerLock.withLock {
        if (!isAutoCommit) {
            sqlite.exec(databaseHandle, "ROLLBACK")
            check(isAutoCommit) { "Failed to restore SQLite autocommit before returning a pooled connection." }
        }
        checkedOut = false
        val desired = progressHandlerSetting()
        val desiredInstructionCount = desired?.instructionCount ?: 0
        if (installedProgressHandlerInstructionCount != desiredInstructionCount ||
            installedProgressHandler != desired?.handler
        ) {
            setProgressHandler(desiredInstructionCount, desired?.handler)
        }
    }

    override fun matches(key: String) = preparedStatements.containsKey(key)

    override fun prepare(sql: String) = withPreparedStatement(sql) {
        sqlStatementInformation(isReadOnly, parameterCount, columnNames, columnMetadata)
    }

    override fun prepareForRawStatement(sql: String): SQLPreparedStatement = acquirePreparedStatement(sql)

    override fun releaseRawStatement(statement: SQLPreparedStatement) = releasePreparedStatement(statement)

    override fun releaseMemory() {
        preparedStatements.evictAll()
        sqlite.databaseReleaseMemory(databaseHandle)
    }

    override fun setTransactionListener(listener: SQLTransactionListener?) {
        if (listener == null) {
            commitListener = null
            sqlite.commitHook(databaseHandle, false, null)
        } else {
            sqlite.commitHook(databaseHandle, true, nativeCommitListener)
            commitListener = listener
        }
    }

    private inline fun <R> withPreparedStatement(
        sql: String,
        block: SQLPreparedStatement.() -> R
    ) = acquirePreparedStatement(sql).run {
        try {
            block()
        } finally {
            releasePreparedStatement(this)
        }
    }

    private inline fun <R> withPreparedStatement(
        sql: String,
        bindArgs: Array<out Any?>,
        crossinline block: SQLPreparedStatement.() -> R
    ) = withPreparedStatement(sql) {
        sqlite.withScopedArena {
            bindArguments(bindArgs)
            block()
        }
    }

    private inline fun <R> withPreparedStatement(
        sql: String,
        bindArgs: ParameterRow,
        crossinline block: SQLPreparedStatement.() -> R
    ) = withPreparedStatement(sql) {
        sqlite.withScopedArena {
            bindRow(bindArgs)
            block()
        }
    }

    private fun acquirePreparedStatement(sql: String): SQLPreparedStatement {
        val cached = preparedStatements[sql, { prepareStatement(sql) }]
        return if (leasedCachedPreparedStatements.add(cached)) {
            cached.apply { retain() }
        } else {
            prepareStatement(sql)
        }
    }

    private fun prepareStatement(sql: String): SQLPreparedStatement {
        val statement = sqlite.prepare(databaseHandle, sql)
        return SQLPreparedStatement(statement, sql, sqlite, random)
    }

    private fun releasePreparedStatement(preparedStatement: SQLPreparedStatement) {
        try {
            preparedStatement.resetAndClearBindings()
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            preparedStatements.evict(preparedStatement.sql, preparedStatement)
        } finally {
            leasedCachedPreparedStatements.remove(preparedStatement)
            preparedStatement.release()
        }
    }

    private fun optimiseQuietly() {
        runCatching {
            // To achieve the best long-term query performance without the need to do a detailed engineering analysis of
            // the application schema and SQL, it is recommended that applications run "PRAGMA optimize" (with no
            // arguments) just before closing each database connection.
            // See: https://www.sqlite.org/pragma.html#pragma_optimize
            //
            // Applications with long-lived databases that use complex queries should consider running the following
            // commands just prior to closing each database connection:
            //     PRAGMA analysis_limit=400;
            //     PRAGMA optimize;
            // The optimize pragma is usually a no-op but it will occasionally run ANALYZE if it seems like doing so will
            // be useful to the query planner. The analysis_limit pragma limits the scope of any ANALYZE command that the
            // optimize pragma runs so that it does not consume too many CPU cycles. The constant "400" can be adjusted as
            // needed. Values between 100 and 1000 work well for most applications.
            // See: https://www.sqlite.org/lang_analyze.html
            sqlite.exec(databaseHandle, "PRAGMA analysis_limit=100")
            sqlite.exec(databaseHandle, "PRAGMA optimize")
        }
    }
}

private fun SQLite.open(path: String, flags: Int) = LongArray(1).apply {
    openV2(path, flags, this)
}.first().also {
    check(it != NULL)
}.let(::newDatabaseHandle)

private fun SQLite.prepare(db: DatabaseHandle, sql: String) = LongArray(1).apply {
    prepareV2(db, sql, this)
}.first().also {
    check(it != NULL)
}.let(::newStatementHandle)

private fun SQLite.migrateToSQLCipher5(db: DatabaseHandle) {
    val statement = prepare(db, "PRAGMA cipher_migrate")
    try {
        if (step(statement) != SQL_ROW) {
            throwSQLException(SQL_ERROR, SQL_ERROR, "PRAGMA cipher_migrate did not return a result.", null)
        }
        val status = columnInt(statement, 0)
        if (status != SQL_OK) {
            throwSQLException(status, status, "PRAGMA cipher_migrate failed with result code $status.", null)
        }
    } finally {
        finalize(statement)
    }
}

private fun SQLPreparedStatement.bindArguments(args: Array<out Any?>) {
    require(parameterCount == args.size) {
        "Expected $parameterCount bind arguments but ${args.size} were provided."
    }
    args.forEachByPositionUntil(parameterCount) { arg, i ->
        bindArgument(i, arg)
    }
}

private fun SQLPreparedStatement.bindArgument(
    position: Int,
    arg: Any?
) = SQLBindStrategy.Universal.bind(this, position, arg)
