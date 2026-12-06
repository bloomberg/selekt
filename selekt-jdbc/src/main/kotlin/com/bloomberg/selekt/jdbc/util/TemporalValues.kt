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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.SimpleTimeZone
import java.util.TimeZone
import kotlin.math.roundToLong

internal object TemporalValues {
    private const val UNIX_EPOCH_JULIAN_DAY = 2_440_587.5
    private const val MILLIS_PER_DAY = 86_400_000.0
    private const val NANOS_PER_MILLISECOND = 1_000_000
    private const val MAX_FRACTION_DIGITS = 9
    private const val STANDARD_YEAR_DIGITS = 4
    private const val MAX_YEAR_DIGITS = 9
    private const val FIRST_PARTIAL_SQL_YEAR = 292_278_994
    private const val GREGORIAN_CUTOVER_YEAR = 1582
    private const val DATE_TEXT_CAPACITY = 16
    private const val TIME_TEXT_CAPACITY = 8
    private const val TIMESTAMP_TEXT_CAPACITY = 35
    private const val DEFAULT_GREGORIAN_CUTOVER_MILLIS = -12_219_292_800_000L
    private const val NANOS_PER_SECOND = 1_000_000_000
    private const val NO_GREGORIAN_OFFSET = Long.MIN_VALUE
    private val utc = TimeZone.getTimeZone("UTC")
    private val utcEpochCalendar = GregorianCalendar(utc).apply { timeInMillis = 0 }

