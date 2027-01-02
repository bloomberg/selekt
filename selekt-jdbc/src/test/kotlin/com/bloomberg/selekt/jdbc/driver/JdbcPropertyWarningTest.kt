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

import java.io.File
import java.sql.SQLWarning
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class JdbcPropertyWarningTest {
    @TempDir
    lateinit var temporaryDirectory: File

    @Test
    fun unknownPropertyBagsWarnWithoutValues() {
        val names = listOf("journal_mode", "busy_timeout", "foreign_keys", "open_mode", "synchronous", "unknownOption")
        val properties = Properties().apply { names.forEach { setProperty(it, "private-value") } }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", properties)).use { connection ->
            val messages = connection.warnings.messages()
            assertEquals(names.size, messages.size)
            names.forEach { name -> assertTrue(messages.any { it.contains("'$name'") }, name) }
            assertFalse(messages.any { it.contains("private-value") })
        }
    }

    @Test
    fun inheritedUnknownPropertiesWarn() {
        val defaults = Properties().apply { setProperty("unknownInherited", "private-value") }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties(defaults))).use { connection ->
            assertTrue(connection.warnings.messages().single().contains("unknownInherited"))
        }
    }

    @Test
    fun repeatedUrlAndPropertyNamesWarnOnce() {
        val properties = Properties().apply { setProperty("foreign_keys", "false") }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:?foreign_keys=false", properties)).use { connection ->
            assertEquals(1, connection.warnings.messages().size)
        }
    }

    @Test
    fun uriOptionNamesInPropertiesStillWarn() {
        val path = File(temporaryDirectory, "options.db").toURI().toASCIIString()
        val properties = Properties().apply { setProperty("mode", "ro") }
        assertNotNull(SelektDriver().connect("jdbc:sqlite:$path?mode=rwc", properties)).use { connection ->
            assertTrue(connection.warnings.messages().single().contains("'mode'"))
        }
    }

    @Test
    fun supportedPropertiesDoNotWarnOrChangeForeignKeyDefault() {
        val properties = Properties().apply {
            setProperty("busyTimeout", "100")
            setProperty("mmapSizeBytes", "0")
        }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", properties)).use { connection ->
            assertNull(connection.warnings)
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA foreign_keys").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
    }

    @Test
    fun supportedNamesMatchDriverPropertyInfo() {
        assertEquals(
            SelektDriver().getPropertyInfo("jdbc:sqlite::memory:", Properties()).map { it.name }.toSet(),
            SUPPORTED_JDBC_PROPERTIES
        )
    }

    @Test
    fun nonStringEntriesDoNotHideUnknownStringNames() {
        val properties = Properties().apply {
            put(17, "private-value")
            put("unknownObject", Any())
            setProperty("busyTimeout", "100")
        }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", properties)).use { connection ->
            assertTrue(connection.warnings.messages().single().contains("'unknownObject'"))
        }
    }

    @Test
    fun inheritedNamesAndOverridesProduceSortedUniqueWarnings() {
        val defaults = Properties().apply {
            setProperty("zUnknown", "private-default")
            setProperty("aUnknown", "private-default")
        }
        val properties = Properties(defaults).apply { setProperty("zUnknown", "private-override") }
        assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:?zUnknown=private-url", properties)).use { connection ->
            val messages = connection.warnings.messages()
            assertEquals(2, messages.size)
            assertTrue(messages[0].contains("'aUnknown'"))
            assertTrue(messages[1].contains("'zUnknown'"))
            assertFalse(messages.any { it.contains("private-") })
        }
    }

    @Test
    fun dataSourceRecognisesUriOptionsWithoutWarning() {
        val path = File(temporaryDirectory, "uri.db").toURI().toASCIIString()
        SelektDataSource().use { dataSource ->
            dataSource.databasePath = "$path?mode=rwc&cache=private"
            dataSource.connection.use { connection -> assertNull(connection.warnings) }
        }
    }

    private fun SQLWarning?.messages(): List<String> = buildList {
        var warning = this@messages
        while (warning != null) {
            add(warning.message.orEmpty())
            warning = warning.nextWarning
        }
    }
}
