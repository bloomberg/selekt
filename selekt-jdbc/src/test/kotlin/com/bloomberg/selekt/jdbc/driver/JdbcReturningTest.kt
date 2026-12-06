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

import java.sql.Connection
import java.sql.Statement
import java.sql.Types
import java.util.Properties
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

internal class JdbcReturningTest {
    @Test
    fun generatedKeyMetadataSupportsColumnMapReaders() = withTable { connection ->
        connection.prepareStatement("INSERT INTO items(value) VALUES ('a')", Statement.RETURN_GENERATED_KEYS).use {
            it.executeUpdate()
            it.generatedKeys.use { keys ->
                val metadata = keys.metaData
                assertEquals(1, metadata.columnCount)
                assertEquals(Types.BIGINT, metadata.getColumnType(1))
                assertEquals("java.lang.Long", metadata.getColumnClassName(1))
                assertTrue(keys.next())
                val mapped = (1..metadata.columnCount).associate { column ->
                    metadata.getColumnLabel(column) to keys.getObject(column)
                }
                assertEquals(listOf(1L), mapped.values.toList())
                assertFalse(keys.next())
            }
        }
    }

    @Test
    fun requestingGeneratedKeysDoesNotWarn() = withTable { connection ->
        connection.prepareStatement("INSERT INTO items(value) VALUES (?)", Statement.RETURN_GENERATED_KEYS).use {
            assertNull(connection.warnings)
        }
    }

    @Test
    fun executeQueryPreservesInsertReturningRows() = withTable { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("; /* rows */ INSERT INTO items(value) VALUES ('a'), ('b') RETURNING id, value").use { rows ->
                assertTrue(rows.next())
                assertEquals(1L, rows.getLong(1))
                assertEquals("a", rows.getString(2))
                assertTrue(rows.next())
                assertEquals(2L, rows.getLong(1))
                assertEquals("b", rows.getString(2))
                assertFalse(rows.next())
            }
        }
    }

    @Test
    fun executeReturnsUpdateAndDeleteReturningRows() = withTable { connection ->
        connection.createStatement().use { statement ->
            assertTrue(statement.execute("INSERT INTO items(value) VALUES ('a') RETURNING id"))
            statement.resultSet.use {
                assertTrue(it.next())
                assertEquals(1L, it.getLong(1))
            }
            assertTrue(statement.execute("UPDATE items SET value = 'b' RETURNING value"))
            assertEquals(-1, statement.updateCount)
            statement.resultSet.use {
                assertTrue(it.next())
                assertEquals("b", it.getString(1))
            }
            assertTrue(statement.execute("DELETE FROM items RETURNING id"))
            statement.resultSet.use {
                assertTrue(it.next())
                assertEquals(1L, it.getLong(1))
            }
        }
    }

    private fun withTable(block: (Connection) -> Unit) {
        val url = "jdbc:sqlite:file:returning-${UUID.randomUUID()}?mode=memory&cache=private"
        assertNotNull(SelektDriver().connect(url, Properties())).use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY, value TEXT)") }
            block(connection)
        }
    }
}
