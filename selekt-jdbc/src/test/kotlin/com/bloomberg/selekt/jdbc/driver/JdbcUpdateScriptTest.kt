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
import java.sql.SQLException
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcUpdateScriptTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun updateExecutesEveryStatementInAScript() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(1, statement.executeUpdate(
                    "CREATE TABLE first(value); CREATE TABLE second(value); INSERT INTO first VALUES (1);"
                ))
            }
            assertEquals(1, count(connection, "first"))
            assertEquals(0, count(connection, "second"))
        }
    }

    @Test
    fun scriptHonoursQuotedSemicolonsAndComments() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value TEXT)")
                assertEquals(2, statement.executeUpdate(
                    "INSERT INTO items VALUES ('a;it''s'); -- ignored;\n" +
                        "/* ignored; */ INSERT INTO items VALUES ('b;'); /* trailing; */"
                ))
            }
            assertEquals(2, count(connection, "items"))
        }
    }

    @Test
    fun triggerBodiesRemainOneStatement() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                assertEquals(3, statement.executeUpdate(
                    "CREATE TABLE history(value INTEGER); " +
                        "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                        "INSERT INTO history VALUES (new.value); " +
                        "UPDATE items SET value=value WHERE rowid=new.rowid; END; " +
                        "INSERT INTO items VALUES (7);"
                ))
            }
            assertEquals(1, count(connection, "history"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [";", "; /* empty trigger statement */ ;"])
    fun emptyStatementsInsideTriggerBodiesAreRejected(emptyStatement: String) {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("CREATE TABLE history(value INTEGER)")
                assertFailsWith<SQLException> {
                    statement.executeUpdate(
                        "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                            "INSERT INTO history VALUES (new.value); $emptyStatement " +
                            "INSERT INTO history VALUES (new.value); END; " +
                            "INSERT INTO items VALUES (7);"
                    )
                }
                statement.executeUpdate("INSERT INTO items VALUES (8)")
            }
            assertEquals(1, count(connection, "items"))
            assertEquals(0, count(connection, "history"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "CREATE TABLE extra(value INTEGER)",
        "CREATE INDEX value_index ON items(value)",
        "ALTER TABLE items ADD COLUMN extra INTEGER",
        "DROP TABLE discarded",
        "DROP INDEX discarded_index",
        "REINDEX",
        "VACUUM",
        "PRAGMA user_version=7"
    ])
    fun nonDmlStatementsDoNotRepeatThePreviousUpdateCount(sql: String) {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER UNIQUE)")
                statement.executeUpdate("CREATE TABLE discarded(value INTEGER)")
                statement.executeUpdate("CREATE INDEX discarded_index ON discarded(value)")
                assertEquals(1, statement.executeUpdate(
                    "INSERT INTO items VALUES (1); /* leading comment */ ; -- empty statement\n$sql"
                ))
                assertEquals(1, statement.updateCount)
            }
            assertEquals(1, count(connection, "items"))
        }
    }

    @Test
    fun ddlOnlyScriptDoesNotReuseAnEarlierInsertCount() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("INSERT INTO items VALUES (1)")
                assertEquals(0, statement.executeUpdate("CREATE TABLE first(value); CREATE TABLE second(value)"))
                assertEquals(0, statement.updateCount)
            }
            assertEquals(0, count(connection, "first"))
            assertEquals(0, count(connection, "second"))
        }
    }

    @Test
    fun mixedScriptCountsDmlRowsAndTriggerEffects() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER PRIMARY KEY)")
                statement.executeUpdate("CREATE TABLE history(value INTEGER)")
                statement.executeUpdate(
                    "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                        "INSERT INTO history VALUES (new.value); END"
                )
                assertEquals(15, statement.executeUpdate(
                    "INSERT INTO items VALUES (1), (2), (3); " +
                        "CREATE INDEX value_index ON items(value); " +
                        "/* DML with a CTE */ WITH changed(value) AS (VALUES (1), (2)) " +
                        "UPDATE items SET value=value+10 WHERE value IN changed; " +
                        "REPLACE INTO items VALUES (11); " +
                        "DELETE FROM items WHERE value=3; " +
                        "WITH added(value) AS (VALUES (4), (5)) INSERT INTO items SELECT value FROM added; " +
                        "PRAGMA user_version=8;"
                ))
                assertEquals(15, statement.updateCount)
            }
            assertEquals(4, count(connection, "items"))
            assertEquals(6, count(connection, "history"))
        }
    }

    @Test
    fun emptyStatementsOutsideTriggerBodiesRemainValid() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(2, statement.executeUpdate(
                    "; /* leading empty statements */ ; CREATE TABLE items(value INTEGER); ; " +
                        "CREATE TABLE history(value INTEGER); " +
                        "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                        "INSERT INTO history VALUES (new.value); END; ; /* between statements */ ; " +
                        "INSERT INTO items VALUES (7); ;"
                ))
            }
            assertEquals(1, count(connection, "history"))
        }
    }

    @Test
    fun scriptCountIncludesForeignKeyCascadesButExcludesEarlierChanges() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE parents(value INTEGER PRIMARY KEY)")
                statement.executeUpdate(
                    "CREATE TABLE children(parent INTEGER REFERENCES parents(value) ON DELETE CASCADE)"
                )
                statement.executeUpdate("INSERT INTO parents VALUES (1), (2)")
                statement.executeUpdate("INSERT INTO children VALUES (1), (1), (2)")
                assertEquals(5, statement.executeUpdate(
                    "DELETE FROM parents WHERE value=1; DELETE FROM parents WHERE value=2"
                ))
                assertEquals(5, statement.updateCount)
            }
            assertEquals(0, count(connection, "parents"))
            assertEquals(0, count(connection, "children"))
        }
    }

    @Test
    fun scriptCounterUsesThePrimaryWhileAnOlderReaderRemainsOpen() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("CREATE TABLE history(value INTEGER)")
                statement.executeUpdate("INSERT INTO items VALUES (1), (2), (3)")
                statement.executeUpdate(
                    "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                        "INSERT INTO history VALUES (new.value); END"
                )
            }
            connection.createStatement().use { reader ->
                val rows = reader.executeQuery("SELECT value FROM items ORDER BY value")
                assertTrue(rows.next())
                assertEquals(1, rows.getInt(1))
                connection.createStatement().use { writer ->
                    assertEquals(4, writer.executeUpdate(
                        "INSERT INTO items VALUES (4); INSERT INTO items VALUES (5)"
                    ))
                    assertEquals(4, writer.updateCount)
                }
                assertTrue(rows.next())
                assertEquals(2, rows.getInt(1))
                assertTrue(rows.next())
                assertEquals(3, rows.getInt(1))
            }
            assertEquals(5, count(connection, "items"))
            assertEquals(2, count(connection, "history"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "INSERT INTO items VALUES (1) RETURNING value",
        "UPDATE items SET value=2 RETURNING value",
        "DELETE FROM items RETURNING value",
        "WITH added(value) AS (VALUES (2)) INSERT INTO items SELECT value FROM added RETURNING value",
        "EXPLAIN INSERT INTO items VALUES (1)",
        "EXPLAIN QUERY PLAN UPDATE items SET value=2"
    ])
    fun resultProducingStatementsAreRejectedBeforeExecution(sql: String) {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("CREATE TABLE history(value INTEGER)")
                statement.executeUpdate("INSERT INTO items VALUES (7)")
                assertFailsWith<SQLException> {
                    statement.executeUpdate("$sql; INSERT INTO history VALUES (9)")
                }
                statement.executeQuery("SELECT value FROM items").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(7, rows.getInt(1))
                }
            }
            assertEquals(1, count(connection, "items"))
            assertEquals(0, count(connection, "history"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["\u000B", "/* comment */ \u000B", "\t\n \r\u000C\u000B"])
    fun sqliteWhitespaceBeforeDmlPreservesItsCount(prefix: String) {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(1, statement.executeUpdate(
                    "CREATE TABLE items(value INTEGER); $prefix INSERT INTO items VALUES (1)"
                ))
                assertEquals(1, statement.updateCount)
            }
            assertEquals(1, count(connection, "items"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["\u00A0", "\u2003", "\u2028", "\u000B", "/* comment */\u000B"])
    fun nonSqliteWhitespaceInATailIsNotIgnored(tail: String) {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                assertFailsWith<SQLException> { statement.executeUpdate("INSERT INTO items VALUES (1);$tail") }
            }
            assertEquals(1, count(connection, "items"))
        }
    }

    @Test
    fun sqliteWhitespaceOnlyTailRemainsValid() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                assertEquals(1, statement.executeUpdate("INSERT INTO items VALUES (1); \t\n\r\u000B"))
            }
            assertEquals(1, count(connection, "items"))
        }
    }

    @Test
    fun triggerLiteralsAndCommentsDoNotEndTheTrigger() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("CREATE TABLE history(value TEXT)")
                assertEquals(3, statement.executeUpdate(
                    "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                        "INSERT INTO history VALUES ('first; END;'); /* ; END; */ " +
                        "INSERT INTO history VALUES ('second;'); -- ; END;\n" +
                        "END; INSERT INTO items VALUES (7)"
                ))
                statement.executeQuery("SELECT value FROM history ORDER BY rowid").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("first; END;", rows.getString(1))
                    assertTrue(rows.next())
                    assertEquals("second;", rows.getString(1))
                }
            }
            assertEquals(2, count(connection, "history"))
        }
    }

    @Test
    fun incompleteTriggerDoesNotInstallOrExecuteItsBody() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("CREATE TABLE history(value INTEGER)")
                assertFailsWith<SQLException> {
                    statement.executeUpdate(
                        "CREATE TRIGGER copy_value AFTER INSERT ON items BEGIN " +
                            "INSERT INTO history VALUES (1); INSERT INTO history VALUES (2);"
                    )
                }
                statement.executeQuery("SELECT count(*) FROM sqlite_schema WHERE type='trigger'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(0, rows.getInt(1))
                }
                statement.executeUpdate("INSERT INTO items VALUES (7)")
            }
            assertEquals(1, count(connection, "items"))
            assertEquals(0, count(connection, "history"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["BEGIN", "COMMIT", "ROLLBACK"])
    fun rejectedTransactionControlsDoNotEndTheJdbcTransaction(sql: String) {
        connect().use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(value INTEGER)") }
            connection.autoCommit = false
            connection.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO items VALUES (7)")
                assertFailsWith<SQLException> { statement.executeUpdate("$sql; INSERT INTO items VALUES (8)") }
            }
            connection.rollback()
            assertEquals(0, count(connection, "items"))
        }
    }

    @Test
    fun nonQueryPragmaInScriptTakesEffect() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertEquals(0, statement.executeUpdate("CREATE TABLE items(value INTEGER); PRAGMA user_version=7"))
                statement.executeQuery("PRAGMA user_version").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(7, rows.getInt(1))
                }
            }
        }
    }

    @Test
    fun scriptParticipatesInManualTransactions() {
        connect().use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(value INTEGER)") }
            connection.autoCommit = false
            connection.createStatement().use {
                assertEquals(2, it.executeUpdate("INSERT INTO items VALUES (1); INSERT INTO items VALUES (2)"))
            }
            connection.rollback()
            assertEquals(0, count(connection, "items"))
        }
    }

    @Test
    fun invalidTailRaisesAnException() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertFailsWith<SQLException> {
                    statement.executeUpdate("CREATE TABLE items(value INTEGER); invalid tail")
                }
            }
        }
    }

    @Test
    fun queryInAnUpdateScriptRaisesAnException() {
        connect().use { connection ->
            connection.createStatement().use { statement ->
                assertFailsWith<SQLException> { statement.executeUpdate("CREATE TABLE items(value); SELECT 1") }
            }
        }
    }

    private fun count(connection: Connection, table: String): Int = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT count(*) FROM $table").use { rows ->
            assertTrue(rows.next())
            rows.getInt(1)
        }
    }

    private fun connect(): Connection = assertNotNull(SelektDriver().connect(
        "jdbc:sqlite:${directory.resolve("scripts.db")}", Properties()
    ))
}
