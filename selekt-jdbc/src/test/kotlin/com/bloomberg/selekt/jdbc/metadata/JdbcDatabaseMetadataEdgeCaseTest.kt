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

package com.bloomberg.selekt.jdbc.metadata

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Types
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcDatabaseMetadataEdgeCaseTest {
    @Test
    fun declaredTypesAreReadThroughJdbcMetadata() = withDatabase { connection ->
        val declarations = listOf(
            Triple("INTEGER", Types.INTEGER, 10), Triple("INT", Types.INTEGER, 10),
            Triple("SMALLINT", Types.INTEGER, 5), Triple("MEDIUMINT", Types.INTEGER, 7),
            Triple("BIGINT", Types.INTEGER, 19), Triple("REAL", Types.REAL, 15),
            Triple("DOUBLE", Types.REAL, 15), Triple("DOUBLE PRECISION", Types.REAL, 15),
            Triple("FLOAT", Types.REAL, 15), Triple("NUMERIC", Types.NUMERIC, 10),
            Triple("DECIMAL(12, 2)", Types.NUMERIC, 12), Triple("TEXT", Types.VARCHAR, Int.MAX_VALUE),
            Triple("CLOB", Types.VARCHAR, Int.MAX_VALUE), Triple("VARCHAR(10)", Types.VARCHAR, 10),
            Triple("CHAR", Types.VARCHAR, 1), Triple("CHARACTER(4)", Types.VARCHAR, 4),
            Triple("BLOB", Types.BLOB, Int.MAX_VALUE), Triple("\"NULL\"", Types.NULL, 255),
            Triple("CUSTOM(12)", Types.VARCHAR, 12)
        )
        val columns = declarations.mapIndexed { index, declaration -> "c$index ${declaration.first}" }
        connection.createStatement().use { it.executeUpdate("CREATE TABLE declared_types(${columns.joinToString()})") }
        connection.metaData.getColumns(null, null, "declared\\_types", null).use { rows ->
            declarations.forEachIndexed { index, declaration ->
                assertTrue(rows.next(), declaration.first)
                assertEquals(declaration.second, rows.getInt("DATA_TYPE"), declaration.first)
                assertEquals(declaration.third, rows.getInt("COLUMN_SIZE"), declaration.first)
                assertEquals(index + 1, rows.getInt("ORDINAL_POSITION"))
            }
            assertFalse(rows.next())
        }
    }

    @Test
    fun indexColumnsComeFromTheSameSchemaAsTheTable() = withDatabase { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE INDEX shared_index ON items(first)")
            it.executeUpdate("CREATE TEMP TABLE other(wrong)")
            it.executeUpdate("CREATE INDEX temp.shared_index ON other(wrong)")
        }
        connection.metaData.getIndexInfo(null, null, "items", false, false).use {
            assertTrue(it.next())
            assertEquals("shared_index", it.getString("INDEX_NAME"))
            assertEquals("first", it.getString("COLUMN_NAME"))
            assertFalse(it.next())
        }
    }

    @Test
    fun temporaryTablesDoNotShadowMainDatabaseMetadata() = withDatabase { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE INDEX main_index ON items(first)")
            it.executeUpdate("CREATE TEMP TABLE items(wrong INTEGER PRIMARY KEY)")
            it.executeUpdate("CREATE INDEX temp.temp_index ON items(wrong)")
        }
        connection.metaData.getColumns(null, null, "items", null).use {
            assertTrue(it.next())
            assertEquals("first", it.getString("COLUMN_NAME"))
            assertEquals(10, it.getInt("COLUMN_SIZE"))
            assertTrue(it.next())
            assertEquals("second", it.getString("COLUMN_NAME"))
            assertEquals(12, it.getInt("COLUMN_SIZE"))
            assertFalse(it.next())
        }
        connection.metaData.getIndexInfo(null, null, "items", false, false).use {
            assertTrue(it.next())
            assertEquals("main_index", it.getString("INDEX_NAME"))
            assertEquals("first", it.getString("COLUMN_NAME"))
            assertFalse(it.next())
        }
        connection.metaData.getPrimaryKeys(null, null, "items").use { assertFalse(it.next()) }
    }

    @Test
    fun columnMetadataDoesNotDependOnTheCompoundSelectLimit() = withDatabase { connection ->
        val columnCount = 512
        val declarations = (1..columnCount).joinToString { "c$it INTEGER" }
        connection.createStatement().use { it.executeUpdate("CREATE TABLE wide($declarations)") }
        connection.metaData.getColumns(null, null, "wide", null).use { rows ->
            assertEquals(24, rows.metaData.columnCount)
            for (column in 1..columnCount) {
                assertTrue(rows.next())
                assertEquals("c$column", rows.getString("COLUMN_NAME"))
                assertEquals(column, rows.getInt("ORDINAL_POSITION"))
            }
            assertFalse(rows.next())
        }
    }

    @Test
    fun indexKeysExcludeAuxiliaryRowidAndRetainExpressions() = withDatabase { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE INDEX expression_index ON items(lower(first), second DESC) WHERE second > 0")
        }
        connection.metaData.getIndexInfo(null, null, "items", false, true).use {
            assertTrue(it.next())
            assertEquals(DatabaseMetaData.tableIndexOther.toInt(), it.getInt("TYPE"))
            assertEquals(1, it.getInt("ORDINAL_POSITION"))
            assertNull(it.getString("COLUMN_NAME"))
            assertTrue(it.next())
            assertEquals(2, it.getInt("ORDINAL_POSITION"))
            assertEquals("second", it.getString("COLUMN_NAME"))
            assertEquals("D", it.getString("ASC_OR_DESC"))
            assertFalse(it.next())
        }
        connection.metaData.getIndexInfo(null, null, "items", true, false).use { assertFalse(it.next()) }
    }

    @Test
    fun columnOrdinalsDescribeTheirOriginalTablePositions() = withDatabase { connection ->
        connection.metaData.getColumns(null, null, "items", "second").use {
            assertTrue(it.next())
            assertEquals(2, it.getInt("ORDINAL_POSITION"))
            assertFalse(it.next())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["a[b]", "a?*b", "a_b%", "a'b", "a\\b", "a\uD83D\uDE00b"])
    fun patternsPreserveLiteralCharacters(name: String) = withDatabase { connection ->
        connection.createStatement().use { it.executeUpdate("CREATE TABLE \"$name\"(value)") }
        val pattern = name.replace("\\", "\\\\").replace("_", "\\_").replace("%", "\\%")
        connection.metaData.getTables(null, null, pattern, arrayOf("TABLE", "TABLE", "unknown")).use {
            assertTrue(it.next(), name)
            assertEquals(name, it.getString("TABLE_NAME"))
            assertFalse(it.next())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun tablePatternCaseRulesDoNotDependOnLikeConfiguration(caseSensitiveLike: Boolean) = withDatabase { connection ->
        connection.createStatement().use {
            it.executeUpdate("PRAGMA case_sensitive_like=${if (caseSensitiveLike) { 1 } else { 0 }}")
            it.executeUpdate("CREATE TABLE MiXeD(value)")
            it.executeUpdate("CREATE TABLE \"Äpfel\"(value)")
        }
        val expectations = listOf("mIxEd" to "MiXeD", "MIX%" to "MiXeD", "ÄPFEL" to "Äpfel", "äpfel" to null)
        for ((pattern, expected) in expectations) {
            connection.metaData.getTables(null, null, pattern, arrayOf("TABLE")).use {
                if (expected != null) {
                    assertTrue(it.next(), pattern)
                    assertEquals(expected, it.getString("TABLE_NAME"))
                }
                assertFalse(it.next(), pattern)
            }
        }
    }

    @Test
    fun metadataUsesTheCurrentTransactionAndReleasesCursors() = withDatabase { connection ->
        connection.autoCommit = false
        connection.createStatement().use { it.executeUpdate("CREATE UNIQUE INDEX transient_index ON items(second)") }
        repeat(20) {
            connection.metaData.getIndexInfo(null, null, "items", true, false).use {
                assertTrue(it.next())
                assertEquals("transient_index", it.getString("INDEX_NAME"))
            }
        }
        connection.rollback()
        connection.metaData.getIndexInfo(null, null, "items", true, false).use { assertFalse(it.next()) }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        SelektDataSource().apply { databasePath = ":memory:" }.use { source ->
            source.connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("CREATE TABLE items(first VARCHAR(10), second DECIMAL(12,2))") }
                block(connection)
            }
        }
    }
}
