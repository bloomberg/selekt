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

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

internal class MemoryDatabasePoolConfigurationTest {
    private val configuration = SQLiteJournalMode.WAL.databaseConfiguration.copy(maxConnectionPoolSize = 10)

    @Test
    fun `memory database uses one connection`() {
        assertEquals(1, configuration.toPoolConfiguration(":memory:").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file::memory:").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file:private?mode=memory").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file::memory:?cache=shared").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file::memory:?CACHE=SHARED").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file:shared?mode=memory&cache=shared").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file:shared?cache=shared&mode=memory").maxTotal)
        assertEquals(1, configuration.toPoolConfiguration("file:shared?mode=memory&CACHE=SHARED").maxTotal)
    }

    @Test
    fun `memory database retains its primary connection`() {
        assertEquals(true, ":memory:".isInMemoryDatabase())
        assertEquals(true, "file::memory:?cache=shared".isInMemoryDatabase())
        assertEquals(true, "file:shared?mode=memory&cache=shared".isInMemoryDatabase())
    }

    @Test
    fun `encoded memory URIs use one retained connection`() {
        listOf(
            "file:%3Amemory%3A",
            "file:%3amemory%3a?cache=private",
            "file:private?mode=mem%6fry",
            "file:private?m%6fde=memory",
            "file:private?%6Dode=%6Demory&cache=shared",
            "file:private?cache=shared&m%6Fde=mem%6Fry"
        ).forEach { path ->
            assertEquals(true, path.isInMemoryDatabase(), path)
            assertEquals(1, configuration.toPoolConfiguration(path).maxTotal, path)
        }
    }

    @Test
    fun `URI fragments are not path or mode content`() {
        assertEquals(true, "file::memory:#ignored".isInMemoryDatabase())
        assertEquals(true, "file:private?mode=memory#ignored".isInMemoryDatabase())
        assertEquals(false, "file:disk#ignored?mode=memory".isInMemoryDatabase())
        assertEquals(false, "file:disk?mode=rwc#ignored&mode=memory".isInMemoryDatabase())
    }

    @Test
    fun `URI decoding preserves literal plus and decodes only once`() {
        listOf(
            "file:private?m+ode=memory",
            "file:private?mode=mem+ory",
            "file:private?mode=memory+",
            "file:private?mode=memory%2B",
            "file:%253Amemory%253A",
            "file:private?mode=mem%256Fry",
            "file:private?mode=mem%6Gry",
            "file:private?mode=memory%",
            "file:private?mode=memory%0",
            "file:private?mode=mem%６Fry",
            "file::mem%６Fry:"
        ).forEach { path ->
            assertEquals(false, path.isInMemoryDatabase(), path)
            assertEquals(configuration.maxConnectionPoolSize, configuration.toPoolConfiguration(path).maxTotal, path)
        }
    }

    @Test
    fun `URI escaped delimiters remain part of their component`() {
        assertEquals(false, "file:disk%3Fmode=memory".isInMemoryDatabase())
        assertEquals(false, "file:disk?other=1%26mode=memory".isInMemoryDatabase())
        assertEquals(false, "file:disk?mode%3Dmemory".isInMemoryDatabase())
        assertEquals(false, "file:disk?mode=memory%23ignored".isInMemoryDatabase())
    }

    @Test
    fun `URI escaped NUL truncates each component as SQLite does`() {
        assertEquals(true, "file:%3Amemory%3A%00ignored".isInMemoryDatabase())
        assertEquals(true, "file:private?mode=memory%00ignored".isInMemoryDatabase())
        assertEquals(true, "file:private?mode%00ignored=memory".isInMemoryDatabase())
        assertEquals(false, "file:disk%00?mode=rwc".isInMemoryDatabase())
        assertEquals(false, "file:disk?other=%00&mode=rwc".isInMemoryDatabase())
    }

    @Test
    fun `last decoded mode parameter determines the pool policy`() {
        assertEquals(true, "file:private?mode=rwc&m%6fde=memory".isInMemoryDatabase())
        assertEquals(false, "file:disk?mode=memory&m%6fde=rwc".isInMemoryDatabase())
    }

    @Test
    fun `file database retains configured pool size`() {
        assertEquals(10, configuration.toPoolConfiguration("database.sqlite").maxTotal)
        assertEquals(10, configuration.toPoolConfiguration("file:database.sqlite").maxTotal)
        assertEquals(10, configuration.toPoolConfiguration("file:database.sqlite?cache=shared").maxTotal)
        assertEquals(false, "database.sqlite".isInMemoryDatabase())
    }
}
