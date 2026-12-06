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
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcLargeUpdateTest {
    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun statementOverloadsReportMultiRowInsertCounts(overload: Int) = withTable { connection ->
        connection.createStatement().use { statement ->
            val sql = "INSERT INTO items(value) VALUES (1), (2), (3)"
            val count = when (overload) {
                0 -> statement.executeLargeUpdate(sql)
                1 -> statement.executeLargeUpdate(sql, Statement.RETURN_GENERATED_KEYS)
                2 -> statement.executeLargeUpdate(sql, intArrayOf(1))
                else -> statement.executeLargeUpdate(sql, arrayOf("id"))
            }
            assertEquals(3L, count)
            assertEquals(3, statement.updateCount)
            statement.generatedKeys.use { keys ->
                assertTrue(keys.next())
                assertEquals(3L, keys.getLong(1))
            }
        }
    }

    @Test
    fun preparedLargeUpdateUsesBoundParameters() = withTable { connection ->
        connection.prepareStatement("INSERT INTO items(value) VALUES (?), (?), (?)").use { statement ->
            statement.setInt(1, 1)
            statement.setInt(2, 2)
            statement.setInt(3, 3)
            assertEquals(3L, statement.executeLargeUpdate())
            assertEquals(3, statement.updateCount)
        }
    }

    @Test
    fun largeUpdatesPreserveUpdateLifecycleAndSqlExceptions() = withTable { connection ->
        val statement = connection.createStatement()
        statement.use {
            assertEquals(3L, it.executeLargeUpdate("INSERT INTO items(value) VALUES (1), (2), (3)"))
            assertEquals(3L, it.executeLargeUpdate("UPDATE items SET value = value + 1"))
            assertEquals(0L, it.executeLargeUpdate("DELETE FROM items WHERE value > 99"))
            assertFailsWith<SQLException> { it.executeLargeUpdate("UPDATE missing SET value = 1") }
        }
        assertFailsWith<SQLException> { statement.executeLargeUpdate("DELETE FROM items") }
    }

    private fun withTable(block: (Connection) -> Unit) {
        SelektDataSource().apply { databasePath = ":memory:" }.use { source ->
            source.connection.use { connection ->
                connection.createStatement().use {
                    it.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY, value INTEGER)")
                }
                block(connection)
            }
        }
    }
}
