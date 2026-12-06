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

import com.bloomberg.selekt.commons.isNotEnglishLetter
import java.util.stream.Stream
import javax.annotation.concurrent.ThreadSafe
import kotlin.streams.asSequence

/**
 * @since 0.12.1
 */
internal enum class SQLStatementType(
    @JvmField
    val isPredictedWrite: Boolean = true,
    @JvmField
    val isTransactional: Boolean = false,
    @JvmField
    val aborts: Boolean = false,
    @JvmField
    val commits: Boolean = false,
    @JvmField
    val begins: Boolean = false
) {
    ABORT(aborts = true, isTransactional = true),
    ATTACH,
    BEGIN(begins = true, isTransactional = true),
    COMMIT(commits = true, isTransactional = true),
    DDL,
    OTHER,
    PRAGMA,
    SAVEPOINT(isTransactional = true),
    SELECT(false),
    UNPREPARED,
    UPDATE
}

private const val SUFFICIENT_SQL_PREFIX_LENGTH = 3
private const val ROLLBACK_TOKEN = "ROLLBACK"
private const val ONLY_BATCH_UPDATES = "Only batched updates are permitted."

// Keep token positions in primitive indices: classification must not depend on escape analysis
// eliminating a mutable cursor allocation when callers add synchronization or session wrappers.
private fun String.sqlTokenIndex(startIndex: Int): Int {
    var index = startIndex
    while (index < length) {
        index = when {
            startsWith("--", index) -> sqlLineCommentEnd(index + 2)
            startsWith("/*", index) -> sqlBlockCommentEnd(index + 2)
            this[index].isNotEnglishLetter() -> index + 1
            else -> return index
        }
    }
    return index
}

private fun String.sqlLineCommentEnd(startIndex: Int): Int {
    var index = startIndex
    while (index < length && this[index] != '\n' && this[index] != '\r') {
        ++index
    }
    return index
}

private fun String.sqlBlockCommentEnd(startIndex: Int): Int {
    val end = indexOf("*/", startIndex)
    return if (end < 0) { length } else { end + 2 }
}

private fun String.sqlTokenEquals(index: Int, token: String): Boolean {
    if (index > length - token.length) {
        return false
    }
    // Keywords contain ASCII capitals; Unicode case folds must not extend an ASCII token.
    var offset = 0
    while (offset < token.length) {
        val actual = this[index + offset]
        val expected = token[offset]
        if (actual != expected && actual.code != expected.code + ('a' - 'A')) {
            break
        }
        ++offset
    }
    val end = index + token.length
    return offset == token.length && (end == length || this[end].isNotEnglishLetter())
}

private fun String.resolveTransactionStatementType(index: Int): SQLStatementType? = when {
    sqlTokenEquals(index, "BEGIN") -> SQLStatementType.BEGIN
    sqlTokenEquals(index, "COMMIT") || sqlTokenEquals(index, "END") -> SQLStatementType.COMMIT
    sqlTokenEquals(index, ROLLBACK_TOKEN) -> if (isToClauseAfterOptionalTransaction(index + ROLLBACK_TOKEN.length)) {
        SQLStatementType.SAVEPOINT
    } else {
        SQLStatementType.ABORT
    }
    sqlTokenEquals(index, "SAVEPOINT") || sqlTokenEquals(index, "RELEASE") -> SQLStatementType.SAVEPOINT
    else -> null
}

private fun String.isToClauseAfterOptionalTransaction(afterRollback: Int): Boolean {
    var index = sqlTokenIndex(afterRollback)
    if (sqlTokenEquals(index, "TRANSACTION")) {
        index = sqlTokenIndex(index + "TRANSACTION".length)
    }
    return sqlTokenEquals(index, "TO")
}

@JvmSynthetic
internal fun String.isRollbackToSavepointClause(): Boolean {
    val index = sqlTokenIndex(0)
    return sqlTokenEquals(index, ROLLBACK_TOKEN) && isToClauseAfterOptionalTransaction(index + ROLLBACK_TOKEN.length)
}

@JvmSynthetic
internal fun String.resolvedSqlStatementType(): SQLStatementType {
    val firstTokenIndex = sqlTokenIndex(0)
    resolveTransactionStatementType(firstTokenIndex)?.let { return it }
    val sql = substring(firstTokenIndex)
    return if (sql.length < SUFFICIENT_SQL_PREFIX_LENGTH) {
        SQLStatementType.OTHER
    } else {
        sql.statementTypeFromPrefix()
    }
}

private fun String.statementTypeFromPrefix(): SQLStatementType = when (this[0].uppercaseChar()) {
    'S' -> statementTypeStartingWithS()
    'I', 'U' -> SQLStatementType.UPDATE
    'D' -> statementTypeStartingWithD()
    'R' -> statementTypeStartingWithR()
    'B' -> SQLStatementType.BEGIN
    'C' -> statementTypeStartingWithC()
    'E' -> statementTypeStartingWithE()
    'P' -> SQLStatementType.PRAGMA
    'A' -> statementTypeStartingWithA()
    else -> SQLStatementType.OTHER
}

