/*
 * Copyright 2020 Bloomberg Finance L.P.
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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val databaseConfiguration = DatabaseConfiguration(
    evictionDelayMillis = 5_000L,
    maxConnectionPoolSize = 1,
    maxSqlCacheSize = 5,
    timeBetweenEvictionRunsMillis = 5_000L
)

private const val DB = 1L

internal class SQLConnectionFactoryTest {
    @Test
    fun readWriteUriSecondaryUsesReadOnlyModeAndPreservesOtherUriContent() {
        listOf(
            "mode=rw" to "mode=ro",
            "mode=rwc" to "mode=ro",
            "m%6Fde=rwc%00ignored" to "m%6Fde=ro"
        ).forEach { (mode, readOnlyMode) ->
            val sqlite = mockSqliteForFactory()
            val path = "file:readwrite.db?other=%3F%26%3D&$mode#ignored?mode=memory"
            val readerPath = "file:readwrite.db?other=%3F%26%3D&$readOnlyMode#ignored?mode=memory"
            val factory = SQLConnectionFactory(path, sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
            factory.makePrimaryObject().use { primary ->
                assertTrue(primary.isPrimary)
                assertFalse(primary.isReadOnly)
            }
            factory.makeObject().use { secondary ->
                assertFalse(secondary.isPrimary)
                assertTrue(secondary.isReadOnly)
            }
            verify(sqlite).openV2(eq(path), eq(SQL_OPEN_READWRITE or SQL_OPEN_CREATE), any<LongArray>())
            verify(sqlite).openV2(eq(readerPath), eq(SQL_OPEN_READONLY), any<LongArray>())
        }
    }

    @Test
    fun readOnlyPrimaryAndSecondaryKeepTheirDistinctPoolRoles() {
        val sqlite = mockSqliteForFactory()
        val path = "file:readonly.db?mode=ro"
        val factory = SQLConnectionFactory(path, sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use { primary ->
            assertTrue(primary.isPrimary)
            assertTrue(primary.isReadOnly)
        }
        factory.makeObject().use { secondary ->
            assertFalse(secondary.isPrimary)
            assertTrue(secondary.isReadOnly)
        }
        verify(sqlite, times(2)).openV2(eq(path), eq(SQL_OPEN_READONLY), any<LongArray>())
    }

    @Test
    fun closeReleasesKeyOnce() {
        val sqlite = mock<IExternalSQLite>()
        val key = DatabaseKey(sqlite, 1L, DatabaseKey.AES_256_LENGTH_BYTES)
        val factory = SQLConnectionFactory("", mock(), mock(), mock(), key)
        factory.close()
        factory.close()
        verify(sqlite, times(1)).freeSecret(1L, DatabaseKey.AES_256_LENGTH_BYTES)
    }

    @Test
    fun closeThenMakePrimaryThrows() {
        SQLConnectionFactory("", mock(), mock(), mock(), mock()).apply {
            close()
            assertFailsWith<IllegalStateException> {
                makePrimaryObject()
            }
        }
    }

    @Test
    fun closeThenMakeThrows() {
        SQLConnectionFactory("", mock(), mock(), mock(), mock()).apply {
            close()
            assertFailsWith<IllegalStateException> {
                makeObject()
            }
        }
    }

    @Test
    fun interruptWithNoConnections() {
        SQLConnectionFactory("", mock(), mock(), mock(), null).interrupt()
    }

    @Test
    fun interruptCallsInterruptOnAllConnections() {
        val sqlite = mockSqliteForFactory()
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            factory.interrupt()
            verify(sqlite, times(1)).interrupt(eq(DB))
        }
    }

    @Test
    fun interruptDoesNotCallDestroyedConnections() {
        val sqlite = mockSqliteForFactory()
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        val connection = factory.makePrimaryObject()
        factory.destroyObject(connection)
        factory.interrupt()
        verify(sqlite, times(0)).interrupt(any<Long>())
    }

    @Test
    fun isInterruptedWithNoConnections() {
        assertFalse(SQLConnectionFactory("", mock(), mock(), mock(), null).isInterrupted)
    }

    @Test
    fun isInterruptedReturnsTrueWhenConnectionIsInterrupted() {
        val sqlite = mockSqliteForFactory()
        whenever(sqlite.isInterrupted(any<Long>())) doReturn true
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            assertTrue(factory.isInterrupted)
        }
    }

    @Test
    fun isInterruptedReturnsFalseWhenConnectionIsNotInterrupted() {
        val sqlite = mockSqliteForFactory()
        whenever(sqlite.isInterrupted(any<Long>())) doReturn false
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            assertFalse(factory.isInterrupted)
        }
    }

    @Test
    fun setProgressHandlerWithNoConnections() {
        SQLConnectionFactory("", mock(), mock(), mock(), null).setProgressHandler(100, SQLProgressHandler { 0 })
    }

    @Test
    fun setProgressHandlerCallsAllConnections() {
        val sqlite = mockSqliteForFactory()
        val handler = SQLProgressHandler { 0 }
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            factory.setProgressHandler(100, handler)
            verify(sqlite, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun clearProgressHandlerCallsAllConnections() {
        val sqlite = mockSqliteForFactory()
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            factory.setProgressHandler(0, null)
            verify(sqlite, times(1)).progressHandler(eq(DB), eq(0), isNull<SQLProgressHandler>())
        }
    }

    @Test
    fun setProgressHandlerDoesNotCallDestroyedConnections() {
        val sqlite = mockSqliteForFactory()
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        val connection = factory.makePrimaryObject()
        factory.destroyObject(connection)
        factory.setProgressHandler(100, SQLProgressHandler { 0 })
        verify(sqlite, times(0)).progressHandler(any<Long>(), any<Int>(), any<SQLProgressHandler>())
    }

    @Test
    fun setProgressHandlerSkipsCheckedOutConnection() {
        val sqlite = mockSqliteForFactory()
        val handler = SQLProgressHandler { 0 }
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.makePrimaryObject().use {
            it.onBorrowed()
            factory.setProgressHandler(100, handler)
            verify(sqlite, times(0)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun connectionCreatedAfterSetProgressHandlerAppliesCurrentSetting() {
        val sqlite = mockSqliteForFactory()
        val handler = SQLProgressHandler { 0 }
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.setProgressHandler(100, handler)
        factory.makePrimaryObject().use {
            verify(sqlite, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun progressHandlerUpdateDuringConnectionCreationIsReconciled() {
        val sqlite = mockSqliteForFactory()
        val nextDatabaseHandle = AtomicLong(DB)
        whenever(sqlite.openV2(any<String>(), any<Int>(), any<LongArray>())).doAnswer {
            (it.arguments[2] as LongArray)[0] = nextDatabaseHandle.getAndIncrement()
            0
        }
        val initialHandler = SQLProgressHandler { 0 }
        val latestHandler = SQLProgressHandler { 0 }
        val constructorReadInitialSetting = CountDownLatch(1)
        val releaseConstructor = CountDownLatch(1)
        val updateReachedExistingConnection = CountDownLatch(1)
        whenever(sqlite.progressHandler(eq(2L), eq(50), eq(initialHandler))).doAnswer {
            constructorReadInitialSetting.countDown()
            check(releaseConstructor.await(5, TimeUnit.SECONDS))
        }
        whenever(sqlite.progressHandler(eq(DB), eq(100), eq(latestHandler))).doAnswer {
            updateReachedExistingConnection.countDown()
        }

        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        factory.setProgressHandler(50, initialHandler)
        val existingConnection = factory.makePrimaryObject()
        val executor = Executors.newFixedThreadPool(2)
        val createdConnection = executor.submit<CloseableSQLExecutor> { factory.makeObject() }
        try {
            assertTrue(constructorReadInitialSetting.await(5, TimeUnit.SECONDS))
            val update = executor.submit { factory.setProgressHandler(100, latestHandler) }
            assertTrue(updateReachedExistingConnection.await(5, TimeUnit.SECONDS))
            update.get(5, TimeUnit.SECONDS)
            releaseConstructor.countDown()

            createdConnection.get(5, TimeUnit.SECONDS).use {
                verify(sqlite, times(1)).progressHandler(eq(2L), eq(100), eq(latestHandler))
            }
        } finally {
            releaseConstructor.countDown()
            existingConnection.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun connectionSkippedWhileBusyPicksUpLatestSettingOnReturn() {
        val sqlite = mockSqliteForFactory()
        val handler = SQLProgressHandler { 0 }
        val factory = SQLConnectionFactory("file::memory:", sqlite, databaseConfiguration, CommonThreadLocalRandom, null)
        val connection = factory.makePrimaryObject()
        connection.use {
            it.onBorrowed()
            factory.setProgressHandler(100, handler)
            verify(sqlite, times(0)).progressHandler(eq(DB), eq(100), eq(handler))
            it.onReturned()
            verify(sqlite, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    private fun mockSqliteForFactory(): SQLite = mock<SQLite>().apply {
        whenever(newDatabaseHandle(any<Long>())) doAnswer { DatabaseHandle(it.getArgument(0)) }
        whenever(openV2(any<String>(), any<Int>(), any<LongArray>())).doAnswer {
            (it.arguments[2] as LongArray)[0] = DB
            0
        }
        whenever(interrupt(any<DatabaseHandle>())) doAnswer {
            interrupt((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(isInterrupted(any<DatabaseHandle>())) doAnswer {
            isInterrupted((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(getAutocommit(any<DatabaseHandle>())) doReturn 1
        whenever(progressHandler(any<DatabaseHandle>(), any<Int>(), any<SQLProgressHandler>())) doAnswer {
            progressHandler(
                (it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int, it.arguments[2] as SQLProgressHandler?
            )
        }
        whenever(progressHandler(any<DatabaseHandle>(), any<Int>(), isNull())) doAnswer {
            progressHandler((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int, null)
        }
        whenever(extendedResultCodes(any<DatabaseHandle>(), any<Int>())) doAnswer {
            extendedResultCodes((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int)
        }
        whenever(busyTimeout(any<DatabaseHandle>(), any<Int>())) doAnswer {
            busyTimeout((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int)
        }
        whenever(exec(any<DatabaseHandle>(), any<String>())) doAnswer {
            exec((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as String)
        }
        whenever(closeV2(any<DatabaseHandle>())) doAnswer {
            closeV2((it.arguments[0] as DatabaseHandle).pointer)
        }
    }
}
