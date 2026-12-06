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

package com.bloomberg.selekt.jdbc.metadata

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLFeatureNotSupportedException
import java.sql.Types
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

internal class JdbcDatabaseMetadataFidelityTest {
    @Test
    fun tableTypesFilterTablesAndViews() = withDatabase { connection ->
        val metadata = connection.metaData
        assertEquals(listOf("Foo"), metadata.getTables(null, null, "Foo%", arrayOf("TABLE")).names())
        assertEquals(listOf("FooView"), metadata.getTables(null, null, "Foo%", arrayOf("VIEW")).names())
        assertEquals(emptyList(), metadata.getTables(null, null, "%", emptyArray()).names())
    }

    @Test
    fun tablePatternsIgnoreAsciiCaseAndRetainEscapes() = withDatabase { connection ->
        assertEquals(listOf("Foo"), connection.metaData.getTables(null, null, "foo", null).names())
        connection.createStatement().use { it.executeUpdate("CREATE TABLE [under_score](x)") }
        assertEquals(listOf("under_score"), connection.metaData.getTables(null, null, "UNDER\\_SCORE", null).names())
    }

    @Test
    fun sqlitePrefixFilterRetainsUserTables() = withDatabase { connection ->
        connection.createStatement().use { it.executeUpdate("CREATE TABLE sqliteXdata(x)") }
        assertEquals(listOf("sqliteXdata"), connection.metaData.getTables(null, null, "sqlite%", null).names())
    }

    @Test
    fun declaredColumnTypesRetainNamesAndSizes() = withDatabase { connection ->
        connection.metaData.getColumns(null, null, "Foo", null).use { rows ->
            assertTrue(rows.next())
            assertEquals("VARCHAR", rows.getString("TYPE_NAME"))
            assertEquals(Types.VARCHAR, rows.getInt("DATA_TYPE"))
            assertEquals(10, rows.getInt("COLUMN_SIZE"))
            assertTrue(rows.next())
            assertEquals("NUMERIC", rows.getString("TYPE_NAME"))
            assertEquals(Types.NUMERIC, rows.getInt("DATA_TYPE"))
            assertEquals(12, rows.getInt("COLUMN_SIZE"))
        }
    }

    @Test
    fun indexMetadataDescribesEachKeyColumn() = withDatabase { connection ->
        connection.createStatement().use { it.executeUpdate("CREATE UNIQUE INDEX foo_index ON Foo(v DESC, d)") }
        connection.metaData.getIndexInfo(null, null, "Foo", true, false).use { rows ->
            assertTrue(rows.next())
            assertEquals("v", rows.getString("COLUMN_NAME"))
            assertEquals(1, rows.getInt("ORDINAL_POSITION"))
            assertEquals("D", rows.getString("ASC_OR_DESC"))
            assertFalse(rows.getBoolean("NON_UNIQUE"))
            assertTrue(rows.next())
            assertEquals("d", rows.getString("COLUMN_NAME"))
            assertEquals(2, rows.getInt("ORDINAL_POSITION"))
            assertEquals("A", rows.getString("ASC_OR_DESC"))
            assertFalse(rows.next())
        }
    }

    @Test
    fun importedKeysRemainExplicitlyUnsupported() = withDatabase { connection ->
        assertFailsWith<SQLFeatureNotSupportedException> {
            connection.metaData.getImportedKeys(null, null, "Foo")
        }
    }

    private fun ResultSet.names(): List<String> = use {
        buildList {
            while (it.next()) {
                add(it.getString("TABLE_NAME"))
            }
        }
    }

    private fun withDatabase(block: (Connection) -> Unit) {
        SelektDataSource().apply { databasePath = ":memory:" }.use { source ->
            source.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE TABLE Foo(v VARCHAR(10), d DECIMAL(12,2))")
                    statement.executeUpdate("CREATE VIEW FooView AS SELECT * FROM Foo")
                }
                block(connection)
            }
        }
    }
}
