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
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.lob.JdbcBlob
import com.bloomberg.selekt.jdbc.lob.JdbcClob
import com.bloomberg.selekt.jdbc.statement.JdbcStatement
import com.bloomberg.selekt.jdbc.util.TypeMapping
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Reader
import java.math.BigDecimal
import java.net.URL
import java.sql.Blob
import java.sql.Clob
import java.sql.Date
import java.sql.NClob
import java.sql.Ref
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.RowId
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLXML
import java.sql.SQLWarning
import java.sql.Statement
import java.sql.Time
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Calendar
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val READ_ONLY_ERROR = "ResultSet is read-only"
private const val MIN_COLUMNS_FOR_LABEL_CACHE = 16

private fun asciiStream(utf8: ByteArray): InputStream {
    var readPosition = utf8.indexOfFirst { it < 0 }
    if (readPosition == -1) {
        return ByteArrayInputStream(utf8)
    }
    var writePosition = readPosition
    while (readPosition < utf8.size) {
        val byte = utf8[readPosition]
        if (byte >= 0) {
            utf8[writePosition++] = byte
            readPosition += 1
        } else {
            val sequenceLength = validUtf8SequenceLength(utf8, readPosition)
            utf8[writePosition++] = '?'.code.toByte()
            readPosition += sequenceLength
        }
    }
    return ByteArrayInputStream(utf8, 0, writePosition)
}

@Suppress("ComplexCondition", "MagicNumber", "ReturnCount", "UnnecessaryParentheses")
private fun validUtf8SequenceLength(utf8: ByteArray, position: Int): Int {
    val first = utf8[position].toInt() and 0xFF
    val continuationCount = when (first) {
        in 0xC2..0xDF -> 1
        in 0xE0..0xEF -> 2
        in 0xF0..0xF4 -> 3
        else -> return 1
    }
    if (position + continuationCount >= utf8.size) {
        return 1
    }
    val second = utf8[position + 1].toInt() and 0xFF
    if (second !in 0x80..0xBF ||
        first == 0xE0 && second < 0xA0 ||
        first == 0xED && second >= 0xA0 ||
        first == 0xF0 && second < 0x90 ||
        first == 0xF4 && second >= 0x90
    ) {
        return 1
    }
    repeat(continuationCount - 1) {
        if ((utf8[position + 2 + it].toInt() and 0xFF) !in 0x80..0xBF) {
            return 1
        }
    }
    return continuationCount + 1
}

internal fun utf8Reader(utf8: ByteArray): Reader = Utf8ByteArrayReader(utf8)