private fun String.statementTypeStartingWithS(): SQLStatementType = when (this[1].uppercaseChar()) {
    'E' -> SQLStatementType.SELECT
    else -> SQLStatementType.OTHER // SAVEPOINT, ...
}

private fun String.statementTypeStartingWithD(): SQLStatementType = when (this[2].uppercaseChar()) {
    'L' -> SQLStatementType.UPDATE // DELETE
    'O' -> SQLStatementType.DDL
    'T' -> SQLStatementType.UNPREPARED // DETACH
    else -> SQLStatementType.OTHER
}

private fun String.statementTypeStartingWithR(): SQLStatementType = when (this[2].uppercaseChar()) {
    'L' -> rollbackStatementType()
    'P' -> SQLStatementType.UPDATE // REPLACE
    else -> SQLStatementType.OTHER
}

private fun String.rollbackStatementType(): SQLStatementType =
    if ('E' == this[1].uppercaseChar() || isRollbackToSavepointClause()) {
        SQLStatementType.OTHER // RELEASE, or ROLLBACK [TRANSACTION] TO savepoint
    } else {
        SQLStatementType.ABORT // ROLLBACK, ROLLBACK TRANSACTION
    }

private fun String.statementTypeStartingWithC(): SQLStatementType = when (this[1].uppercaseChar()) {
    'O' -> SQLStatementType.COMMIT
    'R' -> SQLStatementType.DDL // CREATE
    else -> SQLStatementType.OTHER
}

private fun String.statementTypeStartingWithE(): SQLStatementType = when (this[1].uppercaseChar()) {
    'N' -> SQLStatementType.COMMIT
    else -> SQLStatementType.OTHER
}

private fun String.statementTypeStartingWithA(): SQLStatementType = when (this[1].uppercaseChar()) {
    'L' -> SQLStatementType.DDL // ALTER
    'T' -> SQLStatementType.ATTACH
    'N' -> SQLStatementType.UNPREPARED
    else -> SQLStatementType.OTHER
}

