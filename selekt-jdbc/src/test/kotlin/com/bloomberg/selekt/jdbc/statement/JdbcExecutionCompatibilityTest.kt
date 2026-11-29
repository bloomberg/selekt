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

package com.bloomberg.selekt.jdbc.statement

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.io.File
import java.sql.ResultSet
import java.sql.SQLException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal class JdbcExecutionCompatibilityTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun preparedExecutePublishesUpdateCountsUntilResultsAreExhausted() = withSource { source ->
        source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            connection.prepareStatement("INSERT INTO items VALUES (?)").use { statement ->
                statement.setInt(1, 1)
                assertFalse(statement.execute())
                assertEquals(1, statement.updateCount)
                assertFalse(statement.moreResults)
                assertEquals(-1, statement.updateCount)
                statement.setInt(1, 2)
                assertEquals(1, statement.executeUpdate())
                assertEquals(1, statement.updateCount)
            }
            connection.createStatement().use { statement ->
                assertFalse(statement.execute("UPDATE items SET id = id + 10"))
                assertEquals(2, statement.updateCount)
                assertFalse(statement.moreResults)
                assertEquals(-1, statement.updateCount)
            }
        }
    }

    @Test
    fun preparedExecuteReturnsDmlRowsAndHonoursRollback() = withSource { source ->
        source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            connection.autoCommit = false
            connection.prepareStatement("INSERT INTO items VALUES (?) RETURNING id").use { statement ->
                statement.setInt(1, 42)
                assertTrue(statement.execute())
                assertEquals(-1, statement.updateCount)
                assertNotNull(statement.resultSet).use { result ->
                    assertTrue(result.next())
                    assertEquals(42, result.getInt(1))
                    assertFalse(result.next())
                }
            }
            connection.rollback()
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM items").use { result ->
                    assertTrue(result.next())
                    assertEquals(0, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun updatableReturningIsRejectedBeforeTheStatementCacheIsUsed() = withSource { source ->
        source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            val sql = "INSERT INTO items VALUES (42) RETURNING id"
            connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).close()
            listOf(false, true).forEach { explicitHoldability ->
                val failure = assertFailsWith<SQLException> {
                    if (explicitHoldability) {
                        connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE,
                            ResultSet.CLOSE_CURSORS_AT_COMMIT).close()
                    } else {
                        connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE).close()
                    }
                }
                assertTrue(failure.message.orEmpty().contains("CONCUR_READ_ONLY"))
            }
            connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.executeQuery().use { result ->
                    assertEquals(ResultSet.CONCUR_READ_ONLY, result.concurrency)
                    assertTrue(result.next())
                    assertEquals(42, result.getInt(1))
                    assertFalse(result.next())
                }
            }
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM items").use { result ->
                    assertTrue(result.next())
                    assertEquals(1, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun returningRowsBeyondOneCursorWindowDoesNotRepeatTheWrite() = withSource { source ->
        source.cursorWindowSize = 2
        source.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            connection.prepareStatement(
                "WITH RECURSIVE seq(id) AS (VALUES (1) UNION ALL SELECT id + 1 FROM seq WHERE id < 12) " +
                    "INSERT INTO items SELECT id FROM seq RETURNING id"
            ).use { statement ->
                assertTrue(statement.execute())
                assertNotNull(statement.resultSet).use { result ->
                    val ids = buildList { while (result.next()) { add(result.getInt(1)) } }
                    assertEquals((1..12).toList(), ids.sorted())
                }
            }
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM items").use { result ->
                    assertTrue(result.next())
                    assertEquals(12, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun connectionStateFunctionsObserveWritesAfterReadConnectionWasUsed() = withSource { source ->
        source.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)")
                statement.executeQuery("SELECT count(*) FROM items").close()
                statement.executeUpdate("INSERT INTO items VALUES (42)")
                statement.executeQuery("SELECT last_insert_rowid(), changes(), total_changes()").use { result ->
                    assertTrue(result.next())
                    assertEquals(42, result.getInt(1))
                    assertEquals(1, result.getInt(2))
                    assertEquals(1, result.getInt(3))
                }
            }
            connection.prepareStatement(
                "SELECT \"last_insert_rowid\" /* gap */ (DISTINCT), `changes`(ALL), [total_changes](/* inside */)"
            )
                .use { statement ->
                    statement.executeQuery().use { result ->
                        assertTrue(result.next())
                        assertEquals(42, result.getInt(1))
                        assertEquals(1, result.getInt(2))
                        assertEquals(1, result.getInt(3))
                    }
                }
        }
    }

    @Test
    fun schemaAndCatalogMetadataAreEmptyWithJdbcColumnNames() = withSource { source ->
        source.connection.use { connection ->
            connection.metaData.schemas.use { result ->
                assertEquals("TABLE_SCHEM", result.metaData.getColumnName(1))
                assertEquals("TABLE_CATALOG", result.metaData.getColumnName(2))
                assertFalse(result.next())
            }
            connection.metaData.catalogs.use { result ->
                assertEquals("TABLE_CAT", result.metaData.getColumnName(1))
                assertFalse(result.next())
            }
        }
    }

    @Test
    fun connectionStateDetectionSkipsLiteralsAndComments() {
        listOf(
            "SELECT LAST_INSERT_ROWID /* gap */ ()",
            "SELECT \"changes\"()",
            "SELECT `total_changes`()",
            "SELECT [last_insert_rowid]()",
            "SELECT id FROM items WHERE id = last_insert_rowid()",
            "SELECT coalesce(/* before */ changes /* between */ (/* inside */), 0)",
            "SELECT changes(DISTINCT), last_insert_rowid(ALL)",
            "SELECT \$x::changes(), last_insert_rowid()",
            "SELECT ?1, \$x::changes(), \"total_changes\" /* gap */ ()",
            "SELECT (last_insert_rowid -- between\n ()) + 1",
            "WITH changes(id) AS (VALUES (1)) SELECT last_insert_rowid() FROM changes",
            "WITH changes(id) AS (SELECT total_changes()) SELECT id FROM changes",
            "WITH changes(id) AS (VALUES (1)) SELECT \"changes\"() FROM changes"
        ).forEach { assertTrue(it.readsConnectionState(), it) }
        listOf(
            "SELECT 'changes()'",
            "SELECT 'last_insert_rowid()'",
            "SELECT 1 /* total_changes() */",
            "SELECT 1 -- last_insert_rowid()",
            "SELECT changes_column FROM items",
            "SELECT \"last_insert_rowid\" FROM items",
            "SELECT 'last_insert_rowid' || '(' || ')'",
            "SELECT length('changes' /* between */ || '()')",
            "SELECT 'changes' /* a string, not a function name */ ()",
            "SELECT \"changes()\" FROM items",
            "SELECT \$x::changes()",
            "SELECT @x::last_insert_rowid()",
            "SELECT :x::total_changes()",
            "SELECT \$x(changes), \$x::changes(), ?123",
            "WITH \"changes\"(\"total_changes\") AS (VALUES (1)) SELECT * FROM changes",
            "SELECT 1 /* changes */ + (2)",
            "SELECT 'last_insert_rowid' AS name, (1) AS value",
            "WITH changes(id) AS (VALUES (1)) SELECT id FROM changes",
            "WITH RECURSIVE changes(id) AS (VALUES (1)) SELECT id FROM changes",
            "WITH \"changes\"(\"a)b\") AS (VALUES (1)) SELECT * FROM changes",
            "WITH x(id) AS (VALUES (1)), total_changes(id) AS NOT MATERIALIZED " +
                "(SELECT id FROM x) SELECT id FROM total_changes",
            "WITH last_insert_rowid /* gap */ (id) AS MATERIALIZED (VALUES (1)) SELECT id FROM last_insert_rowid",
            "'", "\"", "[", "`", "/*", "--", ""
        ).forEach { assertFalse(it.readsConnectionState(), it) }
    }

    @Test
    fun cteNamedAfterConnectionFunctionCanReadWhileAnotherConnectionOwnsTheWriter() = withSource { source ->
        source.connection.use { writer ->
            writer.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            writer.autoCommit = false
            writer.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            try {
                source.connection.use { reader ->
                    reader.createStatement().use { statement ->
                        statement.executeQuery("WITH changes(id) AS (VALUES (7)) SELECT id FROM changes").use { result ->
                            assertTrue(result.next())
                            assertEquals(7, result.getInt(1))
                            assertFalse(result.next())
                        }
                    }
                }
            } finally {
                writer.rollback()
            }
        }
    }

    @Test
    fun tclStyleParameterNamesDoNotAcquireAnotherConnectionsWriter() = withSource { source ->
        source.connection.use { writer ->
            writer.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)") }
            writer.autoCommit = false
            writer.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            try {
                source.connection.use { reader ->
                    listOf("SELECT \$x::changes()", "SELECT @x::last_insert_rowid()", "SELECT :x::total_changes()")
                        .forEach { sql ->
                            reader.prepareStatement(sql).use { statement ->
                                assertEquals(1, statement.parameterMetaData.parameterCount)
                                statement.setInt(1, 7)
                                statement.executeQuery().use { result ->
                                    assertTrue(result.next())
                                    assertEquals(7, result.getInt(1))
                                    assertFalse(result.next())
                                }
                            }
                        }
                }
            } finally {
                writer.rollback()
            }
        }
    }

    private fun withSource(block: (SelektDataSource) -> Unit) {
        val source = SelektDataSource().apply { databasePath = File(directory, "test.db").absolutePath }
        try {
            block(source)
        } finally {
            source.close()
        }
    }
}
