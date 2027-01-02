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

package com.bloomberg.selekt.jdbc.util

import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class ConnectionURLTest {
    @Test
    fun decodedEmptyPropertyNamesAreIgnored() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:database.db?%20=ignored&=ignored")
        assertTrue(parsed.properties.isEmpty)
        assertEquals("jdbc:sqlite:database.db", parsed.toString())
    }

    @Test
    fun renderedPropertyNamesRetainEncodedDelimiters() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:database.db?a%2Bb=value&c%26d=other&e%3Df=third")
        val reparsed = ConnectionURL.parse(parsed.toString())
        assertEquals(parsed.properties, reparsed.properties)
        assertEquals(parsed.toString(), reparsed.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["literal%.db", "literal%2.db", "literal%GG.db", "literal%６F.db"])
    fun sqliteUriPathsAllowLiteralInvalidPercentEscapes(path: String) {
        val url = "jdbc:sqlite:file:$path?mode=rwc&other=literal%"
        val parsed = ConnectionURL.parse(url)
        assertFalse(parsed.isInMemoryDatabase)
        assertFalse(parsed.isReadOnly)
        assertEquals("literal%", parsed.getProperty("other"))
        assertEquals(url, parsed.toString())
    }

    @Test
    fun sqliteUriComponentsKeepLiteralPlusAndDecodeUtf8() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:file:database.db?other=a+b&unicode=caf%C3%A9")
        assertEquals("a+b", parsed.getProperty("other"))
        assertEquals("café", parsed.getProperty("unicode"))
        assertFalse(ConnectionURL.parse("jdbc:sqlite:file::mem%６Fry:").isInMemoryDatabase)
        assertFalse(ConnectionURL.containsEncryptionKey("jdbc:sqlite:file:database.db#ignored?key=ignored"))
    }

    @Test
    fun sqliteUriFragmentDoesNotIntroduceJdbcProperties() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:file:database.db#ignored?busyTimeout=invalid&mode=memory")
        assertTrue(parsed.properties.isEmpty)
        assertFalse(parsed.isInMemoryDatabase)
        assertFalse(parsed.isReadOnly)
        assertEquals("jdbc:sqlite:file:database.db", parsed.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "mode=ro&mode=rw",
        "mode=rw&mode=ro",
        "mode=ro&mode=ro",
        "mode=memory&mode=memory",
        "mode=rw&mode=rwc",
        "mode=rwc&mode=rw",
        "mode=ro&m%6Fde=rw",
        "%6Dode=memory&mode=ro",
        "mode%00ignored=ro&mode=rw",
        "mode=ro&mode%00ignored=ro",
        "mode=ro&mode",
        "mode&mode=ro"
    ])
    fun duplicateDecodedUriModeParametersAreRejected(query: String) {
        val failure = assertFailsWith<SQLFeatureNotSupportedException> {
            ConnectionURL.parse("jdbc:sqlite:file:database.db?$query")
        }
        assertEquals("0A000", failure.sqlState)
        assertEquals("Duplicate SQLite URI mode parameters are not supported", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "mode=ro#ignored&mode=rw",
        "mode=ro&other=mode%3Drw%26mode%3Dro",
        "mode=ro&mode%3Dother=rw",
        "mode=ro&mo%2564e=rw",
        "mode=ro&Mode=rw"
    ])
    fun modeLikeContentOutsideParameterNamesDoesNotCountAsADuplicate(query: String) {
        assertTrue(ConnectionURL.parse("jdbc:sqlite:file:database.db?$query").isReadOnly)
    }

    @Test
    fun fragmentOnlyModeParametersAreIgnored() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:file:database.db#ignored?mode=ro&mode=rw")
        assertFalse(parsed.isReadOnly)
        assertFalse(parsed.isInMemoryDatabase)
    }

    @Test
    fun repeatedDriverPropertiesKeepTheExistingLastValueBehaviour() {
        val parsed = ConnectionURL.parse("jdbc:sqlite:database.db?poolSize=2&poolSize=4")
        assertEquals(4, parsed.getIntProperty("poolSize"))
    }

    @Test
    fun fileUriResourceLikeNamesRemainOrdinarySQLiteFileUris() {
        val uri = "file::resource:ordinary.db"
        val parsed = ConnectionURL.parse("jdbc:sqlite:$uri")
        assertEquals(uri, parsed.databasePath)
        assertFalse(parsed.isInMemoryDatabase)
    }

    @Test
    fun javaStaticEntryPoints() {
        val parsed = ConnectionURL::class.java.getMethod("parse", String::class.java)
            .invoke(null, "jdbc:sqlite:/test.db") as ConnectionURL
        assertEquals("/test.db", parsed.databasePath)
        assertTrue(
            ConnectionURL::class.java.getMethod("isValidUrl", String::class.java)
                .invoke(null, "jdbc:sqlite:/test.db") as Boolean
        )
    }

    @Test
    fun basicURL(): Unit = ConnectionURL.parse("jdbc:sqlite:/path/to/test.db").run {
        assertEquals("/path/to/test.db", databasePath)
        assertTrue(properties.isEmpty)
        assertFalse(isInMemoryDatabase)
    }

    @Test
    fun identifiesInMemoryDatabaseURLs() {
        assertTrue(ConnectionURL.parse("jdbc:sqlite::memory:").isInMemoryDatabase)
        assertTrue(ConnectionURL.parse("jdbc:sqlite:file::memory:?cache=shared").isInMemoryDatabase)
    }

    @Test
    fun urlWithProperties(): Unit = ConnectionURL.parse(
        "jdbc:sqlite:/path/to/test.db?encrypt=true&key=abc123&poolSize=5"
    ).run {
        assertEquals("/path/to/test.db", databasePath)
        assertEquals("true", getProperty("encrypt"))
        assertEquals("abc123", getProperty("key"))
        assertEquals("5", getProperty("poolSize"))
    }

    @Test
    fun booleanProperties(): Unit = ConnectionURL.parse("jdbc:sqlite:/test.db?encrypt=true&foreignKeys=false").run {
        assertTrue(getBooleanProperty("encrypt"))
        assertFalse(getBooleanProperty("foreignKeys"))
        assertFalse(getBooleanProperty("nonexistent"))
    }

    @Test
    fun booleanPropertiesRejectInvalidValues() {
        listOf("tru", "yes", "1", "").forEach { value ->
            val url = ConnectionURL.parse("jdbc:sqlite:/test.db?foreignKeys=$value")
            assertFailsWith<SQLException> {
                url.getBooleanProperty("foreignKeys", true)
            }
        }
    }

    @Test
    fun booleanPropertiesAreCaseInsensitive() {
        assertTrue(ConnectionURL.parse("jdbc:sqlite:/test.db?foreignKeys=TRUE").getBooleanProperty("foreignKeys"))
        assertFalse(ConnectionURL.parse("jdbc:sqlite:/test.db?foreignKeys=FALSE").getBooleanProperty("foreignKeys"))
    }

    @Test
    fun intProperties(): Unit = ConnectionURL.parse("jdbc:sqlite:/test.db?poolSize=10&busyTimeout=5000").run {
        assertEquals(10, getIntProperty("poolSize"))
        assertEquals(5_000, getIntProperty("busyTimeout"))
        assertEquals(0, getIntProperty("nonexistent"))
        assertEquals(42, getIntProperty("nonexistent", 42))
        assertEquals("fallback", getProperty("missing", "fallback"))
    }

    @Test
    fun invalidURL() {
        assertFailsWith<SQLException> {
            ConnectionURL.parse("invalid:url")
        }
        assertFailsWith<SQLException> {
            ConnectionURL.parse("jdbc:other:/test.db")
        }
    }

    @Test
    fun emptyPath() {
        assertFailsWith<SQLException> {
            ConnectionURL.parse("jdbc:sqlite:")
        }
    }

    @Test
    fun malformedUrlErrorDoesNotIncludeUrl() {
        val exception = assertFailsWith<SQLException> {
            ConnectionURL.parse("jdbc:sqlite:/test.db?key=supersecret%2")
        }
        assertFalse(exception.message.orEmpty().contains("supersecret"))
        assertEquals("Failed to parse JDBC URL", exception.message)
    }

    @Test
    fun urlValidation() {
        listOf(
            "jdbc:sqlite:/test.db",
            "jdbc:sqlite:/path/to/test.db?prop=value"
        ).forEach {
            assertTrue(ConnectionURL.isValidUrl(it))
        }
        listOf(
            "jdbc:other:/test.db",
            "invalid",
            null
        ).forEach {
            assertFalse(ConnectionURL.isValidUrl(it))
        }
    }

    @Test
    fun connectionToString(): Unit = ConnectionURL.parse(
        "jdbc:sqlite:/test.db?encrypt=true&poolSize=10"
    ).toString().run {
        assertTrue(startsWith("jdbc:sqlite:/test.db"))
        assertTrue(contains("encrypt=true"))
        assertTrue(contains("poolSize=10"))
    }

    @Test
    fun urlEncoding() {
        assertEquals("hello world", ConnectionURL.parse("jdbc:sqlite:/test.db?key=hello%20world").getProperty("key"))
    }

    @Test
    fun toStringRedactsKey(): Unit = ConnectionURL.parse(
        "jdbc:sqlite:/test.db?key=supersecret&poolSize=10"
    ).toString().run {
        assertFalse(contains("supersecret"))
        assertTrue(contains("key=***"))
        assertTrue(contains("poolSize=10"))
    }

    @Test
    fun toStringRedactsMisCasedKey(): Unit = ConnectionURL.parse(
        "jdbc:sqlite:/test.db?Key=supersecret&poolSize=10"
    ).toString().run {
        assertFalse(contains("supersecret"))
        assertTrue(contains("key=***"))
        assertTrue(contains("poolSize=10"))
    }

    @Test
    fun toStringRedactsCommonSecretProperties(): Unit = ConnectionURL.parse(
        "jdbc:sqlite:/test.db?password=first&api%5Fkey=second&accessToken=third&poolSize=10"
    ).toString().run {
        assertFalse(contains("first"))
        assertFalse(contains("second"))
        assertFalse(contains("third"))
        assertTrue(contains("password=***"))
        assertTrue(contains("api_key=***"))
        assertTrue(contains("accessToken=***"))
        assertTrue(contains("poolSize=10"))
    }

    @Test
    fun misCasedKeyIsNormalized() {
        listOf("Key", "KEY", "kEy").forEach { name ->
            val connectionURL = ConnectionURL.parse("jdbc:sqlite:/test.db?$name=supersecret")
            assertEquals("supersecret", connectionURL.getProperty("key"))
            assertEquals(setOf("key"), connectionURL.properties.stringPropertyNames())
        }
    }

    @Test
    fun encodedKeyIsNormalized() {
        listOf("%6Bey", "%4B%45%59", "%20Key%20", "+key+").forEach { name ->
            val connectionURL = ConnectionURL.parse("jdbc:sqlite:/test.db?$name=supersecret")
            assertEquals("supersecret", connectionURL.getProperty("key"))
            assertEquals(setOf("key"), connectionURL.properties.stringPropertyNames())
            assertTrue(ConnectionURL.containsEncryptionKey("jdbc:sqlite:/test.db?$name=supersecret"))
        }
    }
}
