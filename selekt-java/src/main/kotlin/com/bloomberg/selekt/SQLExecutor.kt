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

private val EMPTY_ARRAY = emptyArray<Any?>()

/**
 * @since 0.12.1
 */
@Suppress("Detekt.ComplexInterface", "Detekt.LongParameterList", "Detekt.TooManyFunctions")
internal interface SQLExecutor : BatchSQLExecutor {
    val isAutoCommit: Boolean

    /**
     * True if and only if the executor can execute only read-only SQL statements.
     *
     * @see <a href="https://www.sqlite.org/c3ref/db_readonly.html">SQLite's db_readonly</a>
     */
    val isReadOnly: Boolean

    fun checkpoint(name: String? = null, mode: SQLCheckpointMode = SQLCheckpointMode.PASSIVE)

    fun databaseConfig(op: Int, value: Int)

    fun execute(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): Int

    fun executeForBlob(
        name: String,
        table: String,
        column: String,
        row: Long
    ): SQLBlob

    fun executeForChangedRowCount(
        sql: String,
        bindArgs: Array<out Any?> = EMPTY_ARRAY
    ): Int

    fun executeForChangedRowCount(sql: String, bindArgs: ParameterRow): Int

    fun executeForCursorWindow(
        sql: String,
        bindArgs: Array<out Any?>,
        startPosition: Int = 0,
        windowSize: Int = Int.MAX_VALUE,
        countAllRows: Boolean = true,
        windowByteSize: Int = DatabaseConfiguration.JVM_DEFAULT_CURSOR_WINDOW_BYTE_SIZE
    ): CursorWindowPage

    fun executeForCursorWindow(
        sql: String,
        bindArgs: ParameterRow,
        startPosition: Int = 0,
        windowSize: Int = Int.MAX_VALUE,
        countAllRows: Boolean = true,
        windowByteSize: Int = DatabaseConfiguration.JVM_DEFAULT_CURSOR_WINDOW_BYTE_SIZE
    ): PreparedCursorWindow

    fun executeForForwardCursor(
        sql: String,
        bindArgs: Array<out Any?>,
        additionalOnClose: (() -> Unit)? = null
    ): ForwardCursor

    fun executeForForwardCursor(
        sql: String,
        bindArgs: ParameterRow,
        additionalOnClose: (() -> Unit)? = null
    ): ForwardCursor

    fun executeForInsertResult(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): SQLInsertResult

    fun executeForInsertResult(sql: String, bindArgs: ParameterRow): SQLInsertResult

    fun executeForLastInsertedRowId(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): Long

    fun executeForLastInsertedRowId(sql: String, bindArgs: ParameterRow): Long

    fun executeForInt(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): Int

    fun executeForLong(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): Long

    fun executeForString(sql: String, bindArgs: Array<out Any?> = EMPTY_ARRAY): String?

    fun executeStreamingBlobBatch(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal?
    ): Int

    fun executeWithRetry(sql: String): Int

    fun prepare(sql: String): SQLStatementInformation

    fun prepareForRawStatement(sql: String): SQLPreparedStatement

    fun releaseRawStatement(statement: SQLPreparedStatement)

    fun setTransactionListener(listener: SQLTransactionListener?)
}

@Suppress("Detekt.UseDataClass")
internal class PreparedCursorWindow(
    val columnNames: Array<out String>,
    val columnMetadata: Array<out ColumnMetadata>,
    val page: CursorWindowPage
)
