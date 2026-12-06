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

import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcColumnLabelTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun wideResultsCacheLabelsAndPreserveFirstMatch(resultSetType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
                val columns = (1..64).joinToString { "$it AS Column$it" }
                statement.executeQuery("SELECT 0 AS COL, $columns, -1 AS col").use { rows ->
                    assertEquals(1, rows.findColumn("col"))
                    assertTrue(rows.next())
                    repeat(3) {
                        for (column in 1..64) {
                            assertEquals(column, rows.getInt("Column$column"))
                            assertEquals(column, rows.getInt("COLUMN$column"))
                        }
                        assertEquals(1, rows.findColumn("COL"))
                        assertEquals(0, rows.getInt("col"))
                        assertFailsWith<SQLException> { rows.findColumn("missing$it") }
                    }
                    assertEquals("COL", rows.metaData.getColumnLabel(1))
                    assertFalse(rows.next())
                    assertEquals(1, rows.findColumn("col"))
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun labelsIgnoreCaseAndSelectTheFirstMatch(resultSetType: Int) {
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())).use { connection ->
            connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.executeQuery("SELECT 'first' AS Col, 'second' AS col, 7 AS Number").use { rows ->
                    assertLabels(rows)
                }
            }
        }
    }

    private fun assertLabels(rows: ResultSet) {
        assertEquals(1, rows.findColumn("COL"))
        assertEquals(1, rows.findColumn("col"))
        assertEquals(3, rows.findColumn("nUmBeR"))
        assertTrue(rows.next())
        assertEquals("first", rows.getString("col"))
        assertEquals("first", rows.getString("COL"))
        assertEquals(7, rows.getInt("NUMBER"))
        assertEquals("Col", rows.metaData.getColumnLabel(1))
        assertFailsWith<SQLException> { rows.findColumn("missing") }
    }
}
