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

import com.bloomberg.selekt.annotations.TrustedSql
import com.bloomberg.selekt.commons.ManagedStringBuilder
import com.bloomberg.selekt.commons.forUntil
import com.bloomberg.selekt.exceptions.SelektSQLException
import com.bloomberg.selekt.pools.Priority
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.lang.StringBuilder
import java.util.stream.Stream
import javax.annotation.concurrent.ThreadSafe

private val allowedPragmaKeys = SQLitePragma.entries.map(SQLitePragma::key).toSet()

private val safePragmaKeyPattern = Regex(
    """^(?:([a-zA-Z_][a-zA-Z0-9_]*|"(?:[^"\x00]|"")*")\.)?""" +
        """([a-zA-Z_][a-zA-Z0-9_]*)(?:\(([+-]?[0-9]+|[a-zA-Z_][a-zA-Z0-9_]*)\))?$"""
)

private fun canonicalPragmaKey(key: String, allowArgument: Boolean): String {
    val match = requireNotNull(safePragmaKeyPattern.matchEntire(key)) {
        "Invalid pragma key: '$key'. Use SQLitePragma enum for type-safe access."
    }
    val (schema, uncanonicalisedBaseKey, argument) = match.destructured
    require(allowArgument || argument.isEmpty()) {
        "Pragma key must not contain an argument when a separate value is supplied: '$key'."
    }
    val baseKey = uncanonicalisedBaseKey.lowercase()
    require(baseKey in allowedPragmaKeys) {
        "Unknown pragma key: '$baseKey'. Use SQLitePragma enum for type-safe access."
    }
    return buildString(key.length) {
        if (schema.isNotEmpty()) {
            append(schema).append('.')
        }
        append(baseKey)
        if (argument.isNotEmpty()) {
            append('(').append(argument).append(')')
        }
    }
}

private val safePragmaValuePattern = Regex("^[a-zA-Z0-9_.+-]+$")

private fun requireSafePragmaValue(value: Any) {
    value.toString().let {
        require(it.isNotEmpty() && safePragmaValuePattern.matches(it)) {
            "Invalid pragma value: '$it'. Must contain only alphanumeric characters, dots, underscores, plus, or minus."
        }
    }
}

private val EMPTY_ARRAY = emptyArray<Any?>()

/**
 * @since 0.12.1
 */
private object SharedSqlBuilder {
    private val threadLocal = object : ThreadLocal<ManagedStringBuilder>() {
        override fun initialValue() = ManagedStringBuilder()
    }

    inline fun <T> use(block: StringBuilder.() -> T) = threadLocal.get().use { block(this) }
}

/**
 * The use of ThreadLocal underpins [SQLDatabase]'s thread-safety.
 *
 * A thread selects one session per database instance, and each physical connection is borrowed exclusively.
 * A session can retain a reader for an open cursor while a write operation borrows the primary connection.
 * Thread-local sessions confine these leases to the calling thread; callers using explicitly owned sessions must
 * serialize access.
 *
 * Parameters marked [TrustedSql] become part of SQL syntax. They must contain only application-controlled SQL; pass
 * external values through the corresponding bind-argument parameters.
 *
 * This is the same strategy Google employs in the Android SDK.
 *
 * @see <a href="https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/database/sqlite/SQLiteDatabase.java">Android's SQLiteDatabase</a>
 */
