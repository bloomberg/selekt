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

import com.bloomberg.selekt.jdbc.util.ConnectionURL
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcSQLiteUriTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun readOnlyUriPreservesAnExistingDatabaseAndRejectsWrites(dataSource: Boolean) {
        val path = directory.resolve("readonly.db")
        connect("jdbc:sqlite:$path?journalMode=DELETE").use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
        }
        withConnection("jdbc:sqlite:file:$path?mode=ro&immutable=1", dataSource) { connection ->
            assertFailsWith<SQLException> {
                connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            }
            assertTrue(connection.isReadOnly)
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
    }

    @Test
    fun memoryModeSharesTheDatabaseWithoutCreatingAFile() {
        val path = directory.resolve("memory.db")
        val url = "jdbc:sqlite:file:$path?mode=memory&cache=shared"
        connect(url).use { first ->
            connect(url).use { second ->
                first.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
                assertEquals("0", scalar(second, "SELECT count(*) FROM items"))
                assertFalse(Files.exists(path))
            }
        }
    }

    @Test
    fun distinctMemoryUriQueriesHaveDistinctCacheEntries() {
        connect("jdbc:sqlite:file::memory:?firstDatabase").use { first ->
            first.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
            connect("jdbc:sqlite:file::memory:?secondDatabase").use { second ->
                assertEquals("0", scalar(second, "SELECT count(*) FROM sqlite_schema WHERE name = 'items'"))
            }
        }
    }

    @Test
    fun resourceUrlsAreRejectedWithoutCreatingStrayFiles() {
        val name = "jdbc-resource-${UUID.randomUUID()}.db"
        val stray = Path.of(":resource:$name")
        try {
            assertFailsWith<SQLException> { connect("jdbc:sqlite::resource:$name").close() }
            assertFalse(Files.exists(stray))
        } finally {
            Files.deleteIfExists(stray)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun unknownUrlPropertiesWarnWithoutDisclosingTheirValues(dataSource: Boolean) {
        withConnection("jdbc:sqlite::memory:?unknownOption=private-value", dataSource) { connection ->
            val warning = assertNotNull(connection.warnings)
            assertTrue(warning.message.orEmpty().contains("unknownOption"))
            assertFalse(warning.message.orEmpty().contains("private-value"))
        }
    }

    @Test
    fun fullUriIsPreservedWhileDiagnosticsRedactSecrets() {
        val uri = "file:database.db?mode=ro&firstDatabase&password=private-value"
        val parsed = ConnectionURL.parse("jdbc:sqlite:$uri")
        assertEquals(uri, parsed.databasePath)
        assertFalse(parsed.toString().contains("private-value"))
        assertTrue(parsed.toString().contains("&firstDatabase&"))
    }

    private fun withConnection(url: String, dataSource: Boolean, block: (Connection) -> Unit) {
        if (dataSource) {
            SelektDataSource().use { source ->
                source.databasePath = url.removePrefix("jdbc:sqlite:")
                source.connection.use(block)
            }
        } else {
            connect(url).use(block)
        }
    }

    private fun connect(url: String): Connection = assertNotNull(SelektDriver().connect(url, Properties()))

    private fun scalar(connection: Connection, sql: String): String? = connection.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            assertTrue(rows.next())
            rows.getString(1)
        }
    }
}
