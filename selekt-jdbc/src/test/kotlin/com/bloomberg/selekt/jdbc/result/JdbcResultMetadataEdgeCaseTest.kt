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

package com.bloomberg.selekt.jdbc.result

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.sql.Connection
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Statement
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@Timeout(15)
internal class JdbcResultMetadataEdgeCaseTest {
    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun classNamesRemainAvailableAfterExhaustion(resultSetType: Int) = withConnection { connection ->
        connection.createStatement().use {
            it.executeUpdate("CREATE TABLE items(id INTEGER, value TEXT)")
            it.executeUpdate("INSERT INTO items VALUES(1, 'text')")
        }
        connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            for (suffix in listOf("", " WHERE 0")) {
                statement.executeQuery("SELECT id, value FROM items$suffix").use { rows ->
                    val metadata = rows.metaData
                    assertEquals("java.lang.Long", metadata.getColumnClassName(1))
                    while (rows.next()) {
                        assertEquals("java.lang.Long", metadata.getColumnClassName(1))
                        assertEquals("java.lang.String", metadata.getColumnClassName(2))
                    }
                    assertEquals("java.lang.Long", metadata.getColumnClassName(1))
                    assertEquals("java.lang.String", metadata.getColumnClassName(2))
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun metadataCreatedOnACurrentRowSeesItsStorageClass(resultSetType: Int) = withConnection { connection ->
        connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            statement.executeQuery("SELECT 1, 1.25, x'01', 'text', NULL").use { rows ->
                assertTrue(rows.next())
                val metadata = rows.metaData
                for (column in 1..metadata.columnCount) {
                    val value = rows.getObject(column)
                    assertTrue(value == null || Class.forName(metadata.getColumnClassName(column)).isInstance(value))
                }
                assertFalse(rows.next())
                for (column in 1..metadata.columnCount) {
                    Class.forName(metadata.getColumnClassName(column))
                }
            }
        }
    }

    @Test
    fun schemaAttributesUseQualifiedOriginsAndBoundNames() = withConnection { connection ->
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE \"same' name\"(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
            statement.executeUpdate("CREATE TEMP TABLE \"same' name\"(id INT, value TEXT)")
            statement.execute("ATTACH ':memory:' AS \"other' schema\"")
            statement.resultSet?.use { assertFalse(it.next()) }
            statement.executeUpdate("CREATE TABLE \"other' schema\".\"same' name\"(id INTEGER PRIMARY KEY DESC, value TEXT)")
            val schemas = listOf("main", "temp", "other' schema")
            for (schema in schemas) {
                statement.executeQuery("SELECT id AS alias, value FROM \"$schema\".\"same' name\"").use { rows ->
                    val metadata = rows.metaData
                    assertEquals(schema == "main", metadata.isAutoIncrement(1))
                    assertEquals(
                        if (schema == "main") { ResultSetMetaData.columnNullableUnknown } else { ResultSetMetaData.columnNullable },
                        metadata.isNullable(2)
                    )
                    assertEquals("id", metadata.getColumnName(1))
                }
            }
        }
    }

    @Test
    fun schemaCacheIsScopedToEachResultSetAndTransaction() = withConnection { connection ->
        connection.autoCommit = false
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
            repeat(20) {
                statement.executeQuery("SELECT id, value FROM items").use { rows ->
                    assertTrue(rows.metaData.isAutoIncrement(1))
                    assertEquals(ResultSetMetaData.columnNullableUnknown, rows.metaData.isNullable(2))
                }
            }
        }
        connection.rollback()
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE items(id INT, value TEXT)")
            statement.executeQuery("SELECT id, value FROM items").use { rows ->
                assertFalse(rows.metaData.isAutoIncrement(1))
                assertEquals(ResultSetMetaData.columnNullable, rows.metaData.isNullable(2))
                assertFailsWith<SQLException> { rows.metaData.isNullable(0) }
                assertFailsWith<SQLException> { rows.metaData.isAutoIncrement(3) }
            }
        }
        connection.rollback()
    }

    @ParameterizedTest
    @ValueSource(ints = [ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_SENSITIVE])
    fun originConstraintsDoNotPromiseNonNullResults(resultSetType: Int) = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE l(id INTEGER PRIMARY KEY)")
            statement.executeUpdate("CREATE TABLE r(id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
            statement.executeUpdate("INSERT INTO l VALUES(1)")
            statement.executeUpdate("CREATE VIEW v AS SELECT r.id,r.value FROM l LEFT JOIN r ON 0")
        }
        val queries = listOf(
            "SELECT r.id,r.value FROM l LEFT JOIN r ON 0",
            "SELECT l.id FROM l RIGHT JOIN (SELECT 1) ON 0",
            "SELECT r.id,r.value FROM l FULL JOIN r ON 0",
            "SELECT id FROM l UNION ALL SELECT NULL",
            "SELECT * FROM v"
        )
        connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY).use { statement ->
            for (sql in queries) {
                assertQueryNullabilityUnknown(statement, sql)
            }
        }
    }

    @Test
    fun declaredSizesHandleBoundsWhitespaceAndMalformedTypes() = withConnection { connection ->
        val cases = listOf(
            Triple("VARCHAR(1024)", 1024, 0), Triple("DECIMAL(1024, 128)", 1024, 128),
            Triple("DECIMAL(0,0)", 0, 0), Triple("VARCHAR(+12)", 12, 0),
            Triple("VARCHAR(2147483647)", Int.MAX_VALUE, 0), Triple("VARCHAR(2147483648)", 0, 0),
            Triple("VARCHAR(-1)", 0, 0), Triple("VARCHAR(12", 0, 0), Triple("VARCHAR()", 0, 0),
            Triple("VARCHAR(nope)", 0, 0)
        )
        val columns = cases.mapIndexed { column, case -> "c$column \"${case.first}\"" }
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE sizes(${columns.joinToString()})")
            statement.executeQuery("SELECT * FROM sizes").use { rows ->
                cases.forEachIndexed { column, case ->
                    assertEquals(case.second, rows.metaData.getPrecision(column + 1), case.first)
                    assertEquals(case.third, rows.metaData.getScale(column + 1), case.first)
                }
            }
        }
    }

    @Test
    fun warmedMetadataAccessDoesNotAllocate() = withConnection { connection ->
        val bean = ManagementFactory.getThreadMXBean()
        assumeTrue(bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported, "Requires allocation counters")
        bean as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE items(value VARCHAR(1024) NOT NULL, amount DECIMAL(1024,128))")
            statement.executeQuery("SELECT * FROM items").use { rows ->
                val metadata = rows.metaData
                var checksum = 0
                repeat(100_000) {
                    checksum += metadata.getPrecision(1) + metadata.getScale(2) + metadata.isNullable(1)
                    checksum += if (metadata.isAutoIncrement(1)) { 1 } else { 0 }
                }
                val thread = Thread.currentThread().id
                val before = bean.getThreadAllocatedBytes(thread)
                repeat(100_000) {
                    checksum += metadata.getPrecision(1) + metadata.getScale(2) + metadata.isNullable(1)
                    checksum += if (metadata.isAutoIncrement(1)) { 1 } else { 0 }
                }
                val allocated = bean.getThreadAllocatedBytes(thread) - before
                assertTrue(checksum > 0)
                assertTrue(allocated <= 100_000, "Warm metadata access allocated $allocated bytes for 100,000 iterations")
            }
        }
    }

    @Test
    fun wideLabelLookupsPreserveSchemaAndRowMetadata() = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE items(value INTEGER PRIMARY KEY)")
            statement.executeUpdate("INSERT INTO items VALUES(1)")
            val columns = (1..64).joinToString { "value AS c$it" }
            statement.executeQuery("SELECT $columns FROM items").use { rows ->
                assertEquals(64, rows.findColumn("c64"))
                assertEquals(1, rows.findColumn("c1"))
                assertTrue(rows.next())
                assertEquals("java.lang.Long", rows.metaData.getColumnClassName(1))
                assertTrue(rows.metaData.isAutoIncrement(1))
                assertEquals(ResultSetMetaData.columnNullableUnknown, rows.metaData.isNullable(64))
            }
        }
    }

    @Test
    fun generatedColumnsAndCompositeKeysRetainSchemaAttributes() = withConnection { connection ->
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                "CREATE TABLE items(a INTEGER, b INTEGER, c TEXT GENERATED ALWAYS AS (a+b) STORED NOT NULL, " +
                    "PRIMARY KEY(a,b)) WITHOUT ROWID"
            )
            statement.executeQuery("SELECT a, b, c, a+b FROM items").use { rows ->
                val metadata = rows.metaData
                for (column in 1..3) {
                    assertEquals(ResultSetMetaData.columnNullableUnknown, metadata.isNullable(column))
                    assertFalse(metadata.isAutoIncrement(column))
                }
                assertEquals(ResultSetMetaData.columnNullableUnknown, metadata.isNullable(4))
            }
        }
    }

    private fun assertQueryNullabilityUnknown(statement: Statement, sql: String) {
        statement.executeQuery(sql).use { rows ->
            val metadata = rows.metaData
            assertNullabilityUnknown(metadata, sql)
            var nullSeen = false
            while (rows.next()) {
                val currentHasNull = (1..metadata.columnCount).any { rows.getObject(it) == null }
                nullSeen = nullSeen || currentHasNull
                assertNullabilityUnknown(metadata, sql)
            }
            assertTrue(nullSeen, sql)
            assertNullabilityUnknown(metadata, sql)
        }
    }

    private fun assertNullabilityUnknown(metadata: ResultSetMetaData, sql: String) {
        for (column in 1..metadata.columnCount) {
            assertEquals(ResultSetMetaData.columnNullableUnknown, metadata.isNullable(column), sql)
        }
    }

    private fun withConnection(block: (Connection) -> Unit) {
        SelektDataSource().apply { databasePath = ":memory:" }.use { source ->
            source.connection.use(block)
        }
    }
}