@Suppress("Detekt.LargeClass", "Detekt.MethodOverloading", "Detekt.TooManyFunctions")
@ThreadSafe
class SQLDatabase(
    val path: String,
    private val sqlite: SQLite,
    configuration: DatabaseConfiguration,
    key: DatabaseKey?,
    random: IRandom = CommonThreadLocalRandom
) : IDatabase, SharedCloseable() {
    private val connectionFactory: SQLConnectionFactory
    private val connectionPool: SQLExecutorPool
    private val session: ThreadLocalSession
    private val cursorWindowSize = configuration.cursorWindowSize.takeUnless {
        it == DatabaseConfiguration.PLATFORM_DEFAULT_CURSOR_WINDOW_SIZE
    } ?: sqlite.defaultCursorWindowSize
    private val cursorWindowByteSize = configuration.cursorWindowByteSize.takeUnless {
        it == DatabaseConfiguration.PLATFORM_DEFAULT_CURSOR_WINDOW_BYTE_SIZE
    } ?: sqlite.defaultCursorWindowByteSize

    init {
        key?.retain()
        val (pool, factory) = try {
            openConnectionPool(path, sqlite, configuration, random, key)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            key?.release()
            throw e
        }
        connectionPool = pool
        connectionFactory = factory
        session = ThreadLocalSession(connectionPool, configuration.useNativeTransactionListeners)
    }

    companion object {
        @Deprecated(
            "Prefer the DatabaseKey constructor.",
            ReplaceWith("SQLDatabase(path, sqlite, configuration, sqlite.newKey(key), random)")
        )
        operator fun invoke(
            path: String,
            sqlite: SQLite,
            configuration: DatabaseConfiguration,
            key: ByteArray?,
            random: IRandom = CommonThreadLocalRandom
        ): SQLDatabase = key?.let(sqlite::newKey).use { databaseKey ->
            SQLDatabase(path, sqlite, configuration, databaseKey, random)
        }
    }

    /**
     * Opens an explicitly owned session with callbacks for coordinating its lifecycle with an external owner.
     * The returned session is not thread-safe and must be closed when no longer needed.
     *
     * @param beforePrimaryConnectionAccess invoked before waiting for the primary connection.
     * @param onTransactionStateChanged invoked at successful primary-connection transaction begin and subsequent end.
     */
    @JvmSynthetic
    fun openSession(
        beforePrimaryConnectionAccess: () -> Unit,
        onTransactionStateChanged: (Boolean) -> Unit
    ): SQLDatabaseSession {
        retain()
        return SQLDatabaseSession(
            this,
            session.newSession(beforePrimaryConnectionAccess, onTransactionStateChanged)
        )
    }

    internal fun <T> withSession(
        explicitSession: SQLSession,
        block: SQLDatabase.() -> T
    ): T = pledge {
        session.withSession(explicitSession) {
            block(this)
        }
    }

    internal fun isSessionActive(explicitSession: SQLSession): Boolean = session.isOverriddenBy(explicitSession)

    override val inTransaction: Boolean
        get() = session().inTransaction

    val isCurrentThreadSessionActive: Boolean
        get() = session().hasObject

    fun batch(@TrustedSql sql: String, bindArgs: Sequence<Array<out Any?>>): Int = transact {
        SQLStatement.execute(session, sql, bindArgs)
    }

    fun batch(@TrustedSql sql: String, bindArgs: List<Array<out Any?>>): Int = transact {
        SQLStatement.execute(session, sql, bindArgs)
    }

    fun batch(
        @TrustedSql sql: String,
        bindArgs: Array<out Array<out Any?>>,
        fromIndex: Int = 0,
        toIndex: Int = bindArgs.size
    ): Int = transact {
        SQLStatement.execute(session, sql, bindArgs, fromIndex, toIndex)
    }

    fun batch(@TrustedSql sql: String, bindArgs: Iterable<Array<out Any?>>): Int = transact {
        SQLStatement.execute(session, sql, bindArgs)
    }

    fun batchRows(@TrustedSql sql: String, bindArgs: Iterable<ParameterRow>): Int = transact {
        SQLStatement.executeRows(session, sql, bindArgs)
    }

    /** Executes an INSERT and captures its affected-row count and row ID before releasing the primary connection. */
    fun executeInsertWithResult(
        @TrustedSql sql: String,
        bindArgs: Array<out Any?> = EMPTY_ARRAY
    ): SQLInsertResult = pledge {
        session().execute(true, sql) { it.executeForInsertResult(sql, bindArgs) }
    }

    /** Counterpart of [executeInsertWithResult] that binds a [ParameterRow] without materializing an array. */
    @JvmSynthetic
    fun executeInsertWithResult(@TrustedSql sql: String, bindArgs: ParameterRow): SQLInsertResult = pledge {
        session().execute(true, sql) { it.executeForInsertResult(sql, bindArgs) }
    }

    @JvmSynthetic
    fun executePreparedInsert(@TrustedSql sql: String, bindArgs: ParameterRow): Long = pledge {
        session().execute(true, sql) {
            it.executeForLastInsertedRowId(sql, bindArgs)
        }
    }

    @JvmSynthetic
    fun executePreparedUpdateDelete(@TrustedSql sql: String, bindArgs: ParameterRow): Int = pledge {
        session().execute(true, sql) {
            it.executeForChangedRowCount(sql, bindArgs)
        }
    }

    fun batch(@TrustedSql sql: String, bindArgs: Stream<Array<out Any?>>): Int = transact {
        SQLStatement.execute(session, sql, bindArgs)
    }

    /**
     * Inserts rowid-table rows and writes their BLOB values incrementally with bounded memory.
     *
     * The input streams remain owned by the caller. See [StreamingBlobBatch] for the required SQL
     * shape and schema constraints.
     */
    fun insertBlobs(batch: StreamingBlobBatch, rows: Iterable<StreamingBlobRow>): Int =
        insertBlobsInternal(batch, rows, null)

    /**
     * Cancellable counterpart of [insertBlobs].
     */
    fun insertBlobs(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal
    ): Int = withCancellationSignal(cancellationSignal, primary = true) {
        insertBlobsInternal(batch, rows, cancellationSignal)
    }

    private fun insertBlobsInternal(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal?
    ): Int = transact {
        session().execute(true, batch.insertSql) {
            it.executeStreamingBlobBatch(batch, rows, cancellationSignal)
        }
    }

    override fun beginDeferredTransaction() = pledge { session().beginDeferredTransaction() }

    override fun beginDeferredTransactionWithListener(listener: SQLTransactionListener) = pledge {
        session().beginDeferredTransactionWithListener(listener)
    }

    override fun beginExclusiveTransaction() = pledge { session().beginExclusiveTransaction() }

    override fun beginExclusiveTransactionWithListener(listener: SQLTransactionListener) = pledge {
        session().beginExclusiveTransactionWithListener(listener)
    }

    override fun beginImmediateTransaction() = pledge { session().beginImmediateTransaction() }

    override fun beginImmediateTransactionWithListener(listener: SQLTransactionListener) = pledge {
        session().beginImmediateTransactionWithListener(listener)
    }

    override fun compileStatement(@TrustedSql sql: String, bindArgs: Array<out Any?>?) = compileStatement(
        sql,
        sql.resolvedSqlStatementType(),
        bindArgs
    )

    private fun compileStatement(
        sql: String,
        sqlStatementType: SQLStatementType,
        bindArgs: Array<out Any?>?
    ): ISQLStatement = pledge {
        SQLStatement.compile(session.freeze(), sql, sqlStatementType, bindArgs)
    }

    fun prepare(@TrustedSql sql: String): ISQLRawStatement = pledge {
        SQLRawStatement.prepare(session(), sql)
    }

    override fun delete(
        table: String,
        @TrustedSql whereClause: String,
        whereArgs: Array<out Any?>
    ) = pledge {
        SharedSqlBuilder.use {
            append("DELETE FROM ").appendQualifiedIdentifier(table)
            if (whereClause.isNotEmpty()) { append(" WHERE ").append(whereClause) }
            SQLStatement.executeUpdateDelete(session, toString(), whereArgs)
        }
    }

    override fun endTransaction(): Unit = pledge { session().endTransaction() }

    fun databaseConfig(op: Int, value: Int): Unit = pledge {
        session().execute(false) { executor ->
            executor.databaseConfig(op, value)
        }
    }

    override fun exec(@TrustedSql sql: String, bindArgs: Array<out Any?>?): Unit = pledge {
        compileStatement(
            sql,
            sql.resolvedSqlStatementType(),
            bindArgs
        ).execute()
    }

    /** Enables or disables foreign-key enforcement on this thread's session connection. */
    @JvmSynthetic
    fun configureForeignKeys(enabled: Boolean): Unit = pledge {
        session().execute(true) { executor ->
            executor.execute("PRAGMA foreign_keys = ${if (enabled) { 1 } else { 0 } }")
        }
    }

    fun <T> execute(readOnly: Boolean, block: SQLDatabase.() -> T) = pledge {
        session().execute(readOnly) { block() }
    }

    override fun insert(
        table: String,
        values: IContentValues,
        conflictAlgorithm: IConflictAlgorithm
    ) = pledge {
        require(!values.isEmpty) { "Empty initial values." }
        SharedSqlBuilder.use {
            append("INSERT")
                .append(conflictAlgorithm.sql)
                .append("INTO ")
                .appendQualifiedIdentifier(table)
                .append('(')
            val iterator = values.entrySet.iterator()
            val bindArgs = Array(values.size) {
                if (it > 0) { append(',') }
                iterator.next().run {
                    appendIdentifier(key)
                    value
                }
            }
            append(") VALUES (?")
                .apply { repeat(bindArgs.size - 1) { append(",?") } }
                .append(')')
            SQLStatement.executeInsert(session, toString(), bindArgs)
        }
    }

    /**
     * Interrupts all database connections managed by this database. This causes any pending database operations on those
     * connections to abort and return at the earliest opportunity. This method is safe to call from any thread.
     *
     * @see <a href="https://www.sqlite.org/c3ref/interrupt.html">sqlite3_interrupt</a>
     */
    fun interrupt() {
        connectionFactory.interrupt()
    }

    /**
     * Returns true if any database connection managed by this database has been interrupted and has not yet completed.
     * This method is safe to call from any thread.
     *
     * @see <a href="https://www.sqlite.org/c3ref/interrupt.html">sqlite3_is_interrupted</a>
     */
    val isInterrupted: Boolean
        get() = connectionFactory.isInterrupted

    /**
     * Registers a progress handler that is invoked periodically during long-running SQL statements on all database
     * connections managed by this database. If the handler returns non-zero, the operation is interrupted.
     *
     * @param instructionCount approximate number of virtual machine instructions between invocations of the handler.
     * @param handler the progress handler, or null to clear the handler.
     * @see <a href="https://www.sqlite.org/c3ref/progress_handler.html">sqlite3_progress_handler</a>
     */
    fun setProgressHandler(instructionCount: Int, handler: SQLProgressHandler?) {
        connectionFactory.setProgressHandler(instructionCount, handler)
    }

    fun pragma(pragma: SQLitePragma) = pragma(pragma.key)

    fun pragma(pragma: SQLitePragma, value: Any) = pragma(pragma.key, value)

    fun pragma(key: String) = pledge {
        val canonicalKey = canonicalPragmaKey(key, allowArgument = true)
        checkNotNull(SQLStatement.executeForString(
            session,
            "PRAGMA $canonicalKey",
            SQLStatementType.PRAGMA,
            EMPTY_ARRAY
        ))
    }

    fun pragma(key: String, value: Any) = pledge {
        val canonicalKey = canonicalPragmaKey(key, allowArgument = false)
        requireSafePragmaValue(value)
        SQLStatement.executeForString(session, "PRAGMA $canonicalKey=$value", SQLStatementType.PRAGMA, EMPTY_ARRAY)
    }

    override fun query(
        distinct: Boolean,
        @TrustedSql table: String,
        @TrustedSql columns: Array<out String>,
        @TrustedSql selection: String,
        selectionArgs: Array<out Any?>,
        @TrustedSql groupBy: String?,
        @TrustedSql having: String?,
        @TrustedSql orderBy: String?,
        limit: Int?
    ) = SharedSqlBuilder.use {
        selectColumns(columns, distinct)
            .fromTable(table)
            .where(selection)
            .groupBy(groupBy)
            .having(having)
            .orderBy(orderBy)
            .limit(limit)
            .toString()
            .let { query(SQLQuery.create(session.freeze(), it, SQLStatementType.SELECT, selectionArgs)) }
    }

    override fun query(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>
    ): ICursor = query(SQLQuery.create(session.freeze(), sql, sql.resolvedSqlStatementType(), selectionArgs))

    override fun query(query: ISQLQuery): ICursor = query(
        SQLQuery.create(
            session.freeze(),
            query.sql,
            query.sql.resolvedSqlStatementType(),
            query.argCount
        ).also(query::bindTo)
    )

    /**
     * Executes a cancellable query. If the [cancellationSignal] is cancelled from another thread, the query will be
     * aborted at the earliest opportunity and an [OperationCancelledException] will be thrown.
     *
     * @throws OperationCancelledException if the operation was cancelled.
     */
    @Suppress("Detekt.LongParameterList")
    fun query(
        distinct: Boolean,
        @TrustedSql table: String,
        @TrustedSql columns: Array<out String>,
        @TrustedSql selection: String,
        selectionArgs: Array<out Any?>,
        @TrustedSql groupBy: String?,
        @TrustedSql having: String?,
        @TrustedSql orderBy: String?,
        limit: Int?,
        cancellationSignal: CancellationSignal
    ): ICursor = SharedSqlBuilder.use {
        selectColumns(columns, distinct)
            .fromTable(table)
            .where(selection)
            .groupBy(groupBy)
            .having(having)
            .orderBy(orderBy)
            .limit(limit)
            .toString()
            .let {
                query(
                    SQLQuery.create(session.freeze(), it, SQLStatementType.SELECT, selectionArgs),
                    cancellationSignal
                )
            }
    }

    /**
     * Executes a cancellable query. If the [cancellationSignal] is cancelled from another thread, the query will be
     * aborted at the earliest opportunity and an [OperationCancelledException] will be thrown.
     *
     * @param sql the SQL query.
     * @param selectionArgs arguments to bind.
     * @param cancellationSignal signal to cancel the query.
     * @throws OperationCancelledException if the operation was cancelled.
     */
    fun query(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>,
        cancellationSignal: CancellationSignal
    ): ICursor = query(
        SQLQuery.create(session.freeze(), sql, sql.resolvedSqlStatementType(), selectionArgs),
        cancellationSignal
    )

    /**
     * Executes a cancellable query while stepping no more than [maximumRows].
     *
     * Unlike a SQL `LIMIT` rewrite, this applies to the outer result independently of SQL syntax.
     */
    @JvmSynthetic
    fun queryUpTo(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>,
        maximumRows: Int,
        cancellationSignal: CancellationSignal
    ): ICursor {
        require(maximumRows > 0) { "Maximum rows must be positive." }
        return withCancellationSignal(cancellationSignal) {
            queryUpTo(SQLQuery.create(session.freeze(), sql, sql.resolvedSqlStatementType(), selectionArgs), maximumRows)
        }
    }

    @JvmSynthetic
    fun queryUpTo(
        @TrustedSql sql: String,
        bindArgs: ParameterRow,
        maximumRows: Int,
        cancellationSignal: CancellationSignal
    ): ICursor {
        require(maximumRows > 0) { "Maximum rows must be positive." }
        return withCancellationSignal(cancellationSignal) {
            val result = session().execute(false, sql) {
                it.executeForCursorWindow(
                    sql,
                    bindArgs,
                    windowSize = maximumRows,
                    countAllRows = false,
                    windowByteSize = cursorWindowByteSize
                )
            }
            WindowedCursor(
                result.columnNames,
                result.page.copy(count = result.page.window.numberOfRows()),
                columnMetadata = result.columnMetadata
            )
        }
    }

    @JvmSynthetic
    fun query(
        @TrustedSql sql: String,
        bindArgs: ParameterRow,
        cancellationSignal: CancellationSignal
    ): ICursor = query(
        SQLQuery.create(session.freeze(), sql, sql.resolvedSqlStatementType(), bindArgs),
        cancellationSignal
    )

    /**
     * Executes a cancellable query. If the [cancellationSignal] is cancelled from another thread, the query will be
     * aborted at the earliest opportunity and an [OperationCancelledException] will be thrown.
     *
     * @param query the query to execute.
     * @param cancellationSignal signal to cancel the query.
     * @throws OperationCancelledException if the operation was cancelled.
     */
    fun query(
        query: ISQLQuery,
        cancellationSignal: CancellationSignal
    ): ICursor = query(
        SQLQuery.create(
            session.freeze(),
            query.sql,
            query.sql.resolvedSqlStatementType(),
            query.argCount
        ).also(query::bindTo),
        cancellationSignal
    )

    /**
     * Retains the primary connection while [block] runs and until any returned streaming cursor is closed.
     * An existing reader cursor keeps its own lease when an auto-commit operation acquires the primary connection.
     * Active transactions continue using their retained connection.
     */
    @JvmSynthetic
    fun <T> withPrimaryConnection(block: SQLDatabase.() -> T): T = pledge {
        session().execute(primary = true) { block() }
    }

    fun <T> withCancellationSignal(
        cancellationSignal: CancellationSignal,
        primary: Boolean = false,
        block: SQLDatabase.() -> T
    ): T = pledge {
        cancellationSignal.throwIfCancelled()
        session().execute(primary) { executor ->
            executor.setProgressHandler(cancellationSignal.instructionCount, cancellationSignal)
            try {
                block()
            } catch (@Suppress("Detekt.TooGenericExceptionCaught") e: Exception) {
                if (cancellationSignal.isCancelled &&
                    (e as? SelektSQLException)?.code == SQL_INTERRUPT
                ) {
                    throw OperationCancelledException("Operation was cancelled.")
                }
                throw e
            } finally {
                executor.setProgressHandler(0, null)
            }
        }
    }

    @Suppress("Detekt.LongParameterList")
    fun readFromBlob(
        table: String,
        column: String,
        row: Long,
        offset: Int,
        limit: Int,
        stream: OutputStream
    ) = readFromBlob("main", table, column, row, offset, limit, stream)

    @Suppress("Detekt.LongParameterList")
    fun readFromBlob(
        name: String,
        table: String,
        column: String,
        row: Long,
        offset: Int,
        limit: Int,
        stream: OutputStream
    ): Unit = execute(true) {
        blob(name, table, column, row, true).use { b ->
            b.inputStream(offset, limit).use { it.copyTo(stream) }
        }
    }

    fun releaseMemory(priority: Priority) {
        connectionPool.clear(priority)
    }

    override fun setTransactionSuccessful() = pledge { session().setTransactionSuccessful() }

    fun sizeOfBlob(
        table: String,
        column: String,
        row: Long
    ) = sizeOfBlob("main", table, column, row)

    fun sizeOfBlob(
        name: String,
        table: String,
        column: String,
        row: Long
    ) = execute(true) {
        blob(name, table, column, row, true).use {
            it.size
        }
    }

    fun <T> transact(
        transactionMode: SQLiteTransactionMode = SQLiteTransactionMode.EXCLUSIVE,
        block: SQLDatabase.() -> T
    ) = transact(this, transactionMode, block)

    fun <D, T> transact(
        database: D,
        transactionMode: SQLiteTransactionMode,
        block: D.() -> T
    ): T = pledge {
        val session = session()
        sqlite.withScopedArena {
            when (transactionMode) {
                SQLiteTransactionMode.DEFERRED -> session.beginDeferredTransaction()
                SQLiteTransactionMode.EXCLUSIVE -> session.beginExclusiveTransaction()
                SQLiteTransactionMode.IMMEDIATE -> session.beginImmediateTransaction()
            }
            try {
                block(database).also { session.setTransactionSuccessful() }
            } finally {
                session.endTransaction()
            }
        }
    }

    fun <T> transact(
        listener: SQLTransactionListener,
        transactionMode: SQLiteTransactionMode = SQLiteTransactionMode.EXCLUSIVE,
        block: SQLDatabase.() -> T
    ): T = pledge {
        val session = session()
        sqlite.withScopedArena {
            when (transactionMode) {
                SQLiteTransactionMode.DEFERRED -> session.beginDeferredTransaction()
                SQLiteTransactionMode.EXCLUSIVE -> session.beginExclusiveTransactionWithListener(listener)
                SQLiteTransactionMode.IMMEDIATE -> session.beginImmediateTransactionWithListener(listener)
            }
            try {
                block(this@SQLDatabase).also { session.setTransactionSuccessful() }
            } finally {
                session.endTransaction()
            }
        }
    }

    override fun update(
        table: String,
        values: IContentValues,
        @TrustedSql whereClause: String,
        whereArgs: Array<out Any?>,
        conflictAlgorithm: IConflictAlgorithm
    ) = pledge {
        require(!values.isEmpty) { "Empty values." }
        val valuesSize = values.size
        val iterator = values.entrySet.iterator()
        SharedSqlBuilder.use {
            append("UPDATE")
                .append(conflictAlgorithm.sql)
                .appendQualifiedIdentifier(table)
                .append(" SET ")
            val bindArgs = Array(valuesSize + whereArgs.size) {
                if (it < valuesSize) {
                    if (it > 0) { append(',') }
                    iterator.next().run {
                        appendIdentifier(key).append("=?")
                        value
                    }
                } else {
                    whereArgs[it - valuesSize]
                }
            }
            if (whereClause.isNotEmpty()) {
                append(" WHERE ").append(whereClause)
            }
            SQLStatement.executeUpdateDelete(session, toString(), bindArgs)
        }
    }


    override fun upsert(
        table: String,
        insertValues: IContentValues,
        columns: Array<out String>,
        updateValues: IContentValues
    ) = pledge {
        require(!insertValues.isEmpty) { "Empty initial values." }
        require(columns.isNotEmpty()) { "Empty conflicting columns." }
        require(!updateValues.isEmpty) { "Empty update values." }
        val updateSize = updateValues.size
        val bindArgs = arrayOfNulls<Any?>(insertValues.size + updateSize)
        SharedSqlBuilder.use {
            append("INSERT INTO ")
                .appendQualifiedIdentifier(table)
                .append('(')
            val insertIterator = insertValues.entrySet.iterator()
            insertIterator.next().apply {
                appendIdentifier(key)
                bindArgs[0] = value
            }
            1.forUntil(insertValues.size) {
                append(',')
                insertIterator.next().run {
                    appendIdentifier(key)
                    bindArgs[it] = value
                }
            }
            append(") VALUES (?")
                .apply { repeat(insertValues.size - 1) { append(",?") } }
                .append(") ON CONFLICT (")
                .appendIdentifier(columns.first())
            1.forUntil(columns.size) {
                append(',').appendIdentifier(columns[it])
            }
            append(") DO UPDATE SET ")
            val updateIterator = updateValues.entrySet.iterator()
            updateIterator.next().run {
                appendIdentifier(key).append("=?")
                bindArgs[insertValues.size] = value
            }
            1.forUntil(updateSize) {
                append(',')
                updateIterator.next().run {
                    appendIdentifier(key).append("=?")
                    bindArgs[insertValues.size + it] = value
                }
            }
            SQLStatement.executeInsert(session, toString(), bindArgs)
        }
    }

    override var version: Int
        get() = pledge {
            SQLStatement.executeForInt(
                session,
                "PRAGMA user_version",
                SQLStatementType.PRAGMA,
                EMPTY_ARRAY
            )
        }
        set(value) = pledge {
            SQLStatement.execute(
                session,
                "PRAGMA user_version=$value",
                SQLStatementType.PRAGMA,
                EMPTY_ARRAY
            )
        }

    fun writeToBlob(
        table: String,
        column: String,
        row: Long,
        offset: Int,
        stream: InputStream
    ) = writeToBlob("main", table, column, row, offset, stream)

    @Suppress("Detekt.LongParameterList")
    fun writeToBlob(
        name: String,
        table: String,
        column: String,
        row: Long,
        offset: Int,
        stream: InputStream
    ): Unit = transact {
        blob(name, table, column, row, false).use { b ->
            b.outputStream(offset).use(stream::copyTo)
        }
    }

    override fun yieldTransaction() = pledge {
        session().yieldTransaction()
    }

    override fun yieldTransaction(pauseMillis: Long) = pledge {
        session().yieldTransaction(pauseMillis)
    }

    fun setSavepoint(name: String? = null): String = pledge {
        session().setSavepoint(name)
    }

    fun rollbackToSavepoint(name: String) = pledge {
        session().rollbackToSavepoint(name)
    }

    fun releaseSavepoint(name: String) = pledge {
        session().releaseSavepoint(name)
    }

    override fun onReleased() {
        connectionPool.close()
    }

    private fun blob(
        name: String,
        table: String,
        column: String,
        row: Long,
        readOnly: Boolean
    ) = pledge {
        session().blob(name, table, column, row, readOnly)
    }

    private fun query(query: SQLQuery, cancellationSignal: CancellationSignal? = null): ICursor =
        cursorOperation(cancellationSignal) {
            val (information, page) = query.fill(cursorWindowSize, cursorWindowByteSize)
            WindowedCursor(
                information.columnNames,
                page,
                query::close,
                information.columnMetadata
            ) { startPosition ->
                cursorOperation(cancellationSignal) {
                    query.fillWindow(startPosition, cursorWindowSize, cursorWindowByteSize).second
                }
            }
        }

    private fun <T> cursorOperation(cancellationSignal: CancellationSignal?, block: () -> T): T =
        if (cancellationSignal == null) {
            pledge { block() }
        } else {
            withCancellationSignal(cancellationSignal) {
                block()
            }
        }

    private fun queryUpTo(query: SQLQuery, maximumRows: Int): ICursor = pledge {
        val (information, page) = query.fillUpTo(maximumRows, cursorWindowByteSize)
        WindowedCursor(information.columnNames, page, columnMetadata = information.columnMetadata)
    }

    /**
     * Returns a forward-only streaming [ICursor] backed by a [ForwardCursor].
     * The caller **must** close the returned cursor to release the underlying prepared statement
     * back to the connection's cache and to release the session's connection back to the pool.
     */
    fun queryForwardOnly(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>
    ): ICursor = pledge {
        session().executeForForwardCursor(sql, selectionArgs)
    }

    /**
     * Cancellable counterpart of [queryForwardOnly].
     *
     * @since 0.35.0
     */
    fun queryForwardOnly(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>,
        cancellationSignal: CancellationSignal
    ): ICursor = pledge {
        cancellationSignal.throwIfCancelled()
        session().executeForForwardCursorWithSignal(sql, selectionArgs, cancellationSignal)
    }

    @JvmSynthetic
    fun queryForwardOnly(
        @TrustedSql sql: String,
        bindArgs: ParameterRow,
        cancellationSignal: CancellationSignal
    ): ICursor = pledge {
        cancellationSignal.throwIfCancelled()
        session().executeForForwardCursorWithSignal(sql, bindArgs, cancellationSignal)
    }
}

