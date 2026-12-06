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

import com.bloomberg.selekt.jdbc.driver.SelektDriver
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcBigDecimalPrecisionTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun readsPreserveTextPrecisionScaleAndIntegerRange(resultType: Int) = withConnection { connection ->
        connection.createStatement(resultType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.executeQuery(
                "SELECT '12345678901234567890.123' AS decimal_value, 9007199254740993 AS integer_value, " +
                    "'1.10' AS scaled_value, 1.25 AS real_value, NULL AS missing_value"
            ).use { result ->
                assertTrue(result.next())
                assertEquals(BigDecimal("12345678901234567890.123"), result.getBigDecimal("decimal_value"))
                assertEquals(BigDecimal("9007199254740993"), result.getBigDecimal(2))
                assertEquals(BigDecimal("1.10"), result.getBigDecimal(3))
                assertEquals(BigDecimal.valueOf(1.25), result.getBigDecimal(4))
                assertNull(result.getBigDecimal(5))
                assertTrue(result.wasNull())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "12345678901234567890.123", "1.10", "1E+20", "1E-10", "0.0000000",
        "1E+2010000000", "1E-2010000000", "0E+2010000000", "0E-2010000000",
        "1E+2147483647", "1E-2147483647"
    ])
    fun everyDecimalBindingUsesCompactExactText(text: String) = withConnection { connection ->
        val value = BigDecimal(text)
        connection.createStatement().use { it.executeUpdate("CREATE TABLE decimals(a TEXT, b TEXT, c TEXT, d TEXT)") }
        connection.prepareStatement("INSERT INTO decimals VALUES (?, ?, ?, ?)").use { statement ->
            bindDecimalForms(statement, value)
            statement.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM decimals").use { result ->
                assertTrue(result.next())
                (1..4).forEach { column ->
                    assertEquals(value.toString(), result.getString(column))
                    assertEquals(value, result.getBigDecimal(column))
                    assertEquals(value, result.getObject(column, BigDecimal::class.java))
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "12345678901234567E+1", "-12345678901234567E+1", "1234567890123456E+2", "9E+18", "-9E+18", "0E+1"
    ])
    fun negativeScaleIntegersRemainExactUnderNumericAffinity(text: String) = withConnection { connection ->
        val value = BigDecimal(text)
        connection.createStatement().use { it.executeUpdate("CREATE TABLE decimals(a NUMERIC, b NUMERIC, c NUMERIC, d NUMERIC)") }
        connection.prepareStatement("INSERT INTO decimals VALUES (?, ?, ?, ?)").use { statement ->
            bindDecimalForms(statement, value)
            statement.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM decimals").use { result ->
                assertTrue(result.next())
                (1..4).forEach { column -> assertEquals(value.longValueExact(), result.getLong(column)) }
            }
        }
    }

    private fun bindDecimalForms(statement: PreparedStatement, value: BigDecimal) {
        statement.setBigDecimal(1, value)
        statement.setObject(2, value)
        statement.setObject(3, value, Types.DECIMAL)
        statement.setObject(4, value, Types.DECIMAL, value.scale())
    }

    @Test
    fun invalidDecimalTextRaisesSQLException() = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 'invalid'").use { result ->
                assertTrue(result.next())
                assertFailsWith<SQLException> { result.getBigDecimal(1) }
            }
        }
    }

    private fun withConnection(block: (Connection) -> Unit) {
        val url = "jdbc:sqlite:${directory.resolve("decimals.db")}"
        assertNotNull(SelektDriver().connect(url, Properties())).use(block)
    }
}
