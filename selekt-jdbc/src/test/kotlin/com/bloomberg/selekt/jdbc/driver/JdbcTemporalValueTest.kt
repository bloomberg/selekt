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
import java.util.Calendar
import java.util.Properties
import java.util.TimeZone
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated

@Isolated
internal class JdbcTemporalValueTest {
    @Test
    fun calendarGettersInterpretTextInTheRequestedTimeZone() = withTimeZone("America/New_York") {
        connect().use { connection ->
            val calendar = utcCalendar()
            val before = calendar.timeInMillis
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT '2024-03-05' AS day, '06:07:08' AS clock, " +
                        "'2024-03-05 06:07:08.123456789' AS stamp"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Instant.parse("2024-03-05T00:00:00Z").toEpochMilli(), rows.getDate(1, calendar).time)
                    assertEquals(rows.getDate(1, calendar), rows.getDate("day", calendar))
                    assertEquals(Instant.parse("1970-01-01T06:07:08Z").toEpochMilli(), rows.getTime(2, calendar).time)
                    assertEquals(rows.getTime(2, calendar), rows.getTime("clock", calendar))
                    val expected = Instant.parse("2024-03-05T06:07:08.123456789Z")
                    assertEquals(expected, rows.getTimestamp(3, calendar).toInstant())
                    assertEquals(expected, rows.getTimestamp("stamp", calendar).toInstant())
                }
            }
            assertEquals(before, calendar.timeInMillis)
        }
    }

    @Test
    fun calendarSettersStoreWallTimeInTheRequestedTimeZone() = withTimeZone("America/New_York") {
        connect().use { connection ->
            val calendar = utcCalendar()
            val before = calendar.timeInMillis
            val instant = Instant.parse("2024-03-05T06:07:08.123456789Z")
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                statement.setDate(1, Date(Instant.parse("2024-03-05T00:00:00Z").toEpochMilli()), calendar)
                statement.setTime(2, Time(Instant.parse("1970-01-01T06:07:08Z").toEpochMilli()), calendar)
                statement.setTimestamp(3, Timestamp.from(instant), calendar)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("2024-03-05", rows.getString(1))
                    assertEquals("06:07:08", rows.getString(2))
                    assertEquals("2024-03-05 06:07:08.123456789", rows.getString(3))
                    assertEquals(instant, rows.getTimestamp(3, calendar).toInstant())
                }
            }
            assertEquals(before, calendar.timeInMillis)
        }
    }

    @Test
    fun calendarBindingIsIndependentOfDefaultTimeZoneDstGaps() = withTimeZone("Europe/London") {
        connect().use { connection ->
            connection.prepareStatement("SELECT ?").use { statement ->
                statement.setTimestamp(1, Timestamp.from(Instant.parse("2024-03-31T01:30:00Z")), utcCalendar())
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("2024-03-31 01:30:00.0", rows.getString(1))
                }
            }
        }
    }

    @Test
    fun signedEpochMillisecondsAndJulianDaysAreReadable() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT -86400000, '-86400000', '+86400000', 2460374.5").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(-86_400_000L, assertNotNull(rows.getTimestamp(1)).time)
                    assertEquals(-86_400_000L, assertNotNull(rows.getTimestamp(2)).time)
                    assertEquals(86_400_000L, assertNotNull(rows.getTimestamp(3)).time)
                    assertEquals(1_709_596_800_000L, assertNotNull(rows.getTimestamp(4)).time)
                }
            }
        }
    }

    @Test
    fun invalidTemporalValuesThrowAndOnlySqlNullReturnsNull() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT 'garbage', '2024-03-05', NULL").use { rows ->
                    assertTrue(rows.next())
                    assertFailsWith<SQLException> { rows.getDate(1) }
                    assertFailsWith<SQLException> { rows.getTime(1, utcCalendar()) }
                    assertFailsWith<SQLException> { rows.getTimestamp(1) }
                    assertFailsWith<SQLException> { rows.getTimestamp(2) }
                    assertNull(rows.getDate(3))
                    assertTrue(rows.wasNull())
                    assertNull(rows.getTime(3, utcCalendar()))
                    assertTrue(rows.wasNull())
                    assertNull(rows.getTimestamp(3))
                    assertTrue(rows.wasNull())
                }
            }
        }
    }

    @Test
    fun utilDateAndInstantHaveExplicitRoundTrippableBindings() {
        connect().use { connection ->
            val instant = Instant.parse("2023-11-14T22:13:20.123456789Z")
            connection.prepareStatement("SELECT ?, ?").use { statement ->
                statement.setObject(1, java.util.Date(instant.toEpochMilli()))
                statement.setObject(2, instant)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals(instant.toEpochMilli(), rows.getLong(1))
                    assertEquals(instant.toEpochMilli(), assertNotNull(rows.getTimestamp(1)).time)
                    assertEquals(instant, assertNotNull(rows.getTimestamp(2)).toInstant())
                }
            }
        }
    }

    @Test
    fun timestampParsingAcceptsExplicitOffsets() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT '2024-03-05T06:07:08.123456789+02:00'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Instant.parse("2024-03-05T04:07:08.123456789Z"),
                        assertNotNull(rows.getTimestamp(1, utcCalendar())).toInstant())
                }
            }
        }
    }

    @Test
    fun repeatedStrftimeSecondsAreParsedWithoutLosingTheFraction() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT strftime('%Y-%m-%d %H:%M:%S.%f', '2024-03-05 06:07:08.123')"
                ).use { rows ->
                    assertTrue(rows.next())
                    assertEquals(Instant.parse("2024-03-05T06:07:08.123Z"),
                        assertNotNull(rows.getTimestamp(1, utcCalendar())).toInstant())
                }
            }
        }
    }

    @Test
    fun defaultSqlTemporalBindingsKeepTheirTextFormatAndNanoseconds() {
        connect().use { connection ->
            val timestamp = Timestamp.valueOf("2024-03-05 06:07:08.123456789")
            connection.prepareStatement("SELECT ?, ?, ?").use { statement ->
                statement.setDate(1, Date.valueOf("2024-03-05"))
                statement.setTime(2, Time.valueOf("06:07:08"))
                statement.setTimestamp(3, timestamp)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertEquals("2024-03-05", rows.getString(1))
                    assertEquals("06:07:08", rows.getString(2))
                    assertEquals(timestamp.toString(), rows.getString(3))
                    assertEquals(timestamp, rows.getTimestamp(3))
                }
            }
        }
    }

    private fun utcCalendar(): Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))

    private fun connect(): Connection = assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties()))

    private fun withTimeZone(id: String, block: () -> Unit) {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(id))
            block()
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}