@Suppress(
    "CognitiveComplexMethod",
    "ComplexCondition",
    "MagicNumber",
    "ReturnCount",
    "UnnecessaryParentheses"
)
private class Utf8ByteArrayReader(
    private val bytes: ByteArray
) : Reader() {
    private var position = 0
    private var pendingLowSurrogate = 0

    override fun close() = Unit

    override fun read(): Int {
        if (pendingLowSurrogate != 0) {
            return pendingLowSurrogate.also { pendingLowSurrogate = 0 }
        }
        if (position >= bytes.size) {
            return -1
        }
        val codePoint = nextCodePoint()
        return if (codePoint <= Char.MAX_VALUE.code) {
            codePoint
        } else {
            pendingLowSurrogate = Character.lowSurrogate(codePoint).code
            Character.highSurrogate(codePoint).code
        }
    }

    override fun read(
        destination: CharArray,
        offset: Int,
        length: Int
    ): Int {
        validateBounds(destination, offset, length)
        if (length == 0) {
            return 0
        }
        var copied = copyPendingLowSurrogate(destination, offset)
        while (copied < length && position < bytes.size) {
            val ascii = bytes[position].toInt()
            if (ascii >= 0) {
                destination[offset + copied++] = ascii.toChar()
                position += 1
                continue
            }
            val codePoint = nextCodePoint()
            if (codePoint <= Char.MAX_VALUE.code) {
                destination[offset + copied++] = codePoint.toChar()
            } else {
                destination[offset + copied++] = Character.highSurrogate(codePoint)
                val lowSurrogate = Character.lowSurrogate(codePoint)
                if (copied < length) {
                    destination[offset + copied++] = lowSurrogate
                } else {
                    pendingLowSurrogate = lowSurrogate.code
                }
            }
        }
        if (copied == 0) {
            return -1
        }
        return copied
    }

    private fun validateBounds(
        destination: CharArray,
        offset: Int,
        length: Int
    ) {
        if (offset < 0 || length < 0 || offset > destination.size - length) {
            throw IndexOutOfBoundsException(
                "Size: ${destination.size}; offset: $offset; length: $length"
            )
        }
    }

    private fun copyPendingLowSurrogate(
        destination: CharArray,
        offset: Int
    ): Int = if (pendingLowSurrogate == 0) {
        0
    } else {
        destination[offset] = pendingLowSurrogate.toChar()
        pendingLowSurrogate = 0
        1
    }

    private fun nextCodePoint(): Int {
        val first = bytes[position++].toInt() and 0xFF
        if (first < 0x80) {
            return first
        }
        return when (first) {
            in 0xC2..0xDF -> decodeTwoBytes(first)
            in 0xE0..0xEF -> decodeThreeBytes(first)
            in 0xF0..0xF4 -> decodeFourBytes(first)
            else -> REPLACEMENT_CHARACTER
        }
    }

    private fun decodeTwoBytes(first: Int): Int {
        if (position >= bytes.size) {
            return REPLACEMENT_CHARACTER
        }
        val second = bytes[position].toInt() and 0xFF
        if (second !in 0x80..0xBF) {
            return REPLACEMENT_CHARACTER
        }
        position += 1
        return (first and 0x1F) shl 6 or (second and 0x3F)
    }

    private fun decodeThreeBytes(first: Int): Int {
        if (position + 1 >= bytes.size) {
            return REPLACEMENT_CHARACTER
        }
        val second = bytes[position].toInt() and 0xFF
        val third = bytes[position + 1].toInt() and 0xFF
        if (second !in 0x80..0xBF ||
            third !in 0x80..0xBF ||
            first == 0xE0 && second < 0xA0 ||
            first == 0xED && second >= 0xA0
        ) {
            return REPLACEMENT_CHARACTER
        }
        position += 2
        return (first and 0x0F) shl 12 or
            ((second and 0x3F) shl 6) or
            (third and 0x3F)
    }

    private fun decodeFourBytes(first: Int): Int {
        if (position + 2 >= bytes.size) {
            return REPLACEMENT_CHARACTER
        }
        val second = bytes[position].toInt() and 0xFF
        val third = bytes[position + 1].toInt() and 0xFF
        val fourth = bytes[position + 2].toInt() and 0xFF
        if (second !in 0x80..0xBF ||
            third !in 0x80..0xBF ||
            fourth !in 0x80..0xBF ||
            first == 0xF0 && second < 0x90 ||
            first == 0xF4 && second >= 0x90
        ) {
            return REPLACEMENT_CHARACTER
        }
        position += 3
        return (first and 0x07) shl 18 or
            ((second and 0x3F) shl 12) or
            ((third and 0x3F) shl 6) or
            (fourth and 0x3F)
    }

    private companion object {
        const val REPLACEMENT_CHARACTER = 0xFFFD
    }
}

/**
 * @since 0.28.0
 */
