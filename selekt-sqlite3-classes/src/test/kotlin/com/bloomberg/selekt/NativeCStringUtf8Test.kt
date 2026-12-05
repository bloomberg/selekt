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

package com.bloomberg.selekt

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class NativeCStringUtf8Test {
    private val sqlite = externalSQLiteSingleton()

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `exec and prepared literals use the same UTF-8 bytes as bound text`() = withDatabase { db ->
        val values = listOf(
            "", "ASCII", "é中", "\uD83C\uDF0D", "é\uD83C\uDF0D中".repeat(64),
            "\u007F\u0080\u07FF\u0800\uFFFF\uD800\uDC00\uDBFF\uDFFF",
            "\uD800", "\uDC00", "\uD800x\uDC00", "\uD800\uD83C\uDF0D\uDC00"
        )
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE literals(value TEXT)"))
        values.forEach { value ->
            assertEquals(SQL_OK, sqlite.exec(db, "DELETE FROM literals; INSERT INTO literals VALUES('$value')"))
            val sql = "SELECT '$value', ?, value FROM literals"
            withStatement(db, sql) { statement ->
                assertEquals(SQL_OK, sqlite.bindText(statement, 1, value))
                assertEquals(100, sqlite.step(statement))
                val expected = value.toByteArray(Charsets.UTF_8)
                repeat(3) { column ->
                    assertContentEquals(expected, sqlite.columnBlob(statement, column))
                    assertEquals(String(expected, Charsets.UTF_8), sqlite.columnText(statement, column))
                }
            }
        }
    }

    @Test
    fun `supplementary parameter and blob identifiers match standard UTF-8`() = withDatabase { db ->
        val identifier = "\uD83C\uDF0D"
        val table = "table_$identifier"
        val column = "column_$identifier"
        assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE \"$table\"(\"$column\" BLOB)"))
        assertEquals(SQL_OK, sqlite.exec(db, "INSERT INTO \"$table\" VALUES(x'0102')"))
        // Compare against a bound name so identical bugs in SQL and identifier conversion cannot mask a failure.
        withStatement(db, "SELECT name FROM sqlite_schema WHERE name = ?") { statement ->
            assertEquals(SQL_OK, sqlite.bindText(statement, 1, table))
            assertEquals(100, sqlite.step(statement))
            assertEquals(table, sqlite.columnText(statement, 0))
        }
        withStatement(db, "SELECT :$identifier") { statement ->
            assertEquals(1, sqlite.bindParameterIndex(statement, ":$identifier"))
            assertEquals(0, sqlite.bindParameterIndex(statement, ":absent"))
        }
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.blobOpen(db, "main", table, column, 1, 0, holder))
        try {
            assertEquals(2, sqlite.blobBytes(holder.single()))
        } finally {
            assertEquals(SQL_OK, sqlite.blobClose(holder.single()))
        }
    }

    @Test
    fun `supplementary database path creates and reopens the requested file`() {
        val file = File(tempDir, "database_\uD83C\uDF0D.db")
        withDatabase(file.absolutePath) { db ->
            assertEquals(SQL_OK, sqlite.exec(db, "CREATE TABLE saved(value); INSERT INTO saved VALUES(42)"))
        }
        assertTrue(file.isFile)
        assertContentEquals(arrayOf(file.name), tempDir.list())
        withDatabase(file.absolutePath) { db ->
            withStatement(db, "SELECT value FROM saved") { statement ->
                assertEquals(100, sqlite.step(statement))
                assertEquals(42, sqlite.columnInt(statement, 0))
            }
        }
    }

    @Test
    fun `NUL is rejected before native SQL paths and identifiers are used`() = withDatabase { db ->
        listOf("", "\uD83C\uDF0D", "é中".repeat(64)).forEach { prefix ->
            val rejectedSql = "SELECT '$prefix\u0000ignored'"
            assertRejected { sqlite.exec(db, rejectedSql) }
            val statementHolder = LongArray(1)
            assertRejected { sqlite.prepareV2(db, rejectedSql, rejectedSql.length, statementHolder) }
            assertEquals(0L, statementHolder.single())
            val file = File(tempDir, "prefix$prefix")
            val dbHolder = LongArray(1)
            assertRejected { sqlite.openV2("${file.absolutePath}\u0000ignored", 6, dbHolder) }
            assertEquals(0L, dbHolder.single())
            assertFalse(file.exists())
            withStatement(db, "SELECT :value") { statement ->
                assertRejected { sqlite.bindParameterIndex(statement, ":value$prefix\u0000ignored") }
            }
            listOf(
                Triple("main\u0000$prefix", "items", "value"),
                Triple("main", "items\u0000$prefix", "value"),
                Triple("main", "items", "value\u0000$prefix")
            ).forEach { (schema, table, column) ->
                val blobHolder = LongArray(1)
                assertRejected { sqlite.blobOpen(db, schema, table, column, 1, 0, blobHolder) }
                assertEquals(0L, blobHolder.single())
            }
        }
        // Rejected conversions must leave the connection usable.
        assertEquals(SQL_OK, sqlite.exec(db, "SELECT 1"))
    }

    private fun assertRejected(block: () -> Unit) {
        val failure = assertFailsWith<IllegalArgumentException>(block = block)
        assertEquals("Native C strings must not contain NUL.", failure.message)
    }

    private fun withDatabase(path: String = ":memory:", block: (Long) -> Unit) {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(path, 6, holder))
        try {
            block(holder.single())
        } finally {
            assertEquals(SQL_OK, sqlite.closeV2(holder.single()))
        }
    }

    private fun withStatement(db: Long, sql: String, block: (Long) -> Unit) {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(db, sql, sql.toByteArray(Charsets.UTF_8).size, holder))
        try {
            block(holder.single())
        } finally {
            assertEquals(SQL_OK, sqlite.finalize(holder.single()))
        }
    }
}
