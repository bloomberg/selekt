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

import com.bloomberg.selekt.jdbc.util.TypeMapping
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.random.Random
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcTextIntegerTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun getIntUsesSqliteIntegerPrefixRules(resultSetType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite:${directory.resolve("integers.db")}", Properties())).use { connection ->
            connection.prepareStatement(
                "SELECT ? AS value, CAST(? AS INTEGER) AS expected",
                resultSetType,
                ResultSet.CONCUR_READ_ONLY
            ).use { statement ->
                listOf(
                    "3.9", " 7 ", "12abc", "-3.9", "+12suffix", "\t\r\n42", "1e3", "0x10",
                    "2147483648", "9223372036854775808", "-9223372036854775809",
                    "9223372036854775807", "-9223372036854775808", "-9223372036854775807",
                    "2147483647", "-2147483648", "-2147483649", "4294967295", "4294967296",
                    "000000000000000000000000000007", "", "garbage", ".9", "\u00A07",
                    "\u000B\u000C +42tail", "\u00007", "7\u00008", "+", "-", "--7", "+-7",
                    "１２", "١٢", "\u20037", "9".repeat(100_000), "-" + "9".repeat(100_000),
                    "0".repeat(100_000) + "42", "-" + "0".repeat(100_000) + "9223372036854775808"
                ).forEach { text ->
                    assertIntegerCoercion(statement, text)
                }
                randomNumericText().forEach { assertIntegerCoercion(statement, it) }
            }
        }
    }

    @Test
    fun textIntegerParsingDoesNotAllocateIntermediateObjects() {
        val bean = ManagementFactory.getThreadMXBean()
        assumeTrue(bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported)
        bean as ThreadMXBean
        assumeTrue(bean.isThreadAllocatedMemoryEnabled)
        val inputs = arrayOf("7suffix", " +00000000000042.8", "9223372036854775808")
        assertEquals(960_000L, readIntegers(inputs, 60_000))
        val threadId = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(threadId)
        val checksum = readIntegers(inputs, 300_000)
        val allocated = bean.getThreadAllocatedBytes(threadId) - before
        assertEquals(4_800_000L, checksum)
        assertTrue(allocated <= 300_000, "Integer-prefix parsing allocated $allocated bytes for 300000 reads")
    }

    private fun readIntegers(inputs: Array<String>, count: Int): Long {
        var checksum = 0L
        repeat(count) { index ->
            checksum += TypeMapping.convertFromSQLite(inputs[index % inputs.size], Types.INTEGER) as Int
        }
        return checksum
    }

    private fun randomNumericText(): List<String> {
        val random = Random(1429)
        val whitespace = listOf("", " ", "\t\n\r\u000B\u000C", "\u00A0", "\u0000")
        val signs = listOf("", "+", "-", "++", "-+")
        val suffixes = listOf("", "abc", ".75", "e100", "\u00009", "９")
        return List(500) {
            buildString {
                append(whitespace.random(random))
                append(signs.random(random))
                repeat(random.nextInt(0, 100)) { append(('0'.code + random.nextInt(10)).toChar()) }
                append(suffixes.random(random))
            }
        }
    }

    private fun assertIntegerCoercion(statement: PreparedStatement, text: String) {
        statement.setString(1, text)
        statement.setString(2, text)
        statement.executeQuery().use { rows ->
            assertTrue(rows.next())
            val expected = rows.getLong(2).toInt()
            assertEquals(expected, rows.getInt(1), text)
            assertFalse(rows.wasNull())
            assertEquals(expected, rows.getInt("value"), text)
        }
    }
}
