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

import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcTextIntegerTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun getIntUsesSqliteIntegerPrefixRules(resultSetType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.prepareStatement(
                "SELECT ? AS value, CAST(? AS INTEGER) AS expected",
                resultSetType,
                ResultSet.CONCUR_READ_ONLY
            ).use { statement ->
                listOf(
                    "3.9", " 7 ", "12abc", "-3.9", "+12suffix", "\t\r\n42", "1e3", "0x10",
                    "2147483648", "9223372036854775808", "-9223372036854775809",
                    "000000000000000000000000000007", "", "garbage", ".9", "\u00A07"
                ).forEach { text ->
                    assertIntegerCoercion(statement, text)
                }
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
