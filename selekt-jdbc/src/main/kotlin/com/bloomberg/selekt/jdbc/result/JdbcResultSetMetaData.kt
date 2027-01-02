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

package com.bloomberg.selekt.jdbc.result

import com.bloomberg.selekt.ColumnType
import com.bloomberg.selekt.ICursor
import com.bloomberg.selekt.jdbc.util.TypeMapping
import java.sql.Connection
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * @since 0.28.0
 */
internal class JdbcResultSetMetaData(
    private val cursor: ICursor,
    private val operationLock: ReentrantLock = ReentrantLock(),
    connection: Connection? = null,
    internal var currentRowAvailable: Boolean = cursor.isForwardOnly
) : ResultSetMetaData {
    // The schema snapshot retains the same connection once attributes are requested.
    private var schemaContext: Any? = connection

    companion object {
        private const val BIGINT_DISPLAY_SIZE = 20
        private const val DOUBLE_DISPLAY_SIZE = 24
        private const val DECIMAL_RADIX = 10
    }

    override fun getColumnCount(): Int = operationLock.withLock { cursor.columnCount }

    override fun isAutoIncrement(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock columnAttributes(column)?.autoIncrement ?: false
    }

    override fun isCaseSensitive(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock getColumnType(column) == Types.VARCHAR
    }

    override fun isSearchable(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock true
    }

    override fun isCurrency(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock false
    }

    override fun isNullable(column: Int): Int = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock columnAttributes(column)?.nullable
            ?: ResultSetMetaData.columnNullableUnknown
    }

    private fun columnAttributes(column: Int): JdbcColumnAttributes? {
        val origin = cursor.columnMetadata(column - 1)
        if (origin?.tableName == null || origin.originName == null) {
            return null
        }
        val schema = when (val context = schemaContext) {
            is JdbcSchemaMetadata -> context
            is Connection -> JdbcSchemaMetadata(context).also { schemaContext = it }
            else -> null
        }
        return schema?.column(origin)
    }

    override fun isSigned(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock when (getColumnType(column)) {
            Types.BIGINT, Types.DOUBLE -> true
            else -> false
        }
    }

    override fun getColumnDisplaySize(column: Int): Int = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock when (getColumnType(column)) {
            Types.BIGINT -> BIGINT_DISPLAY_SIZE
            Types.DOUBLE -> DOUBLE_DISPLAY_SIZE
            else -> Integer.MAX_VALUE
        }
    }

    override fun getColumnLabel(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock cursor.columnName(column - 1)
    }

    override fun getColumnName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock cursor.columnMetadata(column - 1)?.originName ?: cursor.columnName(column - 1)
    }

    override fun getSchemaName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock cursor.columnMetadata(column - 1)?.databaseName.orEmpty()
    }

    override fun getPrecision(column: Int): Int = operationLock.withLock {
        validateColumnIndex(column)
        val size = declaredSize(column, 0)
        return@withLock if (size >= 0) { size } else { TypeMapping.getPrecision(getColumnType(column)) }
    }

    override fun getScale(column: Int): Int = operationLock.withLock {
        validateColumnIndex(column)
        val scale = declaredSize(column, 1)
        return@withLock when {
            scale >= 0 -> scale
            declaredSize(column, 0) >= 0 -> 0
            else -> TypeMapping.getScale(getColumnType(column))
        }
    }

    private fun declaredSize(column: Int, index: Int): Int {
        val type = cursor.columnMetadata(column - 1)?.declaredType ?: return -1
        val open = type.indexOf('(')
        val close = type.indexOf(')', open + 1)
        val comma = type.indexOf(',', open + 1)
        val hasComma = comma > open && comma < close
        val hasComponent = index == 0 || hasComma
        return if (open >= 0 && close > open && hasComponent) {
            val start = if (index == 0) { open + 1 } else { comma + 1 }
            val end = if (index == 0 && hasComma) { comma } else { close }
            parseSize(type, start, end)
        } else {
            -1
        }
    }

    private fun parseSize(type: String, start: Int, end: Int): Int {
        var from = start
        var to = end
        while (from < to && type[from].isWhitespace()) {
            ++from
        }
        while (to > from && type[to - 1].isWhitespace()) {
            --to
        }
        if (from < to && type[from] == '+') {
            ++from
        }
        var size = 0
        var valid = from < to
        while (valid && from < to) {
            val digit = type[from++] - '0'
            valid = digit in 0 until DECIMAL_RADIX && size <= (Int.MAX_VALUE - digit) / DECIMAL_RADIX
            if (valid) {
                size = size * DECIMAL_RADIX + digit
            }
        }
        return if (valid) { size } else { -1 }
    }

    override fun getTableName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock cursor.columnMetadata(column - 1)?.tableName.orEmpty()
    }

    override fun getCatalogName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock ""
    }

    override fun getColumnType(column: Int): Int = operationLock.withLock {
        validateColumnIndex(column)
        val declaredType = cursor.columnMetadata(column - 1)?.declaredType
        return@withLock if (declaredType != null) {
            TypeMapping.toJdbcType(declaredType)
        } else if (hasCurrentRow()) {
            TypeMapping.toJdbcType(cursor.type(column - 1))
        } else {
            Types.VARCHAR
        }
    }

    private fun hasCurrentRow(): Boolean = if (cursor.isForwardOnly) {
        currentRowAvailable
    } else {
        cursor.position() >= 0 && !cursor.isBeforeFirst() && !cursor.isAfterLast()
    }

    override fun getColumnTypeName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock cursor.columnMetadata(column - 1)?.declaredType ?: TypeMapping.getJdbcTypeName(getColumnType(column))
    }

    override fun isReadOnly(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock true
    }

    override fun isWritable(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock false
    }

    override fun isDefinitelyWritable(column: Int): Boolean = operationLock.withLock {
        validateColumnIndex(column)
        return@withLock false
    }

    /** Uses the current SQLite storage class when available, matching the objects returned by getObject. */
    override fun getColumnClassName(column: Int): String = operationLock.withLock {
        validateColumnIndex(column)
        val storageType = if (hasCurrentRow()) {
            cursor.type(column - 1).takeUnless { it == ColumnType.NULL }
        } else {
            null
        }
        val jdbcType = storageType?.let(TypeMapping::toJdbcType) ?: getColumnType(column)
        return@withLock TypeMapping.getJavaClassName(jdbcType)
    }

    override fun <T> unwrap(iface: Class<T>): T = if (iface.isAssignableFrom(this::class.java)) {
        @Suppress("UNCHECKED_CAST")
        this as T
    } else if (iface.isAssignableFrom(ICursor::class.java)) {
        @Suppress("UNCHECKED_CAST")
        cursor as T
    } else {
        throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isAssignableFrom(this::class.java) ||
        iface.isAssignableFrom(ICursor::class.java)

    private fun validateColumnIndex(column: Int) {
        if (column !in 1..cursor.columnCount) {
            throw SQLException("Column index $column is out of range (1, ${cursor.columnCount})")
        }
    }
}