interface IDatabase : IReadableDatabase, ISQLTransactor {
    fun compileStatement(@TrustedSql sql: String, bindArgs: Array<out Any?>? = null): ISQLStatement

    fun delete(
        table: String,
        @TrustedSql whereClause: String,
        whereArgs: Array<out Any?>
    ): Int

    fun exec(@TrustedSql sql: String, bindArgs: Array<out Any?>? = null)

    fun insert(
        table: String,
        values: IContentValues,
        conflictAlgorithm: IConflictAlgorithm
    ): Long

    fun update(
        table: String,
        values: IContentValues,
        @TrustedSql whereClause: String,
        whereArgs: Array<out Any?>,
        conflictAlgorithm: IConflictAlgorithm
    ): Int


    fun upsert(
        table: String,
        insertValues: IContentValues,
        columns: Array<out String>,
        updateValues: IContentValues
    ): Long

    var version: Int
}

interface IReadableDatabase : Closeable {
    fun isOpen(): Boolean

    @Suppress("Detekt.LongParameterList")
    fun query(
        distinct: Boolean,
        @TrustedSql table: String,
        @TrustedSql columns: Array<out String>,
        @TrustedSql selection: String,
        selectionArgs: Array<out Any?>,
        @TrustedSql groupBy: String?,
        @TrustedSql having: String?,
        @TrustedSql orderBy: String?,
        limit: Int?
    ): ICursor

    fun query(
        @TrustedSql sql: String,
        selectionArgs: Array<out Any?>
    ): ICursor

    fun query(query: ISQLQuery): ICursor
}
