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

package com.bloomberg.selekt.jdbc.util

import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import java.sql.Date
import java.sql.SQLDataException
import java.sql.Time
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoField
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToLong

internal object TemporalValues {
    private const val UNIX_EPOCH_JULIAN_DAY = 2_440_587.5
    private const val MILLIS_PER_DAY = 86_400_000.0
    private const val NANOS_PER_MILLISECOND = 1_000_000
    private const val MAX_FRACTION_DIGITS = 9
    private val signedInteger = Regex("""[+-]?\d+""")
    private val repeatedSeconds = Regex("""^(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:)(\d{2})\.\2\.(\d+)$""")
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val timestampFormat = DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd HH:mm:ss")
        .appendFraction(ChronoField.NANO_OF_SECOND, 1, MAX_FRACTION_DIGITS, true).toFormatter(Locale.ROOT)

    fun formatDate(value: Date?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            Instant.ofEpochMilli(it.time).atZone(calendar.timeZone.toZoneId()).toLocalDate().toString()
        }
    }

    fun formatTime(value: Time?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            Instant.ofEpochMilli(it.time).atZone(calendar.timeZone.toZoneId()).format(timeFormat)
        }
    }

    fun formatTimestamp(value: Timestamp?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            it.toInstant().atZone(calendar.timeZone.toZoneId()).format(timestampFormat)
        }
    }

    fun date(value: Any, calendar: Calendar? = null): Date = parsed("date") {
        when (value) {
            is Number -> Date(epochMillis(value))
            is String -> dateText(value.trim(), calendar)
            else -> error("Unsupported date value")
        }
    }

    fun time(value: Any, calendar: Calendar? = null): Time = parsed("time") {
        when (value) {
            is Number -> Time(epochMillis(value))
            is String -> timeText(value.trim(), calendar)
            else -> error("Unsupported time value")
        }
    }

    fun timestamp(value: Any, calendar: Calendar? = null): Timestamp = parsed("timestamp") {
        when (value) {
            is Number -> Timestamp(epochMillis(value))
            is String -> timestampText(value.trim(), calendar)
            else -> error("Unsupported timestamp value")
        }
    }

    private fun dateText(value: String, calendar: Calendar?): Date {
        if (signedInteger.matches(value)) {
            return Date(value.toLong())
        }
        val local = try {
            LocalDate.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
        return when {
            local == null -> Date(timestampText(value, calendar).time)
            calendar == null -> Date.valueOf(local)
            else -> Date(calendarMillis(local.atStartOfDay(), calendar))
        }
    }

    private fun timeText(value: String, calendar: Calendar?): Time {
        if (signedInteger.matches(value)) {
            return Time(value.toLong())
        }
        val local = try {
            LocalTime.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
        return when {
            local == null -> Time(timestampText(value, calendar).time)
            calendar == null -> Time.valueOf(local)
            else -> Time(calendarMillis(LocalDate.ofEpochDay(0).atTime(local), calendar))
        }
    }

    private fun timestampText(value: String, calendar: Calendar?): Timestamp {
        if (signedInteger.matches(value)) {
            return Timestamp(value.toLong())
        }
        // Some strftime formats repeat %S before %f, which itself contains seconds and a fraction.
        val normalized = repeatedSeconds.replace(value, "$1$2.$3").replaceFirst(' ', 'T')
        val offset = try {
            OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        } catch (_: DateTimeParseException) {
            null
        }
        return if (offset != null) {
            Timestamp.from(offset.toInstant())
        } else {
            val local = LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            if (calendar == null) {
                Timestamp.valueOf(local)
            } else {
                Timestamp(calendarMillis(local, calendar)).also { it.nanos = local.nano }
            }
        }
    }

    private fun calendarMillis(local: LocalDateTime, calendar: Calendar): Long = (calendar.clone() as Calendar).run {
        clear()
        set(local.year, local.monthValue - 1, local.dayOfMonth, local.hour, local.minute, local.second)
        set(Calendar.MILLISECOND, local.nano / NANOS_PER_MILLISECOND)
        timeInMillis
    }

    private fun epochMillis(value: Number): Long = if (value is Float || value is Double) {
        val millis = (value.toDouble() - UNIX_EPOCH_JULIAN_DAY) * MILLIS_PER_DAY
        require(millis.isFinite() && millis >= Long.MIN_VALUE.toDouble() && millis < Long.MAX_VALUE.toDouble()) {
            "Julian day is outside the timestamp range"
        }
        millis.roundToLong()
    } else {
        value.toLong()
    }

    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> parsed(kind: String, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        throw SQLExceptionMapper.mapException(SQLDataException("Invalid $kind value", "22007", e))
    }
}
