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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class JdbcMmapConfigurationTest {
    @TempDir
    lateinit var directory: Path

    private companion object {
        const val GIB_BYTES = 1_024L * 1_024L * 1_024L
        const val EIGHT_GIB = 8L * GIB_BYTES
        const val FIFTY_GIB = 50L * GIB_BYTES
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, EIGHT_GIB, FIFTY_GIB])
    fun driverUrlAndPropertiesSupportLongSizes(size: Long) {
        val driver = SelektDriver()
        val url = "jdbc:sqlite:${directory.resolve("driver.db")}"
        assertNotNull(driver.connect("$url?mmapSizeBytes=$size", Properties())).use {
            assertEquals(size.coerceAtMost(it.nativeMmapLimit()), it.mmapSize())
        }
        val properties = Properties().apply { setProperty("mmapSizeBytes", size.toString()) }
        assertNotNull(driver.connect("$url?mmapSizeBytes=1", properties)).use {
            assertEquals(size.coerceAtMost(it.nativeMmapLimit()), it.mmapSize())
        }
    }

    @Test
    fun nativeMmapLimitCapsOversizedRequests() {
        val url = "jdbc:sqlite:${directory.resolve("capped.db")}"
        val driver = SelektDriver()
        assertNotNull(driver.connect("$url?mmapSizeBytes=${Long.MAX_VALUE}", Properties())).use {
            assertEquals(it.nativeMmapLimit(), it.mmapSize())
        }
        val properties = Properties().apply { setProperty("mmapSizeBytes", Long.MAX_VALUE.toString()) }
        assertNotNull(driver.connect(url, properties)).use {
            assertEquals(it.nativeMmapLimit(), it.mmapSize())
        }
        val source = SelektDataSource().apply {
            databasePath = directory.resolve("capped-source.db").toString()
            mmapSizeBytes = Long.MAX_VALUE
        }
        try {
            assertEquals(Long.MAX_VALUE, source.mmapSizeBytes)
            source.connection.use { assertEquals(it.nativeMmapLimit(), it.mmapSize()) }
        } finally {
            source.close()
        }
    }

    @Test
    fun driverMmapSizesPartitionTheDatabaseCache() {
        val driver = SelektDriver()
        val url = "jdbc:sqlite:${directory.resolve("driver-cache.db")}"
        verifyIndependentPools { size ->
            val properties = Properties().apply {
                setProperty("poolSize", "1")
                setProperty("journalMode", "MEMORY")
                size?.let { setProperty("mmapSizeBytes", it.toString()) }
            }
            assertNotNull(driver.connect(url, properties))
        }
    }

    @Test
    fun dataSourceMmapSizesPartitionTheDatabaseCache() {
        val source = SelektDataSource().apply {
            databasePath = directory.resolve("source-cache.db").toString()
            maxPoolSize = 1
            journalMode = "MEMORY"
        }
        try {
            assertNull(source.mmapSizeBytes)
            assertFailsWith<IllegalArgumentException> { source.mmapSizeBytes = -1L }
            verifyIndependentPools { size ->
                source.mmapSizeBytes = size
                source.connection
            }
            assertEquals(4, source.cachedDatabaseCount)
        } finally {
            source.close()
        }
    }

    @Test
    fun concurrentDataSourceChangeKeepsCacheIdentityAndConfigurationConsistent() {
        val cache = spy(SharedDatabaseCache())
        val snapshotTaken = CountDownLatch(1)
        val resumeCreation = CountDownLatch(1)
        pauseFirstAcquisition(cache, snapshotTaken, resumeCreation)
        val source = SelektDataSource(cache).apply {
            databasePath = directory.resolve("concurrent-source.db").toString()
            maxPoolSize = 1
            journalMode = "MEMORY"
            mmapSizeBytes = EIGHT_GIB
        }
        val executor = Executors.newSingleThreadExecutor()
        val pending = executor.submit {
            source.connection.use { original ->
                original.createPoolMarker(1)
                original.verifyPoolMarker(1, EIGHT_GIB)
            }
        }
        try {
            assertTrue(snapshotTaken.await(5, TimeUnit.SECONDS), "Connection request must reach cache acquisition")
            source.mmapSizeBytes = FIFTY_GIB
            source.connection.use { updated ->
                updated.createPoolMarker(2)
                resumeCreation.countDown()
                pending.get(5, TimeUnit.SECONDS)
                updated.verifyPoolMarker(2, FIFTY_GIB)
            }
            source.mmapSizeBytes = EIGHT_GIB
            source.connection.use { it.verifyPoolMarker(1, EIGHT_GIB) }
            source.mmapSizeBytes = FIFTY_GIB
            source.connection.use { it.verifyPoolMarker(2, FIFTY_GIB) }
            assertEquals(2, source.cachedDatabaseCount)
        } finally {
            resumeCreation.countDown()
            executor.shutdownNow()
            source.close()
        }
    }

    private fun pauseFirstAcquisition(
        cache: SharedDatabaseCache,
        snapshotTaken: CountDownLatch,
        resumeCreation: CountDownLatch
    ) {
        val first = AtomicBoolean(true)
        doAnswer { invocation ->
            if (first.compareAndSet(true, false)) {
                // acquire receives the key and creation callback after the request has captured its properties.
                snapshotTaken.countDown()
                check(resumeCreation.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume database creation" }
            }
            invocation.callRealMethod()
        }.whenever(cache).acquire(any(), any(), any())
    }

    private fun verifyIndependentPools(connect: (Long?) -> Connection) {
        // MEMORY disables idle physical-connection eviction; one physical connection per configuration makes
        // TEMP tables stable markers for the pool. Keep all four configurations open throughout the checks.
        val connections = linkedMapOf<Long?, Connection>()
        try {
            listOf(null, 0L, EIGHT_GIB, FIFTY_GIB).forEachIndexed { index, size ->
                val connection = connect(size)
                connections[size] = connection
                connection.createPoolMarker(index)
            }
            val defaultSize = connections.getValue(null).mmapSize()
            connections.entries.forEachIndexed { index, (size, original) ->
                original.verifyPoolMarker(index, size ?: defaultSize)
                // TEMP state retains the primary for this logical connection's lifetime.
                original.close()
                repeat(2) { connect(size).use { it.verifyPoolMarker(index, size ?: defaultSize) } }
            }
        } finally {
            connections.values.forEach(Connection::close)
        }
    }

    private fun Connection.createPoolMarker(marker: Int) {
        createStatement().use {
            it.executeUpdate("CREATE TEMP TABLE mmap_pool_marker (value INTEGER)")
            it.executeUpdate("INSERT INTO temp.mmap_pool_marker VALUES ($marker)")
        }
    }

    private fun Connection.verifyPoolMarker(marker: Int, expectedSize: Long) {
        assertEquals(expectedSize.coerceAtMost(nativeMmapLimit()), mmapSize())
        createStatement().use { statement ->
            statement.executeQuery("SELECT value FROM temp.mmap_pool_marker").use {
                assertTrue(it.next())
                assertEquals(marker, it.getInt(1))
                assertFalse(it.next())
            }
        }
    }

    @Test
    fun invalidDriverMmapSizesAreRejectedBeforeDatabaseOpen() {
        val driver = SelektDriver()
        listOf("-1", "invalid", "9223372036854775808", "").forEachIndexed { index, value ->
            val file = directory.resolve("invalid-$index.db").toFile()
            val url = "jdbc:sqlite:$file"
            assertFailsWith<SQLException> { driver.connect("$url?mmapSizeBytes=$value", Properties()) }
            assertFailsWith<SQLException> {
                driver.connect(url, Properties().apply { setProperty("mmapSizeBytes", value) })
            }
            assertFalse(file.exists())
        }
    }

    @Test
    fun driverAdvertisesOptionalLongMmapProperty() {
        val driver = SelektDriver()
        val url = "jdbc:sqlite:${directory.resolve("property.db")}"
        driver.getPropertyInfo(url, Properties()).single { it.name == "mmapSizeBytes" }.let {
            assertNull(it.value)
            assertFalse(it.required)
        }
        val properties = Properties().apply { setProperty("mmapSizeBytes", FIFTY_GIB.toString()) }
        assertEquals(FIFTY_GIB.toString(), driver.getPropertyInfo(url, properties).single {
            it.name == "mmapSizeBytes"
        }.value)
    }

    @Test
    fun mmapRequestPreservesEncryptedDatabaseRoundTrip() {
        val file = directory.resolve("encrypted.db").toFile()
        repeat(2) { attempt ->
            val source = SelektDataSource().apply {
                databasePath = file.path
                mmapSizeBytes = FIFTY_GIB
                setEncryption(EncryptionKeySource.Literal("mmap-regression-key".padEnd(32, '!').toCharArray()))
            }
            try {
                source.connection.use { it.verifySecret(create = attempt == 0) }
            } finally {
                source.close()
            }
        }
        assertFalse(file.inputStream().use { it.readNBytes(16) }.contentEquals("SQLite format 3\u0000".toByteArray()))
        val unkeyed = SelektDataSource().apply {
            databasePath = file.path
            mmapSizeBytes = FIFTY_GIB
        }
        try {
            assertFailsWith<SQLException> {
                unkeyed.connection.use { connection ->
                    connection.createStatement().use { it.executeQuery("SELECT value FROM secret").close() }
                }
            }
        } finally {
            unkeyed.close()
        }
    }

    private fun Connection.verifySecret(create: Boolean) {
        createStatement().use { statement ->
            if (create) {
                statement.executeUpdate("CREATE TABLE secret (value INTEGER)")
                statement.executeUpdate("INSERT INTO secret VALUES (42)")
            }
            statement.executeQuery("SELECT value FROM secret").use {
                assertTrue(it.next())
                assertEquals(42, it.getInt(1))
            }
        }
    }

    private fun Connection.nativeMmapLimit(): Long = createStatement().use { statement ->
        statement.executeQuery(
            "SELECT compile_options FROM pragma_compile_options WHERE compile_options GLOB 'MAX_MMAP_SIZE=*'"
        ).use {
            assertTrue(it.next(), "SQLite must report its compiled mmap limit")
            val literal = it.getString(1).substringAfter('=').trimEnd('u', 'U', 'l', 'L')
            if (literal.startsWith("0x", ignoreCase = true)) literal.substring(2).toLong(16) else literal.toLong()
        }
    }

    private fun Connection.mmapSize(): Long = createStatement().use { statement ->
        statement.executeQuery("PRAGMA mmap_size").use {
            assertTrue(it.next())
            it.getLong(1)
        }
    }
}
