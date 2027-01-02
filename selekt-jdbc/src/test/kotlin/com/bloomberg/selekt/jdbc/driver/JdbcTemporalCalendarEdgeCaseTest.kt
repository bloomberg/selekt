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

import java.sql.Connection
import java.sql.Date
import java.sql.SQLException
import java.sql.Time
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.Properties
import java.util.SimpleTimeZone
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

@Suppress("NestedBlockDepth")
internal class JdbcTemporalCalendarEdgeCaseTest {
    @Test
    fun calendarBindingsAndReadsUseTheSameChronologyAndGregorianCutover() {
        val utc = TimeZone.getTimeZone("UTC")
        val cases = listOf(
            GregorianCalendar(utc) to "1500-02-29",
            GregorianCalendar(utc).apply { gregorianChange = java.util.Date(Long.MIN_VALUE) } to "1500-02-28",
            Calendar.getInstance(utc, Locale.forLanguageTag("th-TH-u-ca-buddhist")) to "2567-03-05",
            Calendar.getInstance(utc, Locale.forLanguageTag("ja-JP-u-ca-japanese")).apply {
                timeInMillis = Instant.parse("2024-03-05T00:00:00Z").toEpochMilli()
            } to "0006-03-05"
        )
        connect().use { connection ->
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                cases.forEach { (calendar, text) ->
                    calendar.isLenient = false
                    val before = calendar.clone()
                    val dateMillis = calendarMillis(calendar, text)
                    val timestampMillis = calendarMillis(calendar, text, 6, 7, 8) + 123
                    val timestamp = Timestamp(timestampMillis).also { it.nanos = 123_456_789 }
                    statement.setDate(1, Date(dateMillis), calendar)
                    statement.setTimestamp(2, timestamp, calendar)
                    statement.setTime(3, Time(22_028_000L), calendar)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals(text, rows.getString(1))
                        assertEquals("$text 06:07:08.123456789", rows.getString(2))
                        assertEquals(dateMillis, rows.getDate(1, calendar).time)
                        assertEquals(timestamp.toInstant(), rows.getTimestamp(2, calendar).toInstant())
                        assertEquals("06:07:08", rows.getString(3))
                        assertEquals(22_028_000L, rows.getTime(3, calendar).time)
                    }
                    assertEquals(before, calendar, "Calendar was changed for $text")
                }
            }
        }
    }

    @Test
    fun calendarOverloadsRetainCustomTimeZoneRules() {
        val calendar = GregorianCalendar(SimpleTimeZone(20_700_000, "application-local"))
        val before = calendar.clone()
        val instant = Instant.parse("2024-03-05T00:22:08.123456789Z")
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                statement.setTimestamp(1, Timestamp.from(instant), calendar)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("2024-03-05 06:07:08.123456789", rows.getString(1))
                    assertEquals(instant, rows.getTimestamp(1, calendar).toInstant())
                }
            }
        }
        assertEquals(before, calendar)
    }

    @Test
    fun calendarBindingsIgnoreManualOffsetFieldsForSameAndDifferentInstants() {
        val zone = ZoneId.of("America/New_York")
        val format = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).toFormatter(Locale.ROOT)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                listOf(1, 2, 3).forEach { mask ->
                    val calendar = GregorianCalendar(TimeZone.getTimeZone(zone)).apply {
                        clear()
                        set(2024, Calendar.MARCH, 5, 6, 7, 8)
                        set(Calendar.MILLISECOND, 123)
                        if (mask and 1 != 0) {
                            set(Calendar.ZONE_OFFSET, 7_200_000)
                        }
                        if (mask and 2 != 0) {
                            set(Calendar.DST_OFFSET, 3_600_000)
                        }
                    }
                    val resolved = calendar.timeInMillis
                    calendar.get(Calendar.ERA)
                    val before = calendar.clone()
                    val fields = (0 until Calendar.FIELD_COUNT).map(calendar::isSet)
                    listOf(0, 1000).forEach { delta ->
                        val timestamp = Timestamp(resolved + delta).also { it.nanos = 123_456_789 }
                        val expected = LocalDateTime.ofInstant(timestamp.toInstant(), zone)
                        statement.setTimestamp(1, timestamp, calendar)
                        statement.setTime(2, Time(timestamp.time), calendar)
                        statement.setDate(3, Date(timestamp.time), calendar)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(expected.format(format), rows.getString(1))
                            assertEquals(expected.format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)),
                                rows.getString(2))
                            assertEquals(expected.toLocalDate().toString(), rows.getString(3))
                            assertEquals(timestamp.toInstant(), rows.getTimestamp(1, calendar).toInstant())
                        }
                    }
                    assertEquals(fields, (0 until Calendar.FIELD_COUNT).map(calendar::isSet))
                    assertEquals(before, calendar)
                }
            }
        }
    }

    @Test
    fun gregorianFormattingPreservesUnresolvedFieldsAndStrictValidation() {
        val zone = ZoneId.of("America/New_York")
        val unresolved = GregorianCalendar(TimeZone.getTimeZone(zone)).apply {
            clear()
            set(Calendar.ERA, GregorianCalendar.AD)
            set(2024, Calendar.MARCH, 5)
        }
        val strict = GregorianCalendar(TimeZone.getTimeZone(zone)).apply {
            clear()
            isLenient = false
            set(2024, Calendar.FEBRUARY, 30)
        }
        val unresolvedBefore = unresolved.clone()
        val unresolvedFields = (0 until Calendar.FIELD_COUNT).map(unresolved::isSet)
        val strictBefore = strict.clone()
        val strictFields = (0 until Calendar.FIELD_COUNT).map(strict::isSet)
        val timestamp = Timestamp.from(Instant.parse("2024-03-05T06:07:08.123456789Z"))
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                statement.setTimestamp(1, timestamp, unresolved)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("2024-03-05 01:07:08.123456789", rows.getString(1))
                    assertEquals(timestamp.toInstant(), rows.getTimestamp(1, unresolved).toInstant())
                    assertEquals("22007", assertFailsWith<SQLException> {
                        rows.getTimestamp(1, strict)
                    }.sqlState)
                }
                assertEquals("22007", assertFailsWith<SQLException> {
                    statement.setTimestamp(1, timestamp, strict)
                }.sqlState)
                statement.setTime(1, Time(timestamp.time), strict)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("01:07:08", rows.getString(1))
                }
            }
        }
        assertEquals(unresolvedFields, (0 until Calendar.FIELD_COUNT).map(unresolved::isSet))
        assertEquals(strictFields, (0 until Calendar.FIELD_COUNT).map(strict::isSet))
        assertEquals(unresolvedBefore, unresolved)
        assertEquals(strictBefore, strict)
    }

    @Test
    fun calendarFormattingDoesNotOverflowWhenOffsetMovesBeyondTheLargestEpochMillisecond() {
        val format = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).toFormatter(Locale.ROOT)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                listOf(-1234, 0, 1234).forEach { offset ->
                    val calendar = GregorianCalendar(SimpleTimeZone(offset, "boundary-offset"))
                    val before = calendar.clone()
                    listOf(807_000_000, 807_999_999).forEach { nanos ->
                        val timestamp = Timestamp(Long.MAX_VALUE).also { it.nanos = nanos }
                        val expected = LocalDateTime.ofInstant(
                            timestamp.toInstant().plusMillis(offset.toLong()), ZoneOffset.UTC
                        ).format(format)
                        statement.setTimestamp(1, timestamp, calendar)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(expected, rows.getString(1))
                            assertEquals(timestamp.toInstant(), rows.getTimestamp(1, calendar).toInstant())
                        }
                    }
                    val beyond = Timestamp(Long.MAX_VALUE).toInstant().plusNanos(1_000_000)
                    val invalid = LocalDateTime.ofInstant(beyond.plusMillis(offset.toLong()), ZoneOffset.UTC)
                        .format(format)
                    listOf(false, true).forEach { lenient ->
                        val readingCalendar = (calendar.clone() as Calendar).apply { isLenient = lenient }
                        val readingBefore = readingCalendar.clone()
                        statement.setString(1, invalid)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals("22007", assertFailsWith<SQLException> {
                                rows.getTimestamp(1, readingCalendar)
                            }.sqlState)
                        }
                        assertEquals(readingBefore, readingCalendar)
                    }
                    assertEquals(before, calendar)
                }
            }
        }
    }

    @Test
    fun modifiedFutureZoneOffsetsRoundTripWithoutChangingStrictOrLenientCalendars() {
        val instants = listOf(
            Instant.parse("2040-07-05T12:30:00.123456789Z"),
            Instant.parse("2040-11-05T12:30:00.123456789Z"),
            Instant.parse("2040-11-05T04:59:56.999999999Z")
        )
        val format = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).toFormatter(Locale.ROOT)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                listOf(-1234, 1234, 3_600_000, 86_400_000).forEach { rawDelta ->
                    val zone = TimeZone.getTimeZone("America/New_York").apply { rawOffset += rawDelta }
                    listOf(false, true).forEach { lenient ->
                        val calendar = GregorianCalendar(zone).apply { isLenient = lenient }
                        val before = calendar.clone()
                        val fields = (0 until Calendar.FIELD_COUNT).map(calendar::isSet)
                        instants.forEach { instant ->
                            val timestamp = Timestamp.from(instant)
                            val offset = (zone.clone() as TimeZone).getOffset(timestamp.time)
                            val expected = LocalDateTime.ofInstant(instant.plusMillis(offset.toLong()), ZoneOffset.UTC)
                                .format(format)
                            statement.setTimestamp(1, timestamp, calendar)
                            statement.executeQuery().use { rows ->
                                assertTrue(rows.next())
                                assertEquals(expected, rows.getString(1), "$instant with $rawDelta ms raw change")
                                assertEquals(instant, rows.getTimestamp(1, calendar).toInstant(),
                                    "$instant with $rawDelta ms raw change, lenient=$lenient")
                            }
                        }
                        assertEquals(fields, (0 until Calendar.FIELD_COUNT).map(calendar::isSet))
                        assertEquals(before, calendar)
                    }
                }
            }
        }
    }

    @Test
    fun standardZoneQueriesRetainActualRulesAndCustomZoneSubclassIsolation() {
        val zones = listOf(
            TimeZone.getTimeZone("America/New_York"),
            TimeZone.getTimeZone("America/New_York").apply { rawOffset += 1234 },
            SimpleTimeZone(1234, "custom-offset"),
            CountingTimeZone()
        )
        val instants = listOf(
            Instant.parse("2024-03-10T07:30:00.123456789Z"),
            Instant.parse("2040-11-04T06:30:00.999999999Z")
        )
        val format = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).toFormatter(Locale.ROOT)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                zones.forEach { zone ->
                    val calendar = GregorianCalendar(zone)
                    val before = calendar.clone()
                    val fields = (0 until Calendar.FIELD_COUNT).map(calendar::isSet)
                    val queries = (zone as? CountingTimeZone)?.offsetQueries
                    instants.forEach { instant ->
                        val timestamp = Timestamp.from(instant)
                        val offset = (zone.clone() as TimeZone).getOffset(timestamp.time)
                        val expected = LocalDateTime.ofInstant(instant.plusMillis(offset.toLong()), ZoneOffset.UTC)
                        statement.setDate(1, Date(timestamp.time), calendar)
                        statement.setTime(2, Time(timestamp.time), calendar)
                        statement.setTimestamp(3, timestamp, calendar)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(expected.toLocalDate().toString(), rows.getString(1))
                            assertEquals(expected.format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)),
                                rows.getString(2))
                            assertEquals(expected.format(format), rows.getString(3))
                            assertEquals(instant, rows.getTimestamp(3, calendar).toInstant())
                        }
                    }
                    assertEquals(fields, (0 until Calendar.FIELD_COUNT).map(calendar::isSet))
                    assertEquals(before, calendar)
                    assertEquals(queries, (zone as? CountingTimeZone)?.offsetQueries)
                }
            }
        }
    }

    private class CountingTimeZone : SimpleTimeZone(1234, "counting-offset") {
        var offsetQueries = 0

        override fun getOffset(date: Long): Int {
            ++offsetQueries
            return super.getOffset(date)
        }
    }

    @Test
    fun calendarTimestampOffsetsPreserveSubsecondCarriesAndNegativeEpochs() {
        val instants = listOf(
            Instant.ofEpochSecond(-2), Instant.ofEpochSecond(-1, 1), Instant.ofEpochSecond(-1, 999_999_999),
            Instant.EPOCH, Instant.ofEpochSecond(0, 1), Instant.ofEpochSecond(0, 123_456_789),
            Instant.ofEpochSecond(0, 999_999_999), Instant.ofEpochSecond(1)
        )
        val format = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).toFormatter(Locale.ROOT)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                listOf(-1234, 1234, -1000, 1000, 0).forEach { offset ->
                    val calendar = GregorianCalendar(SimpleTimeZone(offset, "subsecond-offset"))
                    val before = calendar.clone()
                    instants.forEach { instant ->
                        val expected = LocalDateTime.ofInstant(instant.plusMillis(offset.toLong()), ZoneOffset.UTC)
                            .format(format)
                        statement.setTimestamp(1, Timestamp.from(instant), calendar)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(expected, rows.getString(1), "$instant with $offset ms offset")
                            assertEquals(instant, rows.getTimestamp(1, calendar).toInstant())
                        }
                    }
                    assertEquals(before, calendar)
                }
            }
        }
    }

    @Test
    fun calendarBindingsRetainYearWidthAndNanosecondPrecision() {
        val fractions = mapOf(
            0 to "0", 1 to "000000001", 1000 to "000001", 1_000_000 to "001",
            100_000_000 to "1", 123_400_000 to "1234", 999_999_999 to "999999999"
        )
        connect().use { connection ->
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                listOf(1, 999, 1000, 9999, 10_000, 100_000).forEach { year ->
                    val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                        clear()
                        set(year, Calendar.MARCH, 5, 6, 7, 8)
                    }
                    val millis = calendar.timeInMillis
                    val before = calendar.clone()
                    val date = LocalDate.of(year, 3, 5).format(DateTimeFormatter.ISO_LOCAL_DATE)
                    fractions.forEach { (nanos, fraction) ->
                        val timestamp = Timestamp(millis).also { it.nanos = nanos }
                        statement.setDate(1, Date(timestamp.time), calendar)
                        statement.setTimestamp(2, timestamp, calendar)
                        statement.setTime(3, Time(timestamp.time), calendar)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(date, rows.getString(1))
                            assertEquals("$date 06:07:08.$fraction", rows.getString(2))
                            assertEquals("06:07:08", rows.getString(3))
                            assertEquals(timestamp.toInstant(), rows.getTimestamp(2, calendar).toInstant())
                        }
                    }
                    assertEquals(before, calendar)
                }
            }
        }
    }

    @Test
    fun invalidCalendarDatesAndTimesAreRejectedEvenWhenCalendarIsLenient() {
        val invalidDates = listOf(
            "2023-02-29", "2024-02-30", "2024-00-01", "2024-13-01", "2024-01-00", "2024-01-32",
            "0000-01-01", "1582-10-10"
        )
        val invalidTimestamps = listOf(
            "2024-02-30 12:00:00", "2024-02-29 24:00:00", "2024-02-29 23:60:00", "2024-02-29 23:59:60",
            "2024-02-29 23:59:59.", "2024-02-29 23:59:59.1234567890", "2024-02-29 23:59:59.12.345"
        )
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                listOf(false, true).forEach { lenient ->
                    val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { isLenient = lenient }
                    val before = calendar.clone()
                    invalidDates.forEach { value ->
                        statement.setString(1, value)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals("22007", assertFailsWith<SQLException>(value) {
                                rows.getDate(1, calendar)
                            }.sqlState)
                            assertFalse(rows.wasNull())
                        }
                    }
                    invalidTimestamps.forEach { value ->
                        statement.setString(1, value)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals("22007", assertFailsWith<SQLException>(value) {
                                rows.getTimestamp(1, calendar)
                            }.sqlState)
                        }
                    }
                    assertEquals(before, calendar)
                }
            }
        }
    }

    @Test
    fun calendarDstGapsAndOverlapsRespectLeniencyWithoutChangingTheCaller() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT '2024-03-10 02:30:00.123456789', '2024-11-03 01:30:00.123456789'")
                    .use { rows ->
                        assertTrue(rows.next())
                        listOf(false, true).forEach { lenient ->
                            val calendar = GregorianCalendar(TimeZone.getTimeZone("America/New_York")).apply {
                                isLenient = lenient
                            }
                            val before = calendar.clone()
                            if (lenient) {
                                assertEquals(Instant.parse("2024-03-10T07:30:00.123456789Z"),
                                    rows.getTimestamp(1, calendar).toInstant())
                            } else {
                                assertEquals("22007", assertFailsWith<SQLException> {
                                    rows.getTimestamp(1, calendar)
                                }.sqlState)
                            }
                            assertEquals(Instant.parse("2024-11-03T06:30:00.123456789Z"),
                                rows.getTimestamp(2, calendar).toInstant())
                            assertEquals(before, calendar)
                        }
                    }
            }
        }
    }

    @Test
    fun aGapAtTheStartOfTheMonthDoesNotRejectOtherDates() {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Asia/Amman")).apply { isLenient = false }
        val before = calendar.clone()
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT '2011-04-02'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Instant.parse("2011-04-01T21:00:00Z").toEpochMilli(), rows.getDate(1, calendar).time)
                }
            }
        }
        assertEquals(before, calendar)
    }

    @Test
    fun calendarEraIsExplicitAndCannotSilentlyChangeWhenBinding() {
        val ad = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        val bc = (ad.clone() as Calendar).apply {
            set(Calendar.ERA, GregorianCalendar.BC)
            set(Calendar.YEAR, 4)
        }
        val before = bc.clone()
        val instant = Timestamp(calendarMillis(bc, "0004-03-05", 6, 7, 8))
        connect().use { connection ->
            connection.prepareStatement("SELECT ?, ?").use { statement ->
                assertEquals("22007", assertFailsWith<SQLException> {
                    statement.setTimestamp(1, instant, ad)
                }.sqlState)
                statement.setDate(1, Date(calendarMillis(bc, "0004-03-05")), bc)
                statement.setTimestamp(2, instant, bc)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("0004-03-05", rows.getString(1))
                    assertEquals("0004-03-05 06:07:08.0", rows.getString(2))
                    assertEquals(instant.time, rows.getTimestamp(2, bc).time)
                    assertEquals(calendarMillis(bc, "0004-03-05"), rows.getDate(1, bc).time)
                }
            }
        }
        assertEquals(before, bc)
    }

    @Test
    fun ordinaryTimestampsValidateGregorianFieldsBeforeJdkNormalization() {
        val validDates = listOf("1600-02-29", "1900-02-28", "2000-02-29", "2024-04-30", "2024-12-31")
        val invalid = listOf(
            "1700-02-29 12:00:00", "1900-02-29 12:00:00", "2100-02-29 12:00:00", "2024-04-31 12:00:00",
            "2024-00-01 12:00:00", "2024-13-01 12:00:00", "2024-01-00 12:00:00", "2024-01-32 12:00:00",
            "2024-01-01 24:00:00", "2024-01-01 23:60:00", "2024-01-01 23:59:60", "2024-4-31 1:2:3"
        )
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                validDates.forEach { date ->
                    val expected = Timestamp.valueOf("$date 23:59:59.123456789")
                    listOf(' ', 'T').forEach { separator ->
                        statement.setString(1, "$date${separator}23:59:59.123456789")
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals(expected, rows.getTimestamp(1))
                        }
                    }
                }
                invalid.forEach { value ->
                    listOf(value, value.replace(' ', 'T')).forEach { text ->
                        statement.setString(1, text)
                        statement.executeQuery().use { rows ->
                            assertTrue(rows.next())
                            assertEquals("22007", assertFailsWith<SQLException>(text) { rows.getTimestamp(1) }.sqlState)
                            assertFalse(rows.wasNull())
                        }
                    }
                }
            }
        }
    }

    @Test
    fun localNonPositiveYearsAndInvalidNumericEpochsNeverNormalizeSilently() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '0000-01-01', '-0001-01-01', '0000-01-01 00:00:00', '-0001-01-01T00:00:00', " +
                        "1e999, 1e20, '9223372036854775808', '-9223372036854775809'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertFailsWith<SQLException> { rows.getDate(1) }
                    assertFailsWith<SQLException> { rows.getDate(2) }
                    for (column in 3..8) {
                        assertEquals("22007", assertFailsWith<SQLException> { rows.getTimestamp(column) }.sqlState)
                    }
                }
            }
        }
    }

    @Test
    fun epochAndOffsetTimestampsAreIndependentOfTheCalendarTimeZone() {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Pacific/Apia"))
        val before = calendar.clone()
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT -9223372036854775808, 9223372036854775807, " +
                        "'2024-03-05T06:07:08.123456789+02:00'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Long.MIN_VALUE, rows.getTimestamp(1, calendar).time)
                    assertEquals(Long.MAX_VALUE, rows.getTimestamp(2, calendar).time)
                    assertEquals(Instant.parse("2024-03-05T04:07:08.123456789Z"),
                        rows.getTimestamp(3, calendar).toInstant())
                }
            }
        }
        assertEquals(before, calendar)
    }

    @Test
    fun calendarEraBoundariesAndOutOfRangeYearsCannotWrapSilently() {
        val utc = TimeZone.getTimeZone("UTC")
        val japanese = Calendar.getInstance(utc, Locale.forLanguageTag("ja-JP-u-ca-japanese")).apply {
            timeInMillis = Instant.parse("2024-03-05T00:00:00Z").toEpochMilli()
        }
        val gregorian = GregorianCalendar(utc)
        val beforeJapanese = japanese.clone()
        val beforeGregorian = gregorian.clone()
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '0001-01-01', '0001-05-01', '+999999999-01-01', " +
                        "'+999999999-01-01T00:00:00', '+100000-01-01T00:00:00'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertFailsWith<SQLException> { rows.getDate(1, japanese) }
                    assertEquals(Instant.parse("2019-05-01T00:00:00Z").toEpochMilli(),
                        rows.getDate(2, japanese).time)
                    assertEquals("22007", assertFailsWith<SQLException> { rows.getDate(3, gregorian) }.sqlState)
                    assertEquals("22007", assertFailsWith<SQLException> { rows.getTimestamp(4, gregorian) }.sqlState)
                    assertEquals(calendarMillis(gregorian, "100000-01-01"), rows.getTimestamp(5, gregorian).time)
                }
            }
        }
        assertEquals(beforeJapanese, japanese)
        assertEquals(beforeGregorian, gregorian)
    }

    @Test
    fun ordinaryTemporalReadsRetainRepresentableLargeYearsAndRejectMillisecondOverflow() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '+292278994-01-01', '292278994-01-01 06:07:08.123456789', " +
                        "'+292278995-01-01', '+999999999-01-01T00:00:00'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(292_278_994, rows.getDate(1).toLocalDate().year)
                    val timestamp = rows.getTimestamp(2)
                    assertEquals(292_278_994, timestamp.toLocalDateTime().year)
                    assertEquals(123_456_789, timestamp.nanos)
                    assertEquals("22007", assertFailsWith<SQLException> { rows.getDate(3) }.sqlState)
                    assertEquals("22007", assertFailsWith<SQLException> { rows.getTimestamp(4) }.sqlState)
                }
            }
        }
    }

    @Test
    fun unpaddedJdbcTimestampsAndIsoMinutePrecisionRemainReadable() {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        val before = calendar.clone()
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '2024-3-5 6:7:8.123456789', '2024-03-05T06:07', '1500-2-29 6:7:8.123'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Timestamp.valueOf("2024-3-5 6:7:8.123456789"), rows.getTimestamp(1))
                    assertEquals(Timestamp.valueOf("2024-03-05 06:07:00"), rows.getTimestamp(2))
                    assertEquals(calendarMillis(calendar, "1500-02-29", 6, 7, 8) + 123,
                        rows.getTimestamp(3, calendar).time)
                }
            }
        }
        assertEquals(before, calendar)
    }

    @Test
    fun lowercaseIsoSeparatorsAndUtcOffsetsRemainReadable() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '2024-03-05t06:07:08.123', '2024-03-05t06:07:08.123z', " +
                        "'2024-03-05t06:07:08.123+02:00'"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Timestamp.valueOf("2024-03-05 06:07:08.123"), rows.getTimestamp(1))
                    assertEquals(Instant.parse("2024-03-05T06:07:08.123Z"), rows.getTimestamp(2).toInstant())
                    assertEquals(Instant.parse("2024-03-05T04:07:08.123Z"), rows.getTimestamp(3).toInstant())
                }
            }
        }
    }

    @Test
    fun defaultHistoricalTimestampBindingsRetainTheLegacyJulianFieldsAndNanoseconds() {
        val timestamps = listOf(
            Timestamp.valueOf("1500-02-29 06:07:08.123456789"),
            Timestamp.valueOf("1582-10-04 23:59:59.123456789"),
            Timestamp.valueOf("1582-10-15 00:00:00.987654321"),
            Timestamp.valueOf("0001-01-01 00:00:00.0")
        )
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                timestamps.forEach { expected ->
                    statement.setTimestamp(1, expected)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals(expected.toString(), rows.getString(1))
                        assertEquals(expected, rows.getTimestamp(1))
                    }
                }
            }
        }
    }

    @Test
    fun defaultHistoricalTimestampParsingRejectsSkippedDaysAndInvalidJulianDates() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '1582-10-10 12:00:00', '1500-02-30 12:00:00', '1501-02-29 12:00:00'"
                ).use { rows ->
                    assertTrue(rows.next())
                    for (column in 1..3) {
                        assertEquals("22007", assertFailsWith<SQLException> { rows.getTimestamp(column) }.sqlState)
                    }
                }
            }
        }
    }

    @Test
    fun defaultHistoricalDateBindingsRoundTripTheirLegacyJulianFields() {
        val dates = listOf("1500-02-29", "1582-10-04", "1582-10-15", "0001-01-01").map(Date::valueOf)
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                dates.forEach { expected ->
                    statement.setDate(1, expected)
                    statement.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals(expected.toString(), rows.getString(1))
                        assertEquals(expected, rows.getDate(1))
                    }
                }
            }
        }
    }

    @Test
    fun defaultHistoricalDateParsingRejectsSkippedDaysAndInvalidJulianDates() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT '1582-10-10', '1500-02-30', '1501-02-29'").use { rows ->
                    assertTrue(rows.next())
                    for (column in 1..3) {
                        assertEquals("22007", assertFailsWith<SQLException> { rows.getDate(column) }.sqlState)
                    }
                }
            }
        }
    }

    private fun calendarMillis(
        calendar: Calendar,
        date: String,
        hour: Int = 0,
        minute: Int = 0,
        second: Int = 0
    ): Long = (calendar.clone() as Calendar).run {
        val era = get(Calendar.ERA)
        clear()
        set(Calendar.ERA, era)
        val fields = date.split('-')
        set(fields[0].toInt(), fields[1].toInt() - 1, fields[2].toInt(),
            hour, minute, second)
        set(Calendar.MILLISECOND, 0)
        timeInMillis
    }

    private fun connect(): Connection = assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties()))
}
