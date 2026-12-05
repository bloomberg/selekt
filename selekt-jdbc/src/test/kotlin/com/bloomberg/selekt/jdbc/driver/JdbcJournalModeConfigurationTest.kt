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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcJournalModeConfigurationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(strings = ["WAL", "DELETE", "TRUNCATE", "PERSIST", "MEMORY", "OFF"])
    fun driverAppliesJournalModeFromUrlAndProperties(mode: String) {
        val driver = SelektDriver()
        val url = "jdbc:sqlite:${directory.resolve("driver.db")}"
        assertNotNull(driver.connect("$url?journalMode=${mode.lowercase()}", Properties())).use {
            assertEquals(mode.lowercase(), it.journalMode())
        }
        val properties = Properties().apply { setProperty("journalMode", mode) }
        assertNotNull(driver.connect(url, properties)).use {
            assertEquals(mode.lowercase(), it.journalMode())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["WAL", "DELETE", "TRUNCATE", "PERSIST", "MEMORY", "OFF"])
    fun dataSourceAppliesJournalModeOnOpenAndReopen(mode: String) {
        repeat(2) {
            SelektDataSource().use { source ->
                source.databasePath = directory.resolve("source.db").toString()
                source.journalMode = mode
                source.connection.use { connection ->
                    assertEquals(mode.lowercase(), connection.journalMode())
                }
            }
        }
    }

    @Test
    fun bothEntryPointsDefaultToWal() {
        assertNotNull(SelektDriver().connect(
            "jdbc:sqlite:${directory.resolve("driver-default.db")}", Properties()
        )).use { assertEquals("wal", it.journalMode()) }
        SelektDataSource().use { source ->
            source.databasePath = directory.resolve("source-default.db").toString()
            source.connection.use { assertEquals("wal", it.journalMode()) }
        }
    }

    @Test
    fun sqliteKeepsInMemoryDatabasesInMemoryMode() = SelektDataSource().use { source ->
        source.databasePath = ":memory:"
        source.connection.use { assertEquals("memory", it.journalMode()) }
    }

    private fun Connection.journalMode(): String = createStatement().use { statement ->
        statement.executeQuery("PRAGMA journal_mode").use { result ->
            assertTrue(result.next())
            result.getString(1)
        }
    }
}