@Suppress("MethodOverloading", "LargeClass", "TooGenericExceptionCaught")
internal class JdbcResultSet(
    private val cursor: ICursor,
    private val statement: Statement?,
    private val resultSetType: Int = ResultSet.TYPE_FORWARD_ONLY,
    private val resultSetConcurrency: Int = ResultSet.CONCUR_READ_ONLY,
    private val resultSetHoldability: Int = ResultSet.CLOSE_CURSORS_AT_COMMIT,
    private val operationLock: ReentrantLock = (statement as? JdbcStatement)?.operationLock ?: ReentrantLock()
) : ResultSet {
    private var wasNull = false
    private var columnLookupRequested = false
    private var metadata: JdbcResultSetMetaData? = null
    private var fetchSize = 0

    override fun next(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock try {
            cursor.moveToNext().also {
                if (!it) {
                    onExhausted()
                }
            }
        } catch (e: OperationCancelledException) {
            onExhausted()
            throw SQLExceptionMapper.mapCancellation(e)
        } catch (e: SQLException) {
            onExhausted()
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            onExhausted()
            if (e.message?.contains("interrupt", ignoreCase = true) == true) {
                throw SQLExceptionMapper.mapCancellation(e)
            }
            throw SQLExceptionMapper.mapException(
                "Error advancing cursor: ${e.message}", -1, -1, e
            )
        }
    }

    override fun close(): Unit = operationLock.withLock {
        metadata?.clearColumnLabels()
        if (cursor.isClosed()) {
            return@withLock
        }
        cursor.close()
        (statement as? JdbcStatement)?.onResultSetClosed(this)
    }

    private fun onExhausted() {
        (statement as? JdbcStatement)?.onResultSetClosed(this, exhausted = true)
    }

    override fun wasNull(): Boolean = operationLock.withLock { wasNull }

    override fun getString(columnIndex: Int): String? = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            cursor.getString(columnIndex - 1).also { wasNull = it == null }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting string from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getString(columnLabel: String): String? = getString(findColumn(columnLabel))

    override fun getBoolean(columnIndex: Int): Boolean = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                false
            } else {
                wasNull = false
                try {
                    cursor.getLong(columnIndex - 1) != 0L
                } catch (_: Exception) {
                    cursor.getString(columnIndex - 1)?.toBoolean() ?: false
                }
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting boolean from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getBoolean(columnLabel: String): Boolean = getBoolean(findColumn(columnLabel))

    override fun getByte(columnIndex: Int): Byte = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                0
            } else {
                wasNull = false
                cursor.getInt(columnIndex - 1).toByte()
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting byte from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getByte(columnLabel: String): Byte = getByte(findColumn(columnLabel))

    override fun getShort(columnIndex: Int): Short = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                0
            } else {
                wasNull = false
                cursor.getShort(columnIndex - 1)
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting short from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getShort(columnLabel: String): Short = getShort(findColumn(columnLabel))

    override fun getInt(columnIndex: Int): Int = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            val cursorIndex = columnIndex - 1
            when (columnType(cursorIndex)) {
                ColumnType.INTEGER -> cursor.getInt(cursorIndex)
                ColumnType.FLOAT -> cursor.getDouble(cursorIndex).toInt()
                ColumnType.STRING -> {
                    val stringValue = cursor.getString(cursorIndex)
                    stringValue?.let { TypeMapping.convertTextToInteger(it) } ?: 0
                }
                ColumnType.NULL, ColumnType.BLOB -> 0
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting int from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getInt(columnLabel: String): Int = getInt(findColumn(columnLabel))

    override fun getLong(columnIndex: Int): Long = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                0L
            } else {
                wasNull = false
                cursor.getLong(columnIndex - 1)
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting long from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getLong(columnLabel: String): Long = getLong(findColumn(columnLabel))

    override fun getFloat(columnIndex: Int): Float = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                0f
            } else {
                wasNull = false
                cursor.getFloat(columnIndex - 1)
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting float from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getFloat(columnLabel: String): Float = getFloat(findColumn(columnLabel))

    override fun getDouble(columnIndex: Int): Double = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            val cursorIndex = columnIndex - 1
            when (columnType(cursorIndex)) {
                ColumnType.INTEGER -> cursor.getLong(cursorIndex).toDouble()
                ColumnType.FLOAT -> cursor.getDouble(cursorIndex)
                ColumnType.STRING -> {
                    val stringValue = cursor.getString(cursorIndex)
                    TypeMapping.convertFromSQLite(stringValue, Types.DOUBLE) as Double
                }
                ColumnType.NULL, ColumnType.BLOB -> 0.0
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting double from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getDouble(columnLabel: String): Double = getDouble(findColumn(columnLabel))

    /** Reads INTEGER and TEXT values exactly and REAL values through their stored double precision. */
    override fun getBigDecimal(columnIndex: Int): BigDecimal? = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                null
            } else {
                wasNull = false
                val index = columnIndex - 1
                when (cursor.type(index)) {
                    ColumnType.INTEGER -> BigDecimal.valueOf(cursor.getLong(index))
                    ColumnType.FLOAT -> BigDecimal.valueOf(cursor.getDouble(index))
                    else -> BigDecimal(cursor.getString(index))
                }
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting BigDecimal from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    @Deprecated("Deprecated in Java", ReplaceWith("getBigDecimal(columnIndex)"))
    @Suppress("DEPRECATION")
    override fun getBigDecimal(columnIndex: Int, scale: Int): BigDecimal? = getBigDecimal(columnIndex)?.setScale(
        scale, BigDecimal.ROUND_HALF_UP)

    override fun getBigDecimal(columnLabel: String): BigDecimal? = getBigDecimal(findColumn(columnLabel))

    @Deprecated("Deprecated in Java", ReplaceWith("getBigDecimal(columnLabel)"))
    @Suppress("DEPRECATION")
    override fun getBigDecimal(
        columnLabel: String,
        scale: Int
    ): BigDecimal? = getBigDecimal(columnLabel)?.setScale(scale, BigDecimal.ROUND_HALF_UP)

    override fun getBytes(columnIndex: Int): ByteArray? = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            if (cursor.isNull(columnIndex - 1)) {
                wasNull = true
                null
            } else {
                wasNull = false
                cursor.getBlob(columnIndex - 1)
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting bytes from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getBytes(columnLabel: String): ByteArray? = getBytes(findColumn(columnLabel))

    override fun getDate(columnIndex: Int): Date? = operationLock.withLock {
        val dateString = getString(columnIndex)
        return@withLock if (wasNull) {
            null
        } else {
            dateString?.let {
                TypeMapping.convertFromSQLite(it, Types.DATE) as? Date
            }
        }
    }

    override fun getDate(columnLabel: String): Date? = getDate(findColumn(columnLabel))

    override fun getDate(columnIndex: Int, cal: Calendar?): Date? = getDate(columnIndex)

    override fun getDate(columnLabel: String, cal: Calendar?): Date? = getDate(columnLabel)

    override fun getTime(columnIndex: Int): Time? = operationLock.withLock {
        val timeString = getString(columnIndex)
        return@withLock if (wasNull) {
            null
        } else {
            timeString?.let {
                TypeMapping.convertFromSQLite(it, Types.TIME) as? Time
            }
        }
    }

    override fun getTime(columnLabel: String): Time? = getTime(findColumn(columnLabel))

    override fun getTime(columnIndex: Int, cal: Calendar?): Time? = getTime(columnIndex)

    override fun getTime(columnLabel: String, cal: Calendar?): Time? = getTime(columnLabel)

    override fun getTimestamp(columnIndex: Int): Timestamp? = operationLock.withLock {
        val timestampString = getString(columnIndex)
        return@withLock if (wasNull) {
            null
        } else {
            timestampString?.let {
                TypeMapping.convertFromSQLite(it, Types.TIMESTAMP) as? Timestamp
            }
        }
    }

    override fun getTimestamp(columnLabel: String): Timestamp? = getTimestamp(findColumn(columnLabel))

    override fun getTimestamp(columnIndex: Int, cal: Calendar?): Timestamp? = getTimestamp(columnIndex)

    override fun getTimestamp(columnLabel: String, cal: Calendar?): Timestamp? = getTimestamp(columnLabel)

    override fun findColumn(columnLabel: String): Int = operationLock.withLock {
        checkClosed()
        val cachedLabels = metadata?.columnLabels
        val index = if (cachedLabels != null) {
            cachedLabels.indexOf(columnLabel)
        } else {
            findUncachedColumn(columnLabel)
        }
        when (index) {
            -1 -> throw SQLException("Column '$columnLabel' not found")
            else -> return@withLock index + 1
        }
    }

    private fun findUncachedColumn(columnLabel: String): Int {
        val names = cursor.columnNames()
        if (names.size >= MIN_COLUMNS_FOR_LABEL_CACHE) {
            if (columnLookupRequested) {
                val columnMetadata = getMetaData() as JdbcResultSetMetaData
                return columnMetadata.columnIndex(columnLabel)
            }
            columnLookupRequested = true
        }
        return names.indexOfFirst { columnLabelsEqual(it, columnLabel) }
    }

    override fun isBeforeFirst(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock cursor.isBeforeFirst()
    }

    override fun isAfterLast(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock cursor.isAfterLast()
    }

    override fun isFirst(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock cursor.isFirst()
    }

    override fun isLast(): Boolean = operationLock.withLock {
        checkClosed()
        return@withLock cursor.isLast()
    }

    override fun beforeFirst(): Unit = operationLock.withLock {
        checkClosed()
        checkScrollable()
        cursor.moveToPosition(-1)
    }

    override fun afterLast(): Unit = operationLock.withLock {
        checkClosed()
        checkScrollable()
        cursor.moveToPosition(cursor.count)
    }

    override fun first(): Boolean = operationLock.withLock {
        checkClosed()
        checkScrollable()
        return@withLock cursor.moveToFirst()
    }

    override fun last(): Boolean = operationLock.withLock {
        checkClosed()
        checkScrollable()
        return@withLock cursor.moveToLast()
    }

    override fun getRow(): Int = operationLock.withLock {
        checkClosed()
        return@withLock if (cursor.isBeforeFirst() || cursor.isAfterLast()) { 0 } else { cursor.position() + 1 }
    }

    override fun absolute(row: Int): Boolean = operationLock.withLock {
        checkClosed()
        checkScrollable()
        return@withLock cursor.moveToPosition(row - 1)
    }

    override fun relative(rows: Int): Boolean = operationLock.withLock {
        checkClosed()
        checkScrollable()
        return@withLock cursor.move(rows)
    }

    override fun previous(): Boolean = operationLock.withLock {
        checkClosed()
        checkScrollable()
        return@withLock cursor.moveToPrevious()
    }

    override fun getMetaData(): ResultSetMetaData = operationLock.withLock {
        metadata ?: JdbcResultSetMetaData(cursor, operationLock).also { metadata = it }
    }

    override fun getObject(columnIndex: Int): Any? = operationLock.withLock {
        readObject(columnIndex)
    }

    private fun readObject(columnIndex: Int, targetType: Class<*>? = null): Any? {
        checkClosed()
        validateColumnIndex(columnIndex)
        return try {
            val cursorIndex = columnIndex - 1
            when (columnType(cursorIndex)) {
                ColumnType.INTEGER -> integerObject(cursor.getLong(cursorIndex), targetType)
                ColumnType.FLOAT -> floatingObject(cursor.getDouble(cursorIndex), targetType)
                ColumnType.STRING -> cursor.getString(cursorIndex)
                ColumnType.BLOB -> cursor.getBlob(cursorIndex)
                ColumnType.NULL -> null
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting object from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getObject(columnLabel: String): Any? = getObject(findColumn(columnLabel))

    /**
     * Preserves SQL NULL and supports primitive and boxed numeric targets. Numeric text is parsed for the requested
     * primitive or wrapper type. Native floating-point values are truncated toward zero for integral targets;
     * out-of-range and other failed conversions use SQLState `22018`. Conversions use the already-read column value.
     */
    override fun <T> getObject(columnIndex: Int, type: Class<T>): T? = operationLock.withLock {
        convertObject(columnIndex, type)
    }

    private fun <T> convertObject(columnIndex: Int, type: Class<T>): T? {
        val value = readObject(columnIndex, type) ?: return null
        val sourceType = value.javaClass
        return try {
            val converted = when {
                type == Int::class.java && value is Int -> value
                type == Long::class.java && value is Long -> value
                type.isInstance(value) -> value
                type == String::class.java -> value.toString()
                type == BigDecimal::class.java -> decimalObject(value)
                else -> numericObject(value, type) ?: temporalObject(value, type)
            } ?: cannotConvertObject(sourceType, type)
            @Suppress("UNCHECKED_CAST")
            converted as T
        } catch (e: SQLException) {
            // The column has already been read; failures here describe conversion to the requested Java type.
            throw if (e.sqlState == "22018") {
                e
            } else {
                objectConversionException(sourceType, type, e)
            }
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(objectConversionException(sourceType, type, e))
        }
    }

    private fun integerObject(value: Long, targetType: Class<*>?): Any {
        if (targetType != Int::class.java && targetType != Int::class.javaObjectType) {
            return value
        }
        return try {
            checkedInt(value)
        } catch (e: IllegalArgumentException) {
            throw objectConversionException(Long::class.javaObjectType, targetType, e)
        }
    }

    private fun floatingObject(value: Double, targetType: Class<*>?): Any {
        if (targetType != Int::class.java && targetType != Int::class.javaObjectType) {
            return value
        }
        return try {
            checkedInt(integralValue(value))
        } catch (e: IllegalArgumentException) {
            throw objectConversionException(Double::class.javaObjectType, targetType, e)
        }
    }

    private fun checkedInt(value: Long): Int {
        require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Numeric value outside target range" }
        return value.toInt()
    }

    private fun numericObject(value: Any, type: Class<*>): Any? = when (type) {
        Double::class.java, Double::class.javaObjectType -> numericValue(value, Number::toDouble, String::toDouble)
        Float::class.java, Float::class.javaObjectType -> numericValue(value, Number::toFloat, String::toFloat)
        Boolean::class.java, Boolean::class.javaObjectType -> TypeMapping.convertFromSQLite(value, Types.BOOLEAN)
        else -> integralObject(value, type)
    }

    private fun integralObject(value: Any, type: Class<*>): Any? = when (type) {
        Byte::class.java, Byte::class.javaObjectType ->
            integralValue(value, Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong()).toByte()
        Short::class.java, Short::class.javaObjectType ->
            integralValue(value, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong()).toShort()
        Int::class.java, Int::class.javaObjectType ->
            integralValue(value, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        Long::class.java, Long::class.javaObjectType -> integralValue(value, Long.MIN_VALUE, Long.MAX_VALUE)
        else -> null
    }

    // A nullable Long would add an intermediate box before narrowing to Byte, Short or Int.
    private fun integralValue(value: Any, minimum: Long, maximum: Long): Long {
        val converted = when (value) {
            is Long -> value
            is Double -> integralValue(value)
            is String -> value.toLong()
            else -> throw IllegalArgumentException("Unsupported integral source type")
        }
        require(converted in minimum..maximum) { "Numeric value outside target range" }
        return converted
    }

    private fun integralValue(value: Double): Long {
        // Long.MAX_VALUE rounds up to 2^63 as a Double, so the upper bound is exclusive.
        require(value.isFinite() && value >= Long.MIN_VALUE.toDouble() && value < -Long.MIN_VALUE.toDouble()) {
            "Numeric value outside Long range"
        }
        return value.toLong()
    }

    private inline fun <T : Number> numericValue(
        value: Any,
        number: (Number) -> T,
        text: (String) -> T
    ): T? = when (value) {
        is Number -> number(value)
        is String -> text(value)
        else -> null
    }

    private fun decimalObject(value: Any): BigDecimal? = when (value) {
        is Long -> BigDecimal.valueOf(value)
        is Double -> BigDecimal.valueOf(value)
        is String -> BigDecimal(value)
        else -> null
    }

    private fun temporalObject(value: Any, type: Class<*>): Any? = when (type) {
        Date::class.java -> TypeMapping.convertFromSQLite(value, Types.DATE)
        Time::class.java -> TypeMapping.convertFromSQLite(value, Types.TIME)
        Timestamp::class.java -> TypeMapping.convertFromSQLite(value, Types.TIMESTAMP)
        LocalDate::class.java -> parseLocalDate(value.toString())
        LocalTime::class.java -> LocalTime.parse(value.toString())
        LocalDateTime::class.java -> parseLocalDateTime(value.toString())
        else -> null
    }

    private fun parseLocalDate(value: String): LocalDate = if ('T' in value || ' ' in value) {
        parseLocalDateTime(value).toLocalDate()
    } else {
        LocalDate.parse(value)
    }

    private fun parseLocalDateTime(value: String): LocalDateTime = LocalDateTime.parse(value.replaceFirst(' ', 'T'))

    private fun cannotConvertObject(sourceType: Class<*>, type: Class<*>): Nothing =
        throw objectConversionException(sourceType, type)

    private fun objectConversionException(sourceType: Class<*>, type: Class<*>, cause: Throwable? = null): SQLException =
        SQLException("Cannot convert ${sourceType.name} to ${type.name}", "22018", cause)

    override fun <T> getObject(columnLabel: String, type: Class<T>): T? = getObject(findColumn(columnLabel), type)

    override fun getObject(columnIndex: Int, map: MutableMap<String, Class<*>>?): Any? = getObject(columnIndex)

    override fun getObject(columnLabel: String, map: MutableMap<String, Class<*>>?): Any? = getObject(columnLabel)

    override fun getAsciiStream(
        columnIndex: Int
    ): InputStream? = textStreamValue(
        columnIndex = columnIndex,
        fromUtf8 = ::asciiStream,
        fallback = { it.byteInputStream(Charsets.US_ASCII) }
    )

    override fun getAsciiStream(columnLabel: String): InputStream? = getAsciiStream(findColumn(columnLabel))

    @Deprecated("Deprecated in Java", ReplaceWith("getCharacterStream(columnIndex)"))
    override fun getUnicodeStream(
        columnIndex: Int
    ): InputStream? = getString(columnIndex)?.byteInputStream(Charsets.UTF_16)

    @Deprecated("Deprecated in Java", ReplaceWith("getCharacterStream(columnLabel)"))
    @Suppress("DEPRECATION")
    override fun getUnicodeStream(columnLabel: String): InputStream? = getUnicodeStream(findColumn(columnLabel))

    override fun getBinaryStream(columnIndex: Int): InputStream? = getBytes(columnIndex)?.inputStream()

    override fun getBinaryStream(columnLabel: String): InputStream? = getBinaryStream(findColumn(columnLabel))

    override fun getCharacterStream(columnIndex: Int): Reader? = textStreamValue(
        columnIndex = columnIndex,
        fromUtf8 = ::utf8Reader,
        fallback = String::reader
    )

    override fun getCharacterStream(columnLabel: String): Reader? = getCharacterStream(findColumn(columnLabel))

    private inline fun <T> textStreamValue(
        columnIndex: Int,
        fromUtf8: (ByteArray) -> T,
        fallback: (String) -> T
    ): T? = operationLock.withLock {
        checkClosed()
        validateColumnIndex(columnIndex)
        return@withLock try {
            val cursorIndex = columnIndex - 1
            cursor.getTextBytes(cursorIndex)?.let {
                wasNull = false
                return@withLock fromUtf8(it)
            }
            when (cursor.type(cursorIndex)) {
                ColumnType.NULL -> {
                    wasNull = true
                    null
                }
                ColumnType.STRING -> {
                    wasNull = false
                    cursor.getBlob(cursorIndex)?.let(fromUtf8)
                        ?: cursor.getString(cursorIndex)?.let(fallback)
                }
                else -> {
                    wasNull = false
                    cursor.getString(cursorIndex)?.let(fallback)
                }
            }
        } catch (e: SQLException) {
            throw SQLExceptionMapper.mapException(e)
        } catch (e: RuntimeException) {
            throw SQLExceptionMapper.mapException(
                "Error getting text stream from column $columnIndex: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun getWarnings(): SQLWarning? = null

    override fun clearWarnings() = Unit

    override fun getCursorName(): String = throw SQLFeatureNotSupportedException("Named cursors not supported")

    override fun getStatement(): Statement? = statement

    override fun getType(): Int = resultSetType

    override fun getConcurrency(): Int = resultSetConcurrency

    override fun getHoldability(): Int = resultSetHoldability

    override fun isClosed(): Boolean = operationLock.withLock { cursor.isClosed() }

    override fun setFetchDirection(direction: Int): Unit = operationLock.withLock {
        if (direction != ResultSet.FETCH_FORWARD) {
            throw SQLFeatureNotSupportedException("Only FETCH_FORWARD is supported")
        }
    }

    override fun getFetchDirection(): Int = ResultSet.FETCH_FORWARD

    override fun setFetchSize(rows: Int): Unit = operationLock.withLock {
        checkClosed()
        if (rows < 0) {
            throw SQLException("Fetch size must be >= 0, got: $rows")
        }
        fetchSize = rows
    }

    override fun getFetchSize(): Int = operationLock.withLock { fetchSize }

    override fun getNClob(columnIndex: Int): NClob = throw SQLFeatureNotSupportedException()

    override fun getNClob(columnLabel: String): NClob = throw SQLFeatureNotSupportedException()

    override fun getSQLXML(columnIndex: Int): SQLXML = throw SQLFeatureNotSupportedException()

    override fun getSQLXML(columnLabel: String): SQLXML = throw SQLFeatureNotSupportedException()

    override fun getURL(columnIndex: Int): URL = throw SQLFeatureNotSupportedException()

    override fun getURL(columnLabel: String): URL = throw SQLFeatureNotSupportedException()

    override fun getArray(columnIndex: Int): java.sql.Array = throw SQLFeatureNotSupportedException()

    override fun getArray(columnLabel: String): java.sql.Array = throw SQLFeatureNotSupportedException()

    override fun getBlob(columnIndex: Int): Blob? = operationLock.withLock {
        checkClosed()
        val bytes = getBytes(columnIndex)
        wasNull = bytes == null
        return@withLock if (bytes != null) {
            JdbcBlob(bytes)
        } else {
            null
        }
    }

    override fun getBlob(columnLabel: String): Blob? = operationLock.withLock {
        checkClosed()
        val bytes = getBytes(columnLabel)
        wasNull = bytes == null
        return@withLock if (bytes != null) {
            JdbcBlob(bytes)
        } else {
            null
        }
    }

    override fun getClob(columnIndex: Int): Clob? = operationLock.withLock {
        checkClosed()
        val text = getString(columnIndex)
        wasNull = text == null
        return@withLock if (text != null) JdbcClob(text) else null
    }

    override fun getClob(columnLabel: String): Clob? = operationLock.withLock {
        checkClosed()
        val text = getString(columnLabel)
        wasNull = text == null
        return@withLock if (text != null) {
            JdbcClob(text)
        } else {
            null
        }
    }

    override fun getRef(columnIndex: Int): Ref = throw SQLFeatureNotSupportedException()

    override fun getRef(columnLabel: String): Ref = throw SQLFeatureNotSupportedException()

    override fun getNString(columnIndex: Int): String? = getString(columnIndex)

    override fun getNString(columnLabel: String): String? = getString(columnLabel)

    override fun getNCharacterStream(columnIndex: Int): Reader? = getCharacterStream(columnIndex)

    override fun getNCharacterStream(columnLabel: String): Reader? = getCharacterStream(columnLabel)

    override fun getRowId(columnIndex: Int): RowId = throw SQLFeatureNotSupportedException()

    override fun getRowId(columnLabel: String): RowId = throw SQLFeatureNotSupportedException()

    override fun rowUpdated(): Boolean = false

    override fun rowInserted(): Boolean = false

    override fun rowDeleted(): Boolean = false

    override fun updateNull(columnIndex: Int) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNull(columnLabel: String) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBoolean(columnIndex: Int, x: Boolean) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBoolean(columnLabel: String, x: Boolean) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateByte(columnIndex: Int, x: Byte) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateByte(columnLabel: String, x: Byte) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateShort(columnIndex: Int, x: Short) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateShort(columnLabel: String, x: Short) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateInt(columnIndex: Int, x: Int) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateInt(columnLabel: String, x: Int) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateLong(columnIndex: Int, x: Long) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateLong(columnLabel: String, x: Long) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateFloat(columnIndex: Int, x: Float) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateFloat(columnLabel: String, x: Float) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateDouble(columnIndex: Int, x: Double) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateDouble(columnLabel: String, x: Double) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBigDecimal(columnIndex: Int, x: BigDecimal?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBigDecimal(
        columnLabel: String,
        x: BigDecimal?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateString(columnIndex: Int, x: String?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateString(columnLabel: String, x: String?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBytes(columnIndex: Int, x: ByteArray?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBytes(columnLabel: String, x: ByteArray?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateDate(columnIndex: Int, x: Date?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateDate(columnLabel: String, x: Date?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateTime(columnIndex: Int, x: Time?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateTime(columnLabel: String, x: Time?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateTimestamp(columnIndex: Int, x: Timestamp?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateTimestamp(columnLabel: String, x: Timestamp?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnIndex: Int,
        x: InputStream?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnLabel: String,
        x: InputStream?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnIndex: Int,
        x: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnLabel: String,
        x: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnIndex: Int,
        x: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateAsciiStream(
        columnLabel: String,
        x: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnIndex: Int,
        x: InputStream?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnLabel: String,
        x: InputStream?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnIndex: Int,
        x: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnLabel: String,
        x: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnIndex: Int,
        x: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBinaryStream(
        columnLabel: String,
        x: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnIndex: Int,
        x: Reader?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnLabel: String,
        reader: Reader?,
        length: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnIndex: Int,
        x: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnLabel: String,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnIndex: Int,
        reader: Reader?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateCharacterStream(
        columnLabel: String,
        reader: Reader?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateObject(
        columnIndex: Int,
        x: Any?,
        scaleOrLength: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateObject(
        columnIndex: Int,
        x: Any?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateObject(
        columnLabel: String,
        x: Any?,
        scaleOrLength: Int
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateObject(
        columnLabel: String,
        x: Any?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun insertRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun deleteRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun refreshRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun cancelRowUpdates() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun moveToInsertRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun moveToCurrentRow() = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateRef(columnIndex: Int, x: Ref?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateRef(columnLabel: String, x: Ref?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(columnIndex: Int, x: Blob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(columnLabel: String, x: Blob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(
        columnIndex: Int,
        inputStream: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(
        columnLabel: String,
        inputStream: InputStream?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(
        columnIndex: Int,
        inputStream: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateBlob(
        columnLabel: String,
        inputStream: InputStream?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(columnIndex: Int, x: Clob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(columnLabel: String, x: Clob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(
        columnIndex: Int,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(
        columnLabel: String,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(columnIndex: Int, reader: Reader?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateClob(columnLabel: String, reader: Reader?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateArray(columnIndex: Int, x: java.sql.Array?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateArray(
        columnLabel: String,
        x: java.sql.Array?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateRowId(columnIndex: Int, x: RowId?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateRowId(columnLabel: String, x: RowId?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNString(columnIndex: Int, nString: String?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNString(
        columnLabel: String,
        nString: String?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(columnIndex: Int, nClob: NClob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(columnLabel: String, nClob: NClob?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(
        columnIndex: Int,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(
        columnLabel: String,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(columnIndex: Int, reader: Reader?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNClob(columnLabel: String, reader: Reader?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateSQLXML(columnIndex: Int, xmlObject: SQLXML?) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateSQLXML(
        columnLabel: String,
        xmlObject: SQLXML?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNCharacterStream(
        columnIndex: Int,
        x: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNCharacterStream(
        columnLabel: String,
        reader: Reader?,
        length: Long
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNCharacterStream(
        columnIndex: Int,
        x: Reader?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun updateNCharacterStream(
        columnLabel: String,
        reader: Reader?
    ) = throw SQLFeatureNotSupportedException(READ_ONLY_ERROR)

    override fun <T> unwrap(iface: Class<T>): T = if (iface.isAssignableFrom(this::class.java)) {
        @Suppress("UNCHECKED_CAST")
        this as T
    } else if (iface.isAssignableFrom(ICursor::class.java)) {
        @Suppress("UNCHECKED_CAST")
        cursor as T
    } else {
        throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(
        iface: Class<*>
    ): Boolean = iface.isAssignableFrom(this::class.java) || iface.isAssignableFrom(ICursor::class.java)

    private fun checkClosed() {
        if (cursor.isClosed()) {
            throw SQLException("ResultSet is closed")
        }
    }

    private fun checkScrollable() {
        if (resultSetType == ResultSet.TYPE_FORWARD_ONLY) {
            throw SQLException("ResultSet is TYPE_FORWARD_ONLY and does not support this operation")
        }
    }

    private fun validateColumnIndex(columnIndex: Int) {
        if (columnIndex < 1 || columnIndex > cursor.columnCount) {
            throw SQLException("Column index $columnIndex is out of range (1, ${cursor.columnCount})")
        }
    }

    private fun columnType(cursorIndex: Int): ColumnType = cursor.type(cursorIndex).also {
        wasNull = it == ColumnType.NULL
    }
}
