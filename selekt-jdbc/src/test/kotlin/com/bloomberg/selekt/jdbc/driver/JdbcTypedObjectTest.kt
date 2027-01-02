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

package com.bloomberg.selekt.jdbc.driver

import java.math.BigDecimal
import java.sql.Date
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Time
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Properties
import java.util.TimeZone
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@Isolated("Changes the JVM default time zone")
internal class JdbcTypedObjectTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nativeIntegralOverflowThrowsConversionSQLException(cursorType: Int) {
        listOf(
            Triple(Byte::class.javaObjectType, "128", "-129"),
            Triple(Byte::class.java, "128.0", "-129.0"),
            Triple(Short::class.javaObjectType, "32768", "-32769"),
            Triple(Short::class.java, "32768.0", "-32769.0"),
            Triple(Int::class.javaObjectType, "2147483648", "-2147483649"),
            Triple(Int::class.java, "2147483648", "-2147483649"),
            Triple(Int::class.java, "2147483648.0", "-2147483649.0"),
            Triple(Long::class.javaObjectType, "9223372036854775808.0", "-9223372036854777856.0"),
            Triple(Long::class.java, "9223372036854775808.0", "-9223372036854777856.0")
        ).forEach { (type, aboveMaximum, belowMinimum) ->
            withRows("SELECT NULL, $aboveMaximum, $belowMinimum, 1e999, -1e999", cursorType) { rows ->
                for (column in 2..5) {
                    assertNull(rows.getObject(1, type))
                    assertTrue(rows.wasNull())
                    val failure = assertFailsWith<SQLException> { rows.getObject(column, type) }
                    assertEquals("22018", failure.sqlState)
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nativeIntegerIntBoundariesPreserveNullAndUntypedValues(cursorType: Int) {
        withRows("SELECT -2147483648, 2147483647, NULL", cursorType) { rows ->
            for (target in listOf(Int::class.java, Int::class.javaObjectType)) {
                assertEquals(Int.MIN_VALUE, rows.getObject(1, target))
                assertFalse(rows.wasNull())
                assertEquals(Int.MAX_VALUE, rows.getObject(2, target))
                assertFalse(rows.wasNull())
                assertNull(rows.getObject(3, target))
                assertTrue(rows.wasNull())
            }
            assertEquals(Int.MIN_VALUE.toLong(), rows.getObject(1))
            assertFalse(rows.wasNull())
            assertEquals(Int.MAX_VALUE.toLong(), rows.getObject(2))
            assertFalse(rows.wasNull())
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nativeIntegerPrimitiveLongPreservesLimitsAndNull(cursorType: Int) {
        withRows("SELECT -9223372036854775808, 9223372036854775807, NULL", cursorType) { rows ->
            assertEquals(Long.MIN_VALUE, rows.getObject(1, Long::class.java))
            assertFalse(rows.wasNull())
            assertEquals(Long.MAX_VALUE, rows.getObject(2, Long::class.java))
            assertFalse(rows.wasNull())
            assertNull(rows.getObject(3, Long::class.java))
            assertTrue(rows.wasNull())
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nativeIntegralConversionsTruncateFractionsWithinRange(cursorType: Int) {
        withRows("SELECT 7.9, -7.9, -9223372036854775808.0, 9223372036854774784.0", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType, Byte::class.java, Short::class.javaObjectType, Short::class.java,
                Int::class.javaObjectType, Int::class.java, Long::class.javaObjectType, Long::class.java
            ).forEach { type ->
                assertEquals(7L, assertNotNull(rows.getObject(1, type)).toLong())
                assertEquals(-7L, assertNotNull(rows.getObject(2, type)).toLong())
            }
            assertEquals(Long.MIN_VALUE, rows.getObject(3, Long::class.javaObjectType))
            assertEquals(9_223_372_036_854_774_784L, rows.getObject(4, Long::class.javaObjectType))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun blobIntegralConversionsThrowSQLExceptionWithoutReportingNull(cursorType: Int) {
        withRows("SELECT NULL, x'0102'", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType, Byte::class.java, Short::class.javaObjectType, Short::class.java,
                Int::class.javaObjectType, Int::class.java, Long::class.javaObjectType, Long::class.java
            ).forEach { type ->
                assertNull(rows.getObject(1, type))
                assertTrue(rows.wasNull())
                val failure = assertFailsWith<SQLException> { rows.getObject(2, type) }
                assertEquals("22018", failure.sqlState)
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun typedDecimalPreservesNativeIntegerAndTextPrecision(cursorType: Int) {
        withRows("SELECT 9007199254740993, '123456789.123456789', 2.5", cursorType) { rows ->
            assertEquals(BigDecimal("9007199254740993"), rows.getObject(1, BigDecimal::class.java))
            assertEquals(BigDecimal("123456789.123456789"), rows.getObject(2, BigDecimal::class.java))
            assertEquals(BigDecimal("2.5"), rows.getObject(3, BigDecimal::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun invalidDecimalConversionsPreserveConversionState(cursorType: Int) {
        withRows("SELECT NULL, 'invalid', 'NaN', 'Infinity', '-Infinity', 1e999, -1e999", cursorType) { rows ->
            for (column in 2..7) {
                assertNull(rows.getObject(1, BigDecimal::class.java))
                assertTrue(rows.wasNull())
                val failure = assertFailsWith<SQLException> { rows.getObject(column, BigDecimal::class.java) }
                assertEquals("22018", failure.sqlState)
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun booleanTargetsUseTheExistingTypeMapping(cursorType: Int) {
        val values = listOf("'true'", "'false'", "'0'", "'1'", "'invalid'", "0", "1", "-1")
        withRows(values.joinToString(", ", prefix = "SELECT NULL, "), cursorType) { rows ->
            listOf(Boolean::class.javaObjectType, Boolean::class.java).forEach { type ->
                assertNull(rows.getObject(1, type))
                assertTrue(rows.wasNull())
                listOf(true, false, false, true, false, false, true, true).forEachIndexed { index, expected ->
                    assertEquals(expected, rows.getObject(index + 2, type))
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nonFiniteNumericTextPreservesFloatingValuesAndNullState(cursorType: Int) {
        withRows("SELECT NULL, 'NaN', 'Infinity', '-Infinity'", cursorType) { rows ->
            listOf<Class<out Number>>(
                Double::class.javaObjectType, Double::class.java, Float::class.javaObjectType, Float::class.java
            ).forEach { type ->
                assertNull(rows.getObject(1, type))
                assertTrue(rows.wasNull())
                assertTrue(assertNotNull(rows.getObject(2, type)).toDouble().isNaN())
                assertFalse(rows.wasNull())
                assertEquals(Double.POSITIVE_INFINITY, assertNotNull(rows.getObject(3, type)).toDouble())
                assertFalse(rows.wasNull())
                assertEquals(Double.NEGATIVE_INFINITY, assertNotNull(rows.getObject(4, type)).toDouble())
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nonFiniteNumericTextIsRejectedForBoxedIntegralTargets(cursorType: Int) {
        withRows("SELECT NULL, 'NaN', 'Infinity', '-Infinity', '7'", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType, Short::class.javaObjectType,
                Int::class.javaObjectType, Long::class.javaObjectType
            ).forEach { type ->
                for (column in 2..4) {
                    assertNull(rows.getObject(1, type))
                    assertTrue(rows.wasNull())
                    val failure = assertFailsWith<SQLException> { rows.getObject(column, type) }
                    assertEquals("22018", failure.sqlState)
                    assertFalse(rows.wasNull())
                    assertEquals(7, rows.getObject(5, Int::class.javaObjectType))
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun boxedIntegralTextOverflowThrowsConversionSQLException(cursorType: Int) {
        listOf(
            Triple(Byte::class.javaObjectType, "128", "-129"),
            Triple(Short::class.javaObjectType, "32768", "-32769"),
            Triple(Int::class.javaObjectType, "2147483648", "-2147483649"),
            Triple(Long::class.javaObjectType, "9223372036854775808", "-9223372036854775809")
        ).forEach { (type, aboveMaximum, belowMinimum) ->
            withRows("SELECT NULL, '$aboveMaximum', '$belowMinimum', '7'", cursorType) { rows ->
                for (column in 2..3) {
                    assertNull(rows.getObject(1, type))
                    assertTrue(rows.wasNull())
                    val failure = assertFailsWith<SQLException> { rows.getObject(column, type) }
                    assertEquals("22018", failure.sqlState)
                    assertFalse(rows.wasNull())
                    assertEquals(7, rows.getObject(4, Int::class.javaObjectType))
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun sqlitePreservesBoundInfinityAndNormalizesBoundNaNToNull(cursorType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.prepareStatement("SELECT ?, ?, ?", cursorType, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.setDouble(1, Double.NaN)
                statement.setDouble(2, Double.POSITIVE_INFINITY)
                statement.setDouble(3, Double.NEGATIVE_INFINITY)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertNull(rows.getObject(1, Double::class.javaObjectType))
                    assertTrue(rows.wasNull())
                    assertEquals(Double.POSITIVE_INFINITY, rows.getObject(2, Double::class.javaObjectType))
                    assertFalse(rows.wasNull())
                    assertEquals(Double.NEGATIVE_INFINITY, rows.getObject(3, Double::class.javaObjectType))
                    assertFalse(rows.wasNull())
                    assertEquals(Float.POSITIVE_INFINITY, rows.getObject(2, Float::class.javaObjectType))
                    assertFalse(rows.wasNull())
                    assertEquals(Float.NEGATIVE_INFINITY, rows.getObject(3, Float::class.javaObjectType))
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun numericTextSupportsBoxedAndPrimitiveTargets(cursorType: Int) {
        withRows("SELECT '7' AS value, '2.5' AS real_value, '9007199254740993' AS large_value", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType to 7.toByte(), Byte::class.java to 7.toByte(),
                Short::class.javaObjectType to 7.toShort(), Short::class.java to 7.toShort(),
                Int::class.javaObjectType to 7, Int::class.java to 7,
                Long::class.javaObjectType to 7L, Long::class.java to 7L,
                Float::class.javaObjectType to 7.0f, Float::class.java to 7.0f,
                Double::class.javaObjectType to 7.0, Double::class.java to 7.0
            ).forEach { (type, expected) ->
                assertEquals(expected, rows.getObject(1, type), type.name)
                assertEquals(expected, rows.getObject("value", type), type.name)
                assertFalse(rows.wasNull())
            }
            assertEquals(2.5f, rows.getObject("real_value", Float::class.javaObjectType))
            assertEquals(2.5, rows.getObject("real_value", Double::class.javaObjectType))
            assertEquals(9_007_199_254_740_993L, rows.getObject("large_value", Long::class.javaObjectType))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun invalidNumericTextThrowsSQLExceptionWithoutReportingNull(cursorType: Int) {
        withRows("SELECT NULL, 'invalid'", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType, Short::class.javaObjectType, Int::class.javaObjectType,
                Long::class.javaObjectType, Float::class.javaObjectType, Double::class.javaObjectType
            ).forEach { type ->
                assertNull(rows.getObject(1, type))
                assertTrue(rows.wasNull())
                val failure = assertFailsWith<SQLException> { rows.getObject(2, type) }
                assertEquals("22018", failure.sqlState)
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun conversionsReportNullStateForTheRequestedColumn(cursorType: Int) {
        withRows("SELECT NULL, 'invalid', '2024-03-05 06:07:08', '7'", cursorType) { rows ->
            assertNull(rows.getObject(1, UUID::class.java))
            assertTrue(rows.wasNull())
            assertEquals("22018", assertFailsWith<SQLException> { rows.getObject(2, UUID::class.java) }.sqlState)
            assertFalse(rows.wasNull())
            assertNull(rows.getObject(1, String::class.java))
            assertTrue(rows.wasNull())
            assertEquals("22018", assertFailsWith<SQLException> { rows.getObject(2, LocalDate::class.java) }.sqlState)
            assertFalse(rows.wasNull())
            assertEquals(LocalDate.of(2024, 3, 5), rows.getObject(3, LocalDate::class.java))
            assertFalse(rows.wasNull())
            assertEquals("7", rows.getObject(4, String::class.java))
            assertFalse(rows.wasNull())
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun malformedDateAndDateTimeTextRemainsRejected(cursorType: Int) {
        val values = listOf(
            "2024-03-05 extra", "2024-03-05  06:07:08", "2024-03-05 06:07:08 extra", "2024-03-05\t06:07:08", "06:07:08"
        )
        val sql = values.joinToString(", ", prefix = "SELECT ") { "'$it'" }
        withRows(sql, cursorType) { rows ->
            values.indices.forEach { index ->
                listOf(LocalDate::class.java, LocalDateTime::class.java).forEach { type ->
                    val failure = assertFailsWith<SQLException> { rows.getObject(index + 1, type) }
                    assertEquals("22018", failure.sqlState)
                    assertFalse(rows.wasNull())
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun boxedAndPrimitiveNumericTargetsAreSupported(cursorType: Int) {
        withRows("SELECT 7 AS value, 2.5 AS real_value, 9007199254740993 AS large_value", cursorType) { rows ->
            listOf(
                Byte::class.javaObjectType to 7.toByte(), Short::class.javaObjectType to 7.toShort(),
                Int::class.javaObjectType to 7, Long::class.javaObjectType to 7L,
                Float::class.javaObjectType to 7.0f, Double::class.javaObjectType to 7.0,
                Boolean::class.javaObjectType to true, Int::class.java to 7
            ).forEach { (type, expected) -> assertEquals(expected, rows.getObject(1, type), type.name) }
            assertEquals(2.5f, rows.getObject("real_value", Float::class.javaObjectType))
            assertEquals(9_007_199_254_740_993L.toDouble(), rows.getObject(3, Double::class.javaObjectType))
            assertEquals(9_007_199_254_740_993L.toDouble(), rows.getObject(3, Double::class.java))
            assertEquals(0, assertNotNull(rows.getObject(1, BigDecimal::class.java)).compareTo(BigDecimal("7")))
            assertEquals(BigDecimal("2.5"), rows.getObject(2, BigDecimal::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun jdbcTemporalTargetsPreserveNativeEpochMilliseconds(cursorType: Int) {
        withRows("SELECT 0, -1, 1709618828123", cursorType) { rows ->
            listOf(0L, -1L, 1_709_618_828_123L).forEachIndexed { index, millis ->
                val column = index + 1
                assertEquals(Date(millis), rows.getObject(column, Date::class.java))
                assertFalse(rows.wasNull())
                assertEquals(Time(millis), rows.getObject(column, Time::class.java))
                assertFalse(rows.wasNull())
                assertEquals(Timestamp(millis), rows.getObject(column, Timestamp::class.java))
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun temporalTargetsAcceptSQLiteText(cursorType: Int) {
        withRows("SELECT '2024-03-05 06:07:08.123456789' AS value, '06:07:08' AS clock", cursorType) { rows ->
            val timestamp = Timestamp.valueOf("2024-03-05 06:07:08.123456789")
            assertEquals(timestamp, rows.getObject(1, Timestamp::class.java))
            assertEquals("2024-03-05", rows.getObject("value", Date::class.java).toString())
            assertEquals(LocalDate.of(2024, 3, 5), rows.getObject(1, LocalDate::class.java))
            assertEquals(timestamp.toLocalDateTime(), rows.getObject(1, LocalDateTime::class.java))
            assertEquals(Time.valueOf("06:07:08"), rows.getObject(2, Time::class.java))
            assertEquals(LocalTime.of(6, 7, 8), rows.getObject("clock", LocalTime::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun localTimeRetainsFractionalSeconds(cursorType: Int) {
        withRows("SELECT '06:07:08.123456789' AS clock", cursorType) { rows ->
            assertEquals(LocalTime.of(6, 7, 8, 123_456_789), rows.getObject("clock", LocalTime::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun localDateTimePreservesValuesInADaylightSavingGap(cursorType: Int) = withTimeZone("America/New_York") {
        val sql = "SELECT '2024-03-10T02:30:00.123456789', '2024-03-10 02:30:00.123456789'"
        withRows(sql, cursorType) { rows ->
            val expected = LocalDateTime.of(2024, 3, 10, 2, 30, 0, 123_456_789)
            assertEquals(expected, rows.getObject(1, LocalDateTime::class.java))
            assertEquals(expected, rows.getObject(2, LocalDateTime::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun localDatePreservesDatesSkippedByTheDefaultZone(cursorType: Int) = withTimeZone("Pacific/Apia") {
        val sql = "SELECT '2011-12-30', '2011-12-30T06:07:08', '2011-12-30 06:07:08'"
        withRows(sql, cursorType) { rows ->
            val expected = LocalDate.of(2011, 12, 30)
            assertEquals(expected, rows.getObject(1, LocalDate::class.java))
            assertEquals(expected, rows.getObject(2, LocalDate::class.java))
            assertEquals(expected, rows.getObject(3, LocalDate::class.java))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun invalidTemporalConversionsThrowSQLException(cursorType: Int) {
        withRows("SELECT 'invalid'", cursorType) { rows ->
            listOf(
                LocalDateTime::class.java, LocalDate::class.java, LocalTime::class.java,
                Date::class.java, Time::class.java, Timestamp::class.java
            ).forEach { type ->
                val failure = assertFailsWith<SQLException> { rows.getObject(1, type) }
                assertEquals("22018", failure.sqlState)
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun localTimeRejectsDateAndDateTimeText(cursorType: Int) {
        withRows("SELECT '2024-03-05', '2024-03-05 06:07:08', '2024-03-05T06:07:08'", cursorType) { rows ->
            for (column in 1..3) {
                val failure = assertFailsWith<SQLException> { rows.getObject(column, LocalTime::class.java) }
                assertEquals("22018", failure.sqlState)
                assertFalse(rows.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun nullAndAlreadyCompatibleValuesKeepTheirMeaning(cursorType: Int) {
        withRows("SELECT NULL, x'0102'", cursorType) { rows ->
            assertNull(rows.getObject(1, Int::class.javaObjectType))
            assertTrue(rows.wasNull())
            assertContentEquals(byteArrayOf(1, 2), rows.getObject(2, ByteArray::class.java))
        }
    }

    private fun withTimeZone(zone: String, block: () -> Unit) {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            block()
        } finally {
            TimeZone.setDefault(original)
        }
    }

    private fun withRows(sql: String, cursorType: Int, block: (ResultSet) -> Unit) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.createStatement(cursorType, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.executeQuery(sql).use { rows ->
                    assertTrue(rows.next())
                    block(rows)
                }
            }
        }
    }
}
