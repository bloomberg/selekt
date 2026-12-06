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

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcResultMetadataFidelityTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun classNamesResolveToBoxedObjects(resultSetType: Int) = withRows(resultSetType) { rows ->
        val metadata = rows.metaData
        assertEquals("java.lang.Long", metadata.getColumnClassName(1))
        assertEquals("java.lang.Double", metadata.getColumnClassName(4))
        assertTrue(rows.next())
        assertTrue(Class.forName(metadata.getColumnClassName(1)).isInstance(rows.getObject(1)))
        assertTrue(Class.forName(metadata.getColumnClassName(4)).isInstance(rows.getObject(4)))
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun classNamesMatchObjectsAcrossSQLiteStorageTypes(resultSetType: Int) = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE values_table(flag BOOLEAN, amount NUMERIC, day DATE, data BLOB)")
            statement.executeUpdate("INSERT INTO values_table VALUES (1, 1.25, '2024-03-05', x'01')")
            statement.executeUpdate("INSERT INTO values_table VALUES (0, 7, NULL, 'text')")
        }
        connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.executeQuery("SELECT * FROM values_table ORDER BY rowid").use { rows ->
                while (rows.next()) {
                    for (column in 1..rows.metaData.columnCount) {
                        val value = rows.getObject(column)
                        val type = Class.forName(rows.metaData.getColumnClassName(column))
                        assertTrue(value == null || type.isInstance(value), "${type.name} must describe $value")
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun schemaAttributesFollowColumnOrigins(resultSetType: Int) = withRows(resultSetType) { rows ->
        val metadata = rows.metaData
        assertEquals(ResultSetMetaData.columnNullableUnknown, metadata.isNullable(2))
        assertEquals(ResultSetMetaData.columnNullable, metadata.isNullable(3))
        assertEquals(ResultSetMetaData.columnNullableUnknown, metadata.isNullable(5))
        assertTrue(metadata.isAutoIncrement(1))
        assertFalse(metadata.isAutoIncrement(2))
        assertFalse(metadata.isAutoIncrement(5))
        // Repeated attributes and expression columns must not reuse another origin's result.
        for (column in listOf(1, 1, 2, 2, 5, 5, 3, 1)) {
            val nullable = if (column == 3) {
                ResultSetMetaData.columnNullable
            } else {
                ResultSetMetaData.columnNullableUnknown
            }
            assertEquals(nullable, metadata.isNullable(column))
            assertEquals(column == 1, metadata.isAutoIncrement(column))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun precisionAndScaleFollowDeclarations(resultSetType: Int) = withRows(resultSetType) { rows ->
        val metadata = rows.metaData
        assertEquals(10, metadata.getPrecision(2))
        assertEquals(12, metadata.getPrecision(3))
        assertEquals(2, metadata.getScale(3))
        assertEquals(0, metadata.getScale(2))
    }

    @Test
    fun rowidKeysAreDistinguishedFromIndexedPrimaryKeys() = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE implicit_key(id INTEGER PRIMARY KEY)")
            statement.executeUpdate("CREATE TABLE descending_key(id INTEGER PRIMARY KEY DESC)")
            statement.executeUpdate("CREATE TABLE without_rowid(id INTEGER PRIMARY KEY) WITHOUT ROWID")
            statement.executeQuery("SELECT id FROM implicit_key").use { assertTrue(it.metaData.isAutoIncrement(1)) }
            statement.executeQuery("SELECT id FROM descending_key").use { assertFalse(it.metaData.isAutoIncrement(1)) }
            statement.executeQuery("SELECT id FROM without_rowid").use { assertFalse(it.metaData.isAutoIncrement(1)) }
        }
    }

    private fun withRows(resultSetType: Int, block: (ResultSet) -> Unit) = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "name VARCHAR(10) NOT NULL, amount DECIMAL(12,2), r REAL)"
            )
            statement.executeUpdate("INSERT INTO items(name, amount, r) VALUES ('a', 1.23, 1.5)")
        }
        connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.executeQuery("SELECT id AS generated, name AS label, amount, r, amount + 1 FROM items")
                .use(block)
        }
    }

    private fun withConnection(block: (Connection) -> Unit) {
        SelektDataSource().apply { databasePath = ":memory:" }.use { source ->
            source.connection.use(block)
        }
    }
}
