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

import java.nio.file.Path
import java.sql.Connection
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcSqlTransactionTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["BEGIN", "-- start\nBEGIN IMMEDIATE", "/* start */ BEGIN DEFERRED TRANSACTION"])
    fun statementRollbackDiscardsWrites(begin: String) {
        connect().use { connection ->
            createSchema(connection)
            connection.createStatement().use { statement ->
                statement.execute(begin)
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                statement.execute("/* end */ ROLLBACK")
            }
            assertEquals(0, count(connection))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun preparedTransactionControlHonoursRollback(commit: Boolean) {
        connect().use { connection ->
            createSchema(connection)
            connection.prepareStatement("BEGIN").use { assertFalse(it.execute()) }
            connection.prepareStatement("INSERT INTO items VALUES (?)").use {
                it.setInt(1, 1)
                it.executeUpdate()
            }
            connection.prepareStatement(if (commit) { "COMMIT" } else { "ROLLBACK" }).use {
                assertFalse(it.execute())
            }
            assertEquals(if (commit) { 1 } else { 0 }, count(connection))
        }
    }

    @Test
    fun statementUpdateAndExecuteShareTransactionState() {
        connect().use { connection ->
            createSchema(connection)
            connection.createStatement().use { statement ->
                assertEquals(0, statement.executeUpdate("BEGIN"))
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                assertFalse(statement.execute("END TRANSACTION"))
            }
            assertEquals(1, count(connection))
        }
    }

    private fun createSchema(connection: Connection) {
        connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
    }

    private fun count(connection: Connection): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT count(*) FROM items").use { rows ->
            assertTrue(rows.next())
            rows.getInt(1)
        }
    }

    private fun connect(): Connection = assertNotNull(SelektDriver().connect(
        "jdbc:sqlite:${directory.resolve("transactions.db")}", Properties()
    ))
}
