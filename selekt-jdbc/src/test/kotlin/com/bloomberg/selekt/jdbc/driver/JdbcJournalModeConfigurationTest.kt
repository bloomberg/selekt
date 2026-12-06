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
import kotlin.test.assertNotSame
import kotlin.test.assertSame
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
    fun dataSourceAppliesJournalModeOnReuseAndPoolRecreation(mode: String) {
        val cache = SharedDatabaseCache()
        withDataSource(cache) { source ->
            source.databasePath = directory.resolve("source.db").toString()
            source.journalMode = mode
            val first = source.connection.use { connection ->
                assertEquals(mode.lowercase(), connection.journalMode())
                connection.sharedDatabase()
            }
            source.connection.use { connection ->
                assertSame(first, connection.sharedDatabase())
                assertEquals(mode.lowercase(), connection.journalMode())
            }
            cache.clear()
            assertFalse(first.isOpen())
            source.connection.use { connection ->
                assertNotSame(first, connection.sharedDatabase())
                assertEquals(mode.lowercase(), connection.journalMode())
            }
        }
    }

    @Test
    fun bothEntryPointsDefaultToWal() {
        assertNotNull(SelektDriver().connect(
            "jdbc:sqlite:${directory.resolve("driver-default.db")}", Properties()
        )).use { assertEquals("wal", it.journalMode()) }
        withDataSource { source ->
            source.databasePath = directory.resolve("source-default.db").toString()
            source.connection.use { assertEquals("wal", it.journalMode()) }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["WAL", "DELETE", "TRUNCATE", "PERSIST", "MEMORY", "OFF"])
    fun memoryDatabasesUseMemoryOrOff(mode: String) {
        val expected = if (mode == "OFF") "off" else "memory"
        withDataSource { source ->
            source.databasePath = "file:%3Amemory%3A"
            source.journalMode = mode
            source.connection.use { assertEquals(expected, it.journalMode()) }
        }
        assertNotNull(SelektDriver().connect(
            "jdbc:sqlite::memory:?journalMode=$mode", Properties()
        )).use { assertEquals(expected, it.journalMode()) }
    }

    @Test
    fun driverCacheSeparatesJournalModesForTheSamePath() {
        val driver = SelektDriver()
        val url = "jdbc:sqlite:${directory.resolve("driver-modes.db")}"
        verifyDistinctModes { mode ->
            assertNotNull(driver.connect(url, Properties().apply { setProperty("journalMode", mode) }))
        }
    }

    @Test
    fun dataSourceCacheSeparatesJournalModesForTheSamePath() = withDataSource { source ->
        source.databasePath = directory.resolve("source-modes.db").toString()
        verifyDistinctModes { mode ->
            source.journalMode = mode
            source.connection
        }
    }

    private fun verifyDistinctModes(open: (String) -> Connection) {
        open("MEMORY").use { memory ->
            open("OFF").use { off ->
                assertNotSame(memory.sharedDatabase(), off.sharedDatabase())
                assertEquals("memory", memory.journalMode())
                assertEquals("off", off.journalMode())
                open("MEMORY").use { again ->
                    assertSame(memory.sharedDatabase(), again.sharedDatabase())
                    assertEquals("memory", again.journalMode())
                }
            }
        }
    }

    private fun withDataSource(
        cache: SharedDatabaseCache = SharedDatabaseCache(),
        block: (SelektDataSource) -> Unit
    ) {
        val source = SelektDataSource(cache)
        try {
            block(source)
        } finally {
            source.close()
        }
    }

    private fun Connection.sharedDatabase(): SharedDatabase = javaClass
        .getDeclaredField("sharedDatabase")
        .apply { isAccessible = true }
        .get(this) as SharedDatabase

    private fun Connection.journalMode(): String = createStatement().use { statement ->
        statement.executeQuery("PRAGMA journal_mode").use { result ->
            assertTrue(result.next())
            result.getString(1)
        }
    }
}
