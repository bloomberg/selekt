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

package com.bloomberg.selekt.jdbc.connection

import com.bloomberg.selekt.jdbc.driver.SelektDriver
import java.nio.file.Path
import java.sql.Connection
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Suppress("NestedBlockDepth")
internal class JdbcOpenCursorWriteTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun statementWritesKeepAnOpenReaderCursorValid() = withConnection { connection ->
        connection.createStatement().use { query ->
            query.executeQuery("SELECT id FROM source ORDER BY id").use { rows ->
                connection.createStatement().use { writer ->
                    repeat(3) { index ->
                        assertTrue(rows.next())
                        assertEquals(index + 1, rows.getInt(1))
                        assertEquals(1, writer.executeUpdate("INSERT INTO target VALUES (${rows.getInt(1)})"))
                        assertEquals(1, writer.executeUpdate("UPDATE source SET done = 1 WHERE id = ${rows.getInt(1)}"))
                    }
                    assertFalse(rows.next())
                }
            }
        }
        assertWrittenRows(connection)
    }

    @Test
    fun preparedWritesKeepAnOpenReaderCursorValid() = withConnection { connection ->
        connection.prepareStatement("SELECT id FROM source ORDER BY id").use { query ->
            query.executeQuery().use { rows ->
                connection.prepareStatement("INSERT INTO target VALUES (?)").use { writer ->
                    repeat(3) { index ->
                        assertTrue(rows.next())
                        assertEquals(index + 1, rows.getInt(1))
                        writer.setInt(1, rows.getInt(1))
                        assertEquals(1, writer.executeUpdate())
                    }
                    assertFalse(rows.next())
                }
            }
        }
        connection.createStatement().use { it.executeUpdate("UPDATE source SET done = 1") }
        assertWrittenRows(connection)
    }

    @Test
    fun closingAnOlderReaderDoesNotReleaseANewerTransaction() = withConnection { connection ->
        connection.createStatement().use { query ->
            val rows = query.executeQuery("SELECT id FROM source ORDER BY id")
            assertTrue(rows.next())
            connection.autoCommit = false
            connection.createStatement().use { it.executeUpdate("INSERT INTO target VALUES (1)") }
            rows.close()
            connection.createStatement().use { it.executeUpdate("INSERT INTO target VALUES (2)") }
            connection.rollback()
            connection.autoCommit = true
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM target").use { result ->
                    assertTrue(result.next())
                    assertEquals(0, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun transactionReadsSeeWritesWhileAnOlderReaderRemainsOpen() = withConnection { connection ->
        connection.createStatement().use { query ->
            query.executeQuery("SELECT id FROM source ORDER BY id").use { rows ->
                assertTrue(rows.next())
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.executeUpdate("INSERT INTO target VALUES (7)")
                    statement.executeQuery("SELECT id FROM target").use { result ->
                        assertTrue(result.next())
                        assertEquals(7, result.getInt(1))
                        assertFalse(result.next())
                    }
                }
                connection.rollback()
                connection.autoCommit = true
                assertTrue(rows.next())
                assertEquals(2, rows.getInt(1))
            }
        }
    }

    private fun assertWrittenRows(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT (SELECT count(*) FROM target), sum(done) FROM source").use { rows ->
                assertTrue(rows.next())
                assertEquals(3, rows.getInt(1))
                assertEquals(3, rows.getInt(2))
            }
        }
    }

    private fun withConnection(block: (Connection) -> Unit) {
        val url = "jdbc:sqlite:${directory.resolve("cursor.db")}?journalMode=WAL"
        assertNotNull(SelektDriver().connect(url, Properties())).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE source(id INTEGER PRIMARY KEY, done INTEGER DEFAULT 0)")
                statement.executeUpdate("CREATE TABLE target(id INTEGER)")
                statement.executeUpdate("INSERT INTO source(id) VALUES (1), (2), (3)")
            }
            block(connection)
        }
    }
}