@Suppress("Detekt.MethodOverloading")
@ThreadSafe
internal class SQLStatement private constructor(
    private val session: SQLSessionProvider,
    private val sql: String,
    private val statementType: SQLStatementType,
    private val args: Array<Any?>,
    private val asWrite: Boolean,
    override val isReadOnly: Boolean
) : ISQLStatement {
    private val namedParameters: Map<String, Int> by lazy { parseNamedParameters(sql) }

    @Suppress("Detekt.TooManyFunctions")
    companion object {
        fun execute(
            session: SQLSessionProvider,
            sql: String,
            statementType: SQLStatementType,
            bindArgs: Array<out Any?>
        ) = session().execute(statementType.isPredictedWrite, sql) {
            it.execute(sql, bindArgs)
        }

        fun execute(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Sequence<Array<out Any?>>
        ): Int {
            require(SQLStatementType.UPDATE === sql.resolvedSqlStatementType()) { ONLY_BATCH_UPDATES }
            return session().execute(true, sql) {
                it.executeBatchForChangedRowCount(sql, bindArgs)
            }
        }

        fun execute(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: List<Array<out Any?>>
        ): Int {
            require(SQLStatementType.UPDATE === sql.resolvedSqlStatementType()) { ONLY_BATCH_UPDATES }
            return session().execute(true, sql) {
                it.executeBatchForChangedRowCount(sql, bindArgs)
            }
        }

        fun execute(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Array<out Array<out Any?>>,
            fromIndex: Int = 0,
            toIndex: Int = bindArgs.size
        ): Int {
            require(SQLStatementType.UPDATE === sql.resolvedSqlStatementType()) { ONLY_BATCH_UPDATES }
            return session().execute(true, sql) {
                it.executeBatchForChangedRowCount(sql, bindArgs, fromIndex, toIndex)
            }
        }

        fun execute(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Iterable<Array<out Any?>>
        ): Int {
            require(SQLStatementType.UPDATE === sql.resolvedSqlStatementType()) { ONLY_BATCH_UPDATES }
            return session().execute(true, sql) {
                it.executeBatchForChangedRowCount(sql, bindArgs)
            }
        }

        fun executeRows(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Iterable<ParameterRow>
        ): Int {
            require(SQLStatementType.UPDATE === sql.resolvedSqlStatementType()) { ONLY_BATCH_UPDATES }
            return session().execute(true, sql) {
                it.executeBatchForChangedRowCountRows(sql, bindArgs)
            }
        }

        fun execute(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Stream<Array<out Any?>>
        ) = execute(session, sql, bindArgs.asSequence())

        fun executeForInt(
            session: SQLSessionProvider,
            sql: String,
            statementType: SQLStatementType,
            bindArgs: Array<out Any?>
        ) = session().execute(statementType.isPredictedWrite, sql) {
            it.executeForInt(sql, bindArgs)
        }

        fun executeForString(
            session: SQLSessionProvider,
            sql: String,
            statementType: SQLStatementType,
            bindArgs: Array<out Any?>
        ) = session().execute(statementType.isPredictedWrite, sql) {
            it.executeForString(sql, bindArgs)
        }

        fun executeInsert(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Array<out Any?>
        ) = session().execute(true, sql) {
            it.executeForLastInsertedRowId(sql, bindArgs)
        }

        fun executeUpdateDelete(
            session: SQLSessionProvider,
            sql: String,
            bindArgs: Array<out Any?>
        ) = session().execute(true, sql) {
            it.executeForChangedRowCount(sql, bindArgs)
        }

        fun compile(
            session: SQLSessionProvider,
            sql: String,
            statementType: SQLStatementType,
            bindArgs: Array<out Any?>?
        ): SQLStatement {
            return session().execute(statementType.isPredictedWrite, sql) {
                it.prepare(sql)
            }.run {
                @Suppress("UNCHECKED_CAST")
                SQLStatement(
                    session,
                    sql,
                    statementType,
                    bindArgs?.copyOfRange(0, parameterCount) as Array<Any?>? ?: arrayOfNulls<Any?>(parameterCount),
                    !(isReadOnly && !statementType.isPredictedWrite),
                    isReadOnly
                )
            }
        }
    }

    override fun bindBlob(index: Int, value: ByteArray) {
        bind(index, value)
    }

    override fun bindBlob(name: String, value: ByteArray) {
        bind(resolveParameterIndex(name), value)
    }

    override fun bindDouble(index: Int, value: Double) {
        bind(index, value)
    }

    override fun bindDouble(name: String, value: Double) {
        bind(resolveParameterIndex(name), value)
    }

    override fun bindInt(index: Int, value: Int) {
        bind(index, value)
    }

    override fun bindInt(name: String, value: Int) {
        bind(resolveParameterIndex(name), value)
    }

    override fun bindLong(index: Int, value: Long) {
        bind(index, value)
    }

    override fun bindLong(name: String, value: Long) {
        bind(resolveParameterIndex(name), value)
    }

    override fun bindNull(index: Int) {
        bind(index, null)
    }

    override fun bindNull(name: String) {
        bind(resolveParameterIndex(name), null)
    }

    override fun bindString(index: Int, value: String) {
        bind(index, value)
    }

    override fun bindString(name: String, value: String) {
        bind(resolveParameterIndex(name), value)
    }

    override fun clearBindings() {
        args.fill(null)
    }

    override fun close() {
        clearBindings()
    }

    override fun execute() {
        session().execute(asWrite, sql, statementType, Unit) { it.execute(sql, args) }
    }

    override fun executeInsert(): Long = session().execute(asWrite, sql, statementType, -1L) {
        it.executeForLastInsertedRowId(sql, args)
    }

    override fun executeUpdateDelete() = session().execute(asWrite, sql, statementType, 0) {
        it.executeForChangedRowCount(sql, args)
    }

    override fun simpleQueryForLong() = session().execute(asWrite, sql, statementType, -1L) {
        it.executeForLong(sql, args)
    }

    override fun simpleQueryForString() = session().execute(asWrite, sql, statementType, null) {
        it.executeForString(sql, args)
    }

    private fun bind(index: Int, value: Any?) {
        args[index - 1] = value
    }

    private fun resolveParameterIndex(name: String): Int =
        namedParameters[name] ?: throw IllegalArgumentException(
            "Named parameter '$name' not found in SQL. Available parameters: ${namedParameters.keys}"
        )
}

private val EMPTY_WRITABLE_STATEMENT_INFORMATION = SQLStatementInformation(false, 0, emptyArray(), emptyArray())

internal fun sqlStatementInformation(
    isReadOnly: Boolean,
    parameterCount: Int,
    columnNames: Array<out String>,
    columnMetadata: Array<out ColumnMetadata>
): SQLStatementInformation {
    val isEmpty = parameterCount == 0 && columnNames.isEmpty() && columnMetadata.isEmpty()
    // Keep this distinct from SQLQuery's empty transaction marker, which is compared by identity.
    return if (!isReadOnly && isEmpty) {
        EMPTY_WRITABLE_STATEMENT_INFORMATION
    } else {
        SQLStatementInformation(isReadOnly, parameterCount, columnNames, columnMetadata)
    }
}

@Suppress("UseDataClass")
internal class SQLStatementInformation(
    val isReadOnly: Boolean,
    val parameterCount: Int,
    val columnNames: Array<out String>,
    val columnMetadata: Array<out ColumnMetadata>
)
