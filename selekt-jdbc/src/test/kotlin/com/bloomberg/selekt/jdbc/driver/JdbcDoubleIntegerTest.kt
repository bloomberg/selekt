/*
 * Copyright 2027 Bloomberg Finance L.P.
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

internal class JdbcDoubleIntegerTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun integerToDoubleMatchesSqliteRealConversion(cursorType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.prepareStatement(
                "SELECT ? AS value, CAST(? AS REAL) AS expected, NULL AS missing",
                cursorType,
                ResultSet.CONCUR_READ_ONLY
            ).use { statement ->
                listOf(
                    0L, 127L, -128L, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(),
                    Int.MIN_VALUE.toLong() - 1, Int.MAX_VALUE.toLong() + 1,
                    -9_007_199_254_740_993L, 9_007_199_254_740_993L, Long.MIN_VALUE, Long.MAX_VALUE
                ).forEach { value ->
                    assertDoubleConversion(statement, value)
                }
            }
        }
    }

    private fun assertDoubleConversion(statement: PreparedStatement, value: Long) {
        statement.setLong(1, value)
        statement.setLong(2, value)
        statement.executeQuery().use { rows ->
            assertTrue(rows.next())
            val expected = rows.getDouble(2)
            assertEquals(value.toDouble(), expected)
            assertEquals(expected, rows.getDouble(1), value.toString())
            assertFalse(rows.wasNull())
            assertEquals(expected, rows.getDouble("value"), value.toString())
            assertFalse(rows.wasNull())
            assertEquals(0.0, rows.getDouble("missing"))
            assertTrue(rows.wasNull())
        }
    }
}
