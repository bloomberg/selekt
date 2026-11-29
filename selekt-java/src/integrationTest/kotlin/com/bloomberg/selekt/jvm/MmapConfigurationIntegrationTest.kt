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

package com.bloomberg.selekt.jvm

import com.bloomberg.selekt.CloseableSQLExecutor
import com.bloomberg.selekt.CommonThreadLocalRandom
import com.bloomberg.selekt.SQLConnectionFactory
import com.bloomberg.selekt.SQLiteJournalMode
import com.bloomberg.selekt.pools.IObjectFactory
import com.bloomberg.selekt.pools.Priority
import com.bloomberg.selekt.pools.createObjectPool
import com.bloomberg.selekt.toPoolConfiguration
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

internal class MmapConfigurationIntegrationTest {
    @TempDir
    lateinit var directory: Path

    private companion object {
        const val GIB_BYTES = 1_024L * 1_024L * 1_024L
        const val EIGHT_GIB = 8L * GIB_BYTES
        const val FIFTY_GIB = 50L * GIB_BYTES
    }

    @Test
    fun mmapCanBeDisabledAcrossPoolEviction() = verifyAcrossPoolEviction(0L)

    @Test
    fun eightGiBMmapSurvivesPoolEviction() = verifyAcrossPoolEviction(EIGHT_GIB)

    @Test
    fun fiftyGiBMmapSurvivesPoolEviction() = verifyAcrossPoolEviction(FIFTY_GIB)

    private fun verifyAcrossPoolEviction(size: Long) {
        val path = directory.resolve("mmap.db").toString()
        val configuration = SQLiteJournalMode.WAL.databaseConfiguration.copy(
            maxConnectionPoolSize = 4,
            timeBetweenEvictionRunsMillis = -1L,
            mmapSizeBytes = size
        )
        val factory = SQLConnectionFactory(path, SQLite, configuration, CommonThreadLocalRandom, null)
        val closed = CountDownLatch(4)
        val executor = ScheduledThreadPoolExecutor(2)
        val pool = createObjectPool(
            trackEvictions(factory, closed), executor, configuration.toPoolConfiguration(path),
            primaryBorrowWaitTimeoutMillis = 5_000L
        )
        try {
            val writer = pool.borrowPrimaryObject()
            writer.onBorrowed()
            writer.execute("PRAGMA journal_mode=WAL")
            writer.execute("CREATE TABLE items (value INTEGER)")
            writer.execute("INSERT INTO items VALUES (42)")
            val original = listOf(writer) + List(3) { pool.borrowSecondaryObject().apply { onBorrowed() } }
            try {
                verifyConnections(original, size)
            } finally {
                original.forEach {
                    it.onReturned()
                    pool.returnObject(it)
                }
            }

            pool.clear(Priority.HIGH)
            assertTrue(closed.await(5, TimeUnit.SECONDS), "All original physical connections must finish closing")

            val replacements = listOf(pool.borrowPrimaryObject()) + List(3) { pool.borrowSecondaryObject() }
            try {
                replacements.forEach { it.onBorrowed() }
                verifyReplaced(original, replacements)
                verifyConnections(replacements, size)
            } finally {
                replacements.forEach {
                    it.onReturned()
                    pool.returnObject(it)
                }
            }
        } finally {
            pool.close()
            factory.close()
            executor.shutdownNow()
        }
    }

    private fun trackEvictions(factory: SQLConnectionFactory, closed: CountDownLatch) =
        object : IObjectFactory<CloseableSQLExecutor> by factory {
            override fun destroyObject(obj: CloseableSQLExecutor) {
                factory.destroyObject(obj)
                closed.countDown()
            }
        }

    private fun verifyReplaced(original: List<CloseableSQLExecutor>, replacements: List<CloseableSQLExecutor>) {
        replacements.forEach { replacement -> original.forEach { assertNotSame(it, replacement) } }
    }

    private fun verifyConnections(connections: List<CloseableSQLExecutor>, size: Long) {
        connections.forEachIndexed { index, connection ->
            assertEquals(index == 0, connection.isPrimary, "Connection $index must use its expected pool tier")
            assertEquals(index != 0, connection.isReadOnly, "Connection $index must retain its writer/reader role")
            assertEquals(size.coerceAtMost(nativeMmapLimit(connection)), connection.executeForLong("PRAGMA mmap_size"))
            assertEquals(42L, connection.executeForLong("SELECT value FROM items"))
        }
    }

    private fun nativeMmapLimit(connection: CloseableSQLExecutor): Long {
        val option = checkNotNull(connection.executeForString(
            "SELECT compile_options FROM pragma_compile_options WHERE compile_options GLOB 'MAX_MMAP_SIZE=*'"
        )) { "SQLite must report its compiled mmap limit" }
        val literal = option.substringAfter('=').trimEnd('u', 'U', 'l', 'L')
        return if (literal.startsWith("0x", ignoreCase = true)) literal.substring(2).toLong(16) else literal.toLong()
    }
}