    fun formatDate(value: Date?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            parsed("date") {
                gregorianDate(it, calendar) ?:
                    buildString(DATE_TEXT_CAPACITY) { appendDate(calendarSnapshot(it.time, calendar)) }
            }
        }
    }

    fun formatTime(value: Time?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            parsed("time") {
                gregorianTime(it, calendar) ?: run {
                    val snapshot = calendar.clone() as Calendar
                    snapshot.clear()
                    snapshot.timeInMillis = it.time
                    buildString(TIME_TEXT_CAPACITY) { appendTime(snapshot) }
                }
            }
        }
    }

    fun formatTimestamp(value: Timestamp?, calendar: Calendar?): String? = value?.let {
        if (calendar == null) { it.toString() } else {
            parsed("timestamp") {
                gregorianTimestamp(it, calendar) ?: run {
                    val snapshot = calendarSnapshot(it.time, calendar)
                    buildString(TIMESTAMP_TEXT_CAPACITY) {
                        appendDate(snapshot)
                        append(' ')
                        appendTime(snapshot)
                        append('.')
                        appendNanos(snapshot.get(Calendar.MILLISECOND) * NANOS_PER_MILLISECOND +
                            it.nanos % NANOS_PER_MILLISECOND)
                    }
                }
            }
        }
    }

    @Suppress("ReturnCount")
    private fun gregorianOffset(millis: Long, calendar: Calendar, needsDate: Boolean): Long {
        if (calendar.javaClass != GregorianCalendar::class.java) {
            return NO_GREGORIAN_OFFSET
        }
        if (needsDate) {
            if (!calendar.isLenient || millis < 0) {
                return NO_GREGORIAN_OFFSET
            }
            val gregorian = calendar as GregorianCalendar
            if (gregorian.gregorianChange.time != DEFAULT_GREGORIAN_CUTOVER_MILLIS ||
                calendar.compareTo(utcEpochCalendar) < 0) {
                return NO_GREGORIAN_OFFSET
            }
        }
        // Comparison reads resolved instants, while unresolved callers are normalized only on an internal clone.
        // For date fields, non-negative instants in the default chronology prove AD for caller and value.
        val zone = calendar.timeZone
        // Standard offset queries alter only internal caches; isolate user-defined implementations.
        val readableZone = if (zone.javaClass == utc.javaClass || zone.javaClass == SimpleTimeZone::class.java) {
            zone
        } else {
            zone.clone() as TimeZone
        }
        return readableZone.getOffset(millis).toLong()
    }

    @Suppress("MagicNumber")
    private fun gregorianDate(value: Date, calendar: Calendar): String? {
        val millis = value.time
        val offset = gregorianOffset(millis, calendar, needsDate = true)
        if (offset == NO_GREGORIAN_OFFSET) {
            return null
        }
        val day = Math.floorDiv(millis, 86_400_000L)
        val localRemainder = Math.floorMod(millis, 86_400_000L) + offset
        val date = LocalDate.ofEpochDay(day + Math.floorDiv(localRemainder, 86_400_000L))
        return date.toString()
    }

    @Suppress("MagicNumber")
    private fun gregorianTime(value: Time, calendar: Calendar): String? {
        val millis = value.time
        val offset = gregorianOffset(millis, calendar, needsDate = false)
        if (offset == NO_GREGORIAN_OFFSET) {
            return null
        }
        val localRemainder = Math.floorMod(millis, 86_400_000L) + offset
        val secondOfDay = (Math.floorMod(localRemainder, 86_400_000L) / 1000).toInt()
        return buildString(TIME_TEXT_CAPACITY) {
            appendTime(secondOfDay / 3600, secondOfDay / 60 % 60, secondOfDay % 60)
        }
    }

    @Suppress("MagicNumber")
    private fun gregorianTimestamp(value: Timestamp, calendar: Calendar): String? {
        val millis = value.time
        val foundOffset = gregorianOffset(millis, calendar, needsDate = true)
        if (foundOffset == NO_GREGORIAN_OFFSET) {
            return null
        }
        val offset = foundOffset.toInt()
        val nanos = value.nanos + Math.floorMod(offset, 1000) * NANOS_PER_MILLISECOND
        val seconds = Math.floorDiv(millis, 1000L) + Math.floorDiv(offset, 1000) + nanos / NANOS_PER_SECOND
        val date = LocalDate.ofEpochDay(Math.floorDiv(seconds, 86_400L))
        val secondOfDay = Math.floorMod(seconds, 86_400L).toInt()
        return buildString(TIMESTAMP_TEXT_CAPACITY) {
            appendDate(date.year, date.monthValue, date.dayOfMonth)
            append(' ')
            appendTime(secondOfDay / 3600, secondOfDay / 60 % 60, secondOfDay % 60)
            append('.')
            appendNanos(nanos % NANOS_PER_SECOND)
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
        if (isSignedInteger(value)) {
            return Date(value.toLong())
        }
        val canonical = canonicalDate(value)
        return if (canonical != null) {
            when {
                calendar != null -> Date(calendarMillis(canonical, calendar))
                canonical.year <= GREGORIAN_CUTOVER_YEAR -> Date(calendarMillis(canonical, GregorianCalendar()))
                else -> dateValue(canonical.localDate())
            }
        } else {
            val local = try {
                LocalDate.parse(value)
            } catch (_: DateTimeParseException) {
                null
            }
            when {
                local == null -> Date(timestampText(value, calendar).time)
                calendar == null -> dateValue(local)
                else -> Date(calendarMillis(Parts(local.year, local.monthValue, local.dayOfMonth), calendar))
            }
        }
    }

    private fun timeText(value: String, calendar: Calendar?): Time {
        if (isSignedInteger(value)) {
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
            else -> Time(calendarTimeMillis(local, calendar))
        }
    }

    private fun timestampText(value: String, calendar: Calendar?): Timestamp {
        if (isSignedInteger(value)) {
            return Timestamp(value.toLong())
        }
        return if (hasOffset(value)) {
            Timestamp.from(OffsetDateTime.parse(value.replaceFirst(' ', 'T')).toInstant())
        } else {
            localTimestampText(value, calendar)
        }
    }

    private fun localTimestampText(value: String, calendar: Calendar?): Timestamp {
        val parts = canonicalTimestamp(value) ?: timestampParts(value)
        return when {
            calendar != null -> calendarTimestamp(parts, calendar)
            // Timestamp.toString() retains the default Gregorian calendar's historical Julian fields.
            parts.year <= GREGORIAN_CUTOVER_YEAR -> calendarTimestamp(parts, GregorianCalendar())
            else -> timestampValue(parts)
        }
    }

    private fun calendarTimestamp(parts: Parts, calendar: Calendar): Timestamp =
        Timestamp(calendarMillis(parts, calendar)).also {
            // Zone offsets can include milliseconds; retain the computed UTC fraction.
            it.nanos += parts.nano % NANOS_PER_MILLISECOND
        }

    private fun timestampParts(value: String): Parts {
        val yearStart = if (value.startsWith('+') || value.startsWith('-')) { 1 } else { 0 }
        val yearEnd = value.indexOf('-', yearStart)
        val monthEnd = value.indexOf('-', yearEnd + 1)
        val iso = value.indexOf('T', ignoreCase = true)
        val dateEnd = if (iso >= 0) { iso } else { value.indexOf(' ') }
        require(yearEnd > yearStart && monthEnd > yearEnd && dateEnd > monthEnd) { "Invalid timestamp date" }
        val year = boundedDecimal(value, yearStart, yearEnd, STANDARD_YEAR_DIGITS, MAX_YEAR_DIGITS)
        // SQL Timestamp text permits unpadded fields and does not prefix extended years with '+'.
        return timestampTimeParts(
            value, dateEnd, if (value.startsWith('-')) { -year } else { year },
            boundedDecimal(value, yearEnd + 1, monthEnd), boundedDecimal(value, monthEnd + 1, dateEnd)
        )
    }

    private fun timestampTimeParts(value: String, dateEnd: Int, year: Int, month: Int, day: Int): Parts {
        val hourEnd = value.indexOf(':', dateEnd + 1)
        require(hourEnd > dateEnd) { "Invalid timestamp time" }
        val minuteEnd = value.indexOf(':', hourEnd + 1)
        val fractionStart = if (minuteEnd >= 0) { value.indexOf('.', minuteEnd + 1) } else { -1 }
        val secondEnd = if (fractionStart >= 0) { fractionStart } else { value.length }
        return Parts(
            year, month, day,
            boundedDecimal(value, dateEnd + 1, hourEnd),
            boundedDecimal(value, hourEnd + 1, if (minuteEnd >= 0) { minuteEnd } else { value.length }),
            if (minuteEnd >= 0) { boundedDecimal(value, minuteEnd + 1, secondEnd) } else { 0 },
            if (fractionStart >= 0) { fraction(value, fractionStart + 1) } else { 0 }
        )
    }

    private fun boundedDecimal(value: String, start: Int, end: Int, min: Int = 1, max: Int = 2): Int {
        require(end - start in min..max) { "Invalid temporal field width" }
        return decimal(value, start, end)
    }

    private data class Parts(
        val year: Int,
        val month: Int,
        val day: Int,
        val hour: Int = 0,
        val minute: Int = 0,
        val second: Int = 0,
        val nano: Int = 0
    ) {
        fun localDate(): LocalDate = LocalDate.of(year, month, day)
        fun localDateTime(): LocalDateTime = LocalDateTime.of(year, month, day, hour, minute, second, nano)
    }

    @Suppress("MagicNumber")
    private fun canonicalDate(value: String): Parts? = if (
        value.length == 10 && value[4] == '-' && value[7] == '-'
    ) {
        Parts(decimal(value, 0, 4), decimal(value, 5, 7), decimal(value, 8, 10))
    } else {
        null
    }

    @Suppress("MagicNumber")
    private fun canonicalTimestamp(value: String): Parts? {
        if (value.length < 19) {
            return null
        }
        val dateSeparators = value[4] == '-' && value[7] == '-'
        val timeSeparators = value[13] == ':' && value[16] == ':'
        val dateTimeSeparator = isDateTimeSeparator(value[10])
        return if (dateSeparators && timeSeparators && dateTimeSeparator) {
            Parts(
                decimal(value, 0, 4), decimal(value, 5, 7), decimal(value, 8, 10),
                decimal(value, 11, 13), decimal(value, 14, 16), decimal(value, 17, 19), timestampFraction(value)
            )
        } else {
            null
        }
    }

    @Suppress("MagicNumber")
    private fun timestampFraction(value: String): Int {
        if (value.length == 19) {
            return 0
        }
        require(value[19] == '.') { "Invalid timestamp fraction" }
        // SQLite %f already contains seconds; accept the existing %S.%f spelling without a regex replacement.
        val repeatedSeconds = value.length > 23 && value[22] == '.'
        val start = if (repeatedSeconds && value[20] == value[17] && value[21] == value[18]) { 23 } else { 20 }
        return fraction(value, start)
    }

    private fun isSignedInteger(value: String): Boolean {
        val start = if (value.startsWith('+') || value.startsWith('-')) { 1 } else { 0 }
        var index = start
        while (index < value.length && value[index] in '0'..'9') {
            ++index
        }
        return index > start && index == value.length
    }

    @Suppress("MagicNumber")
    private fun hasOffset(value: String): Boolean {
        val separator = if (value.length > 10 && isDateTimeSeparator(value[10])) { 10 } else {
            val iso = value.indexOf('T', ignoreCase = true)
            if (iso >= 0) { iso } else { value.indexOf(' ') }
        }
        val start = if (separator >= 0) { separator + 1 } else { value.length }
        for (index in start until value.length) {
            when (value[index]) {
                'Z', 'z', '+', '-' -> return true
            }
        }
        return false
    }

    private fun isDateTimeSeparator(value: Char): Boolean = value == ' ' || value == 'T' || value == 't'

    @Suppress("MagicNumber")
    private fun decimal(value: String, start: Int, end: Int): Int {
        var result = 0
        for (index in start until end) {
            val digit = value[index] - '0'
            require(digit in 0..9) { "Invalid temporal digit" }
            result = result * 10 + digit
        }
        return result
    }

    @Suppress("MagicNumber")
    private fun fraction(value: String, start: Int): Int {
        val digits = value.length - start
        require(digits in 1..MAX_FRACTION_DIGITS) { "Invalid timestamp fraction" }
        var nanos = decimal(value, start, value.length)
        repeat(MAX_FRACTION_DIGITS - digits) { nanos *= 10 }
        return nanos
    }

    private fun validateLocalYear(year: Int) {
        require(year > 0) { "A Calendar era is required for a non-positive year" }
    }

    private fun dateValue(local: LocalDate): Date {
        validateLocalYear(local.year)
        return Date.valueOf(local).also {
            if (local.year >= FIRST_PARTIAL_SQL_YEAR) {
                require(it.toLocalDate() == local) { "Date is outside the epoch millisecond range" }
            }
        }
    }

    @Suppress("MagicNumber")
    private fun validateGregorianDate(year: Int, month: Int, day: Int) {
        validateLocalYear(year)
        require(month in 1..12) { "Invalid timestamp month" }
        val monthLength = when (month) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) { 29 } else { 28 }
            4, 6, 9, 11 -> 30
            else -> 31
        }
        require(day in 1..monthLength) { "Invalid timestamp day" }
    }

    @Suppress("DEPRECATION", "MagicNumber")
    private fun timestampValue(parts: Parts): Timestamp {
        validateGregorianDate(parts.year, parts.month, parts.day)
        require(parts.hour in 0..23 && parts.minute in 0..59 && parts.second in 0..59) { "Invalid timestamp time" }
        // Match Timestamp.valueOf(LocalDateTime) without allocating intermediate LocalDate and LocalTime values.
        return Timestamp(
            parts.year - 1900, parts.month - 1, parts.day, parts.hour, parts.minute, parts.second, parts.nano
        ).also {
            if (parts.year >= FIRST_PARTIAL_SQL_YEAR) {
                require(it.toLocalDateTime() == parts.localDateTime()) { "Timestamp is outside the epoch millisecond range" }
            }
        }
    }

    private fun calendarSnapshot(millis: Long, calendar: Calendar): Calendar = (calendar.clone() as Calendar).apply {
        val requestedEra = get(Calendar.ERA)
        clear()
        timeInMillis = millis
        require(get(Calendar.ERA) == requestedEra) { "The Calendar era cannot represent this temporal value" }
    }

    @Suppress("MagicNumber")
    private fun calendarMillis(parts: Parts, calendar: Calendar): Long = (calendar.clone() as Calendar).run {
        // Validate the caller's existing strict fields before changing the clone's leniency.
        val era = get(Calendar.ERA)
        require(parts.year > 0 && parts.month in 1..12 && parts.day in 1..31) { "Invalid calendar date" }
        require(parts.hour in 0..23 && parts.minute in 0..59 && parts.second in 0..59) { "Invalid calendar time" }
        val lenient = isLenient
        isLenient = true
        try {
            setParts(parts, era)
            val millis = timeInMillis
            if (!matchesDate(parts, era) || !matchesTime(parts)) {
                repairCalendarMillis(parts, era, millis)
            }
            require(matchesDate(parts, era)) { "Invalid calendar date" }
            require(lenient || matchesTime(parts)) { "Invalid calendar time" }
            timeInMillis
        } finally {
            isLenient = lenient
        }
    }

    private fun Calendar.setParts(parts: Parts, era: Int) {
        clear()
        set(Calendar.ERA, era)
        set(parts.year, parts.month - 1, parts.day, parts.hour, parts.minute, parts.second)
        set(Calendar.MILLISECOND, parts.nano / NANOS_PER_MILLISECOND)
    }

    private fun Calendar.matchesDate(parts: Parts, era: Int): Boolean =
        get(Calendar.ERA) == era && get(Calendar.YEAR) == parts.year &&
            get(Calendar.MONTH) == parts.month - 1 && get(Calendar.DAY_OF_MONTH) == parts.day

    private fun Calendar.matchesTime(parts: Parts): Boolean =
        get(Calendar.HOUR_OF_DAY) == parts.hour && get(Calendar.MINUTE) == parts.minute &&
            get(Calendar.SECOND) == parts.second && get(Calendar.MILLISECOND) == parts.nano / NANOS_PER_MILLISECOND

    private fun Calendar.repairCalendarMillis(parts: Parts, era: Int, millis: Long) {
        val actualEra = get(Calendar.ERA)
        val actual = Parts(
            get(Calendar.YEAR), get(Calendar.MONTH) + 1, get(Calendar.DAY_OF_MONTH),
            get(Calendar.HOUR_OF_DAY), get(Calendar.MINUTE), get(Calendar.SECOND),
            get(Calendar.MILLISECOND) * NANOS_PER_MILLISECOND
        )
        val zone = timeZone
        var resolved = millis
        try {
            // Some JDK zones disagree between UTC and wall offsets after their raw offset is changed.
            // Encode both civil values in the same chronology to try one checked inverse correction.
            timeZone = utc
            setParts(parts, era)
            val requestedWall = timeInMillis
            require(matchesDate(parts, era) && matchesTime(parts)) { "Calendar wall time is outside the timestamp range" }
            setParts(actual, actualEra)
            val actualWall = timeInMillis
            require(matchesDate(actual, actualEra) && matchesTime(actual)) {
                "Calendar wall time is outside the timestamp range"
            }
            val correction = Math.subtractExact(requestedWall, actualWall)
            val candidate = Math.addExact(millis, correction)
            timeZone = zone
            timeInMillis = candidate
            if (matchesDate(parts, era) && matchesTime(parts)) {
                resolved = candidate
            }
        } finally {
            // A normal lenient DST gap has no exact inverse: retain Calendar's original resolution.
            timeZone = zone
            timeInMillis = resolved
        }
    }

    private fun calendarTimeMillis(local: LocalTime, calendar: Calendar): Long = (calendar.clone() as Calendar).run {
        val zone = timeZone
        timeZone = utc
        timeInMillis = 0
        val era = get(Calendar.ERA)
        val year = get(Calendar.YEAR)
        val month = get(Calendar.MONTH)
        val day = get(Calendar.DAY_OF_MONTH)
        timeZone = zone
        clear()
        set(Calendar.ERA, era)
        set(year, month, day, local.hour, local.minute, local.second)
        set(Calendar.MILLISECOND, local.nano / NANOS_PER_MILLISECOND)
        timeInMillis
    }

    private fun StringBuilder.appendDate(calendar: Calendar) =
        appendDate(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH))

    @Suppress("MagicNumber")
    private fun StringBuilder.appendDate(year: Int, month: Int, day: Int) {
        if (year > 9999) {
            append('+')
        }
        appendPadded(year, 4)
        append('-')
        appendPadded(month, 2)
        append('-')
        appendPadded(day, 2)
    }

    private fun StringBuilder.appendTime(calendar: Calendar) =
        appendTime(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND))

    private fun StringBuilder.appendTime(hour: Int, minute: Int, second: Int) {
        appendPadded(hour, 2)
        append(':')
        appendPadded(minute, 2)
        append(':')
        appendPadded(second, 2)
    }

    @Suppress("MagicNumber")
    private fun StringBuilder.appendNanos(value: Int) {
        var fraction = value
        var digits = MAX_FRACTION_DIGITS
        while (digits > 1 && fraction % 10 == 0) {
            fraction /= 10
            --digits
        }
        appendPadded(fraction, digits)
    }

    @Suppress("MagicNumber")
    private fun StringBuilder.appendPadded(value: Int, digits: Int) {
        val magnitude = if (value < 0) { -value.toLong() } else { value.toLong() }
        if (value < 0) {
            append('-')
        }
        var threshold = 10L
        repeat(digits - 1) {
            if (magnitude < threshold) {
                append('0')
            }
            threshold *= 10
        }
        append(magnitude)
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
