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
import java.sql.SQLFeatureNotSupportedException
import java.util.Properties
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcSQLiteUriTest {
    @ParameterizedTest
    @ValueSource(strings = ["literal%.db", "literal%2.db", "literal%GG.db", "literal%６F.db"])
    fun malformedPercentEscapesRemainLiteralFileNames(name: String) {
        val path = directory.resolve(name)
        connect("jdbc:sqlite:file:$path?mode=rwc").use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(value INTEGER)") }
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
        assertTrue(Files.exists(path))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun unicodeLookalikesAreNotDecodedAsSqliteHexDigits(dataSource: Boolean) {
        val path = directory.resolve("ascii-hex.db")
        withConnection("jdbc:sqlite:file:$path?m%６Fde=ro", dataSource) { connection ->
            assertFalse(connection.isReadOnly)
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(value INTEGER)") }
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
        assertTrue(Files.exists(path))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun fragmentQueriesDoNotChangeConnectionProperties(dataSource: Boolean) {
        val path = directory.resolve("fragment.db")
        withConnection("jdbc:sqlite:file:$path#ignored?busyTimeout=invalid&mode=memory&key=ignored", dataSource) { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(value INTEGER)") }
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
        assertTrue(Files.exists(path))
    }

    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun duplicateUriModeParametersAreRejectedBeforeOpeningTheDatabase(dataSource: Boolean) {
        listOf(
            "mode=ro&mode=rw", "mode=rw&mode=ro", "mode=rwc&mode=rwc", "mode=memory&mode=memory",
            "mode=ro&m%6Fde=rw", "mode=ro&mode%00ignored=ro"
        ).forEachIndexed { index, query ->
            val path = directory.resolve("duplicate-$index.db")
            val failure = assertFailsWith<SQLFeatureNotSupportedException> {
                withConnection("jdbc:sqlite:file:$path?$query", dataSource) { }
            }
            assertEquals("0A000", failure.sqlState)
            assertEquals("Duplicate SQLite URI mode parameters are not supported", failure.message)
            assertFalse(Files.exists(path))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun readOnlyUriPreservesAnExistingDatabaseAndRejectsWrites(dataSource: Boolean) {
        val path = directory.resolve("readonly.db")
        connect("jdbc:sqlite:$path?journalMode=DELETE").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE items(id INTEGER)")
                it.executeUpdate("INSERT INTO items VALUES (7)")
            }
        }
        withConnection("jdbc:sqlite:file:$path?mode=ro&immutable=1&journalMode=WAL", dataSource) { connection ->
            // Applying the requested WAL mode to this read-only DELETE database would fail during opening.
            assertEquals("delete", scalar(connection, "SELECT journal_mode FROM pragma_journal_mode"))
            assertEquals("7", scalar(connection, "SELECT id FROM items"))
            assertFailsWith<SQLException> {
                connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (1)") }
            }
            assertTrue(connection.isReadOnly)
            assertEquals("7", scalar(connection, "SELECT id FROM items"))
            assertEquals("1", scalar(connection, "SELECT count(*) FROM items"))
            assertEquals("delete", scalar(connection, "SELECT journal_mode FROM pragma_journal_mode"))
        }
        connect("jdbc:sqlite:$path?journalMode=DELETE").use { connection ->
            assertEquals("7", scalar(connection, "SELECT id FROM items"))
            assertEquals("1", scalar(connection, "SELECT count(*) FROM items"))
            assertEquals("delete", scalar(connection, "SELECT journal_mode FROM pragma_journal_mode"))
        }
    }

    @ParameterizedTest
    @CsvSource("rw, false", "rwc, false", "rw, true", "rwc, true")
    fun readWriteUriModesAllowPooledReaders(mode: String, dataSource: Boolean) {
        val path = directory.resolve("readwrite.db")
        connect("jdbc:sqlite:$path").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE items(id INTEGER)")
                it.executeUpdate("INSERT INTO items VALUES (7)")
            }
        }
        withConnection("jdbc:sqlite:file:$path?mode=$mode&cache=private", dataSource) { connection ->
            assertEquals("7", scalar(connection, "SELECT id FROM items"))
            connection.createStatement().use { it.executeUpdate("INSERT INTO items VALUES (8)") }
            assertEquals("2", scalar(connection, "SELECT count(*) FROM items"))
        }
    }

    @ParameterizedTest
    @CsvSource(
        "?other=%3F%26%3D%23&mode=memory, true",
        "?mode=memory%00ignored, true",
        "?mode%00ignored=memory, true",
        "?m%6Fde=mem%6Fry, true",
        "?mode=memory#ignored?mode=rwc, true",
        "%3Fmode=memory, false",
        "?other=1%26mode=memory, false",
        "?mode%3Dmemory, false",
        "#ignored?mode=memory, false",
        "?other=%00&mode=rwc, false",
        "%00ignored?mode=rwc, false"
    )
    fun escapedUriComponentsMatchNativeStorageAndCacheLifetime(suffix: String, memory: Boolean) {
        val url = "jdbc:sqlite:file:${directory.resolve("escaped.db")}$suffix"
        assertEquals(memory, ConnectionURL.parse(url).isInMemoryDatabase)
        connect(url).use { first ->
            val nativePath = scalar(first, "SELECT file FROM pragma_database_list WHERE name = 'main'")
            assertEquals(memory, nativePath.isNullOrEmpty())
            first.createStatement().use {
                it.executeUpdate("CREATE TABLE items(id INTEGER)")
                it.executeUpdate("INSERT INTO items VALUES (7)")
            }
            connect(url).use { second ->
                assertEquals("7", scalar(second, "SELECT id FROM items"))
            }
        }
        connect(url).use { reopened ->
            val expectedTables = if (memory) { "0" } else { "1" }
            assertEquals(expectedTables, scalar(reopened, "SELECT count(*) FROM sqlite_schema WHERE name = 'items'"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["file:%3Amemory%3A", "file:%3Amemory%3A%00ignored", "file::memory:#ignored"])
    fun encodedMemoryPathsMatchNativeStorage(uri: String) {
        val url = "jdbc:sqlite:$uri"
        assertTrue(ConnectionURL.parse(url).isInMemoryDatabase)
        connect(url).use { connection ->
            assertEquals("", scalar(connection, "SELECT file FROM pragma_database_list WHERE name = 'main'"))
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
        connect(url).use { reopened ->
            assertEquals("0", scalar(reopened, "SELECT count(*) FROM sqlite_schema WHERE name = 'items'"))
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

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun resourceUrlsAreRejectedWithoutCreatingStrayFiles(dataSource: Boolean) {
        val name = "jdbc-resource-${UUID.randomUUID()}.db"
        val stray = Path.of(":resource:$name")
        try {
            val failure = assertFailsWith<SQLException> {
                withConnection("jdbc:sqlite::resource:$name", dataSource) { }
            }
            assertEquals("0A000", failure.sqlState)
            assertFalse(Files.exists(stray))
        } finally {
            Files.deleteIfExists(stray)
        }
    }

    @Test
    fun unknownUrlPropertiesWarnEvenWhenAlsoSuppliedAsAdditionalProperties() {
        val url = "jdbc:sqlite::memory:?unknownOption=uri-value"
        val properties = Properties().apply { setProperty("unknownOption", "additional-value") }
        assertFalse(SelektDriver().getPropertyInfo(url, properties).any { it.name == "unknownOption" })
        assertNotNull(SelektDriver().connect(url, properties)).use { connection ->
            val message = assertNotNull(connection.warnings).message.orEmpty()
            assertTrue(message.contains("unknownOption"))
            assertFalse(message.contains("uri-value"))
            assertFalse(message.contains("additional-value"))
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

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun unixExclusiveVfsIsSelectedThroughTheRecognisedVfsProperty(dataSource: Boolean) {
        val path = directory.resolve("exclusive-vfs.db")
        withConnection("jdbc:sqlite:file:$path?vfs=unix-excl", dataSource) { connection ->
            assertNull(connection.warnings)
            connection.createStatement().use { it.executeUpdate("CREATE TABLE items(id INTEGER)") }
            assertEquals("0", scalar(connection, "SELECT count(*) FROM items"))
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun vfsNamesUsedAsUriParameterNamesStillWarn(dataSource: Boolean) {
        val path = directory.resolve("unknown-vfs-option.db")
        withConnection("jdbc:sqlite:file:$path?unix-excl=1", dataSource) { connection ->
            assertTrue(assertNotNull(connection.warnings).message.orEmpty().contains("unix-excl"))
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
