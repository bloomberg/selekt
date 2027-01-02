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

import com.bloomberg.selekt.jdbc.FUZZ_TEST_TIMEOUT_MINUTES
import com.code_intelligence.jazzer.junit.FuzzTest
import java.math.BigDecimal
import java.sql.Date
import java.sql.SQLDataException
import java.sql.Time
import java.sql.Timestamp
import java.sql.Types
import java.util.concurrent.TimeUnit
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.provider.MethodSource

@Timeout(value = FUZZ_TEST_TIMEOUT_MINUTES, unit = TimeUnit.MINUTES)
internal class TypeMappingFuzzTest {
    @MethodSource("inputs")
    @FuzzTest
    fun fuzzTypeMapping(input: ByteArray) {
        if (input.size > MAX_INPUT_SIZE) {
            return
        }

        val value = input.toString(Charsets.UTF_8)
        TARGET_TYPES.forEach { jdbcType ->
            try {
                val converted = TypeMapping.convertFromSQLite(value, jdbcType)
                assertExpectedType(jdbcType, converted)
                TypeMapping.convertToSQLite(converted)
            } catch (exception: SQLDataException) {
                assertTrue(jdbcType in intArrayOf(Types.DATE, Types.TIME, Types.TIMESTAMP))
                assertEquals("22007", exception.sqlState)
            }
        }
        assertTrue(TypeMapping.convertToSQLite(value) === value)
    }

    private fun assertExpectedType(jdbcType: Int, value: Any?) {
        when (jdbcType) {
            Types.BOOLEAN -> assertIs<Boolean>(value)
            Types.TINYINT -> assertIs<Byte>(value)
            Types.SMALLINT -> assertIs<Short>(value)
            Types.INTEGER -> assertIs<Int>(value)
            Types.BIGINT -> assertIs<Long>(value)
            Types.FLOAT -> assertIs<Float>(value)
            Types.DOUBLE -> assertIs<Double>(value)
            Types.NUMERIC -> assertIs<BigDecimal>(value)
            Types.VARCHAR -> assertIs<String>(value)
            Types.DATE -> assertIs<Date>(value)
            Types.TIME -> assertIs<Time>(value)
            Types.TIMESTAMP -> assertIs<Timestamp>(value)
            Types.VARBINARY -> assertIs<ByteArray>(value)
        }
    }

    companion object {
        private const val MAX_INPUT_SIZE = 4_096
        private val TARGET_TYPES = intArrayOf(
            Types.BOOLEAN,
            Types.TINYINT,
            Types.SMALLINT,
            Types.INTEGER,
            Types.BIGINT,
            Types.FLOAT,
            Types.DOUBLE,
            Types.NUMERIC,
            Types.VARCHAR,
            Types.DATE,
            Types.TIME,
            Types.TIMESTAMP,
            Types.VARBINARY
        )

        @JvmStatic
        fun inputs(): Stream<ByteArray> = Stream.of(
            byteArrayOf(),
            "0".toByteArray(),
            "9223372036854775808".toByteArray(),
            "1e1000000".toByteArray(),
            "1e2010000000".toByteArray(),
            "1e-2010000000".toByteArray(),
            "2026-09-08T23:59:59.999999999".toByteArray(),
            byteArrayOf(0xC0.toByte(), 0x80.toByte())
        )
    }
}
