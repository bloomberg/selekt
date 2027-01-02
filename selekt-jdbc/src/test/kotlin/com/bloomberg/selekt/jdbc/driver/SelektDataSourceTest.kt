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

import com.bloomberg.selekt.DatabaseConfiguration
import com.bloomberg.selekt.SQLCipherCompatibility
import java.io.File
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertIs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class SelektDataSourceTest {
    @TempDir
    lateinit var tempDir: File

    private lateinit var dataSource: SelektDataSource

    private companion object {
        const val VALID_KEY = "exactly-32-bytes-of-key-data!!!!"
    }

    @BeforeEach
    fun setUp() {
        dataSource = SelektDataSource()
    }

    @AfterEach
    fun tearDown() {
        dataSource.close()
    }

    @Test
    fun autoCloseableScopeReleasesOwnershipAfterFailure() {
        val source = SelektDataSource().apply { databasePath = ":memory:" }
        assertFailsWith<IllegalStateException> {
            source.use {
                it.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("CREATE TABLE scope_probe(id INTEGER)")
                    }
                }
                error("Application failed")
            }
        }
        assertTrue(source.isClosed())
        assertEquals(0, source.cachedDatabaseCount)
        assertFailsWith<SQLException> { source.connection }
        source.close()
    }

    @Test
    fun dataSourceConfiguration(): Unit = dataSource.run {
        databasePath = "/tmp/test.db"
        maxPoolSize = 20
        borrowWaitTimeoutMillis = 3_000L
        busyTimeout = 5_000
        pageCacheSizeKiB = 2_048
        cursorWindowSize = 64
        cursorWindowByteSize = 4 * 1024 * 1024
        journalMode = "WAL"
        foreignKeys = true
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        assertEquals("/tmp/test.db", databasePath)
        assertEquals(20, maxPoolSize)
        assertEquals(3_000L, borrowWaitTimeoutMillis)
        assertEquals(5_000, busyTimeout)
        assertEquals(2_048, pageCacheSizeKiB)
        assertEquals(64, cursorWindowSize)
        assertEquals(4 * 1024 * 1024, cursorWindowByteSize)
        assertEquals("WAL", journalMode)
        assertTrue(foreignKeys)
        assertEquals(SQLCipherCompatibility.V4, sqlCipherCompatibility)
        assertTrue(encryptionEnabled)
    }

    @Test
    fun invalidPoolSize(): Unit = dataSource.run {
        assertFailsWith<IllegalArgumentException> {
            maxPoolSize = 0
        }
        assertFailsWith<IllegalArgumentException> {
            maxPoolSize = -1
        }
    }

    @Test
    fun invalidBusyTimeout() {
        assertFailsWith<IllegalArgumentException> {
            dataSource.busyTimeout = -1
        }
    }

    @Test
    fun invalidBorrowWaitTimeout() {
        assertFailsWith<IllegalArgumentException> { dataSource.borrowWaitTimeoutMillis = -2L }
    }

    @Test
    fun primaryConnectionBorrowTimesOut() {
        dataSource.databasePath = File(tempDir, "primary-timeout.db").absolutePath
        dataSource.borrowWaitTimeoutMillis = 25L
        dataSource.connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeUpdate("CREATE TABLE held(value INTEGER)") }

            val outcome = AtomicReference<Throwable>()
            val borrower = Thread {
                outcome.set(runCatching {
                    dataSource.connection.use { connection ->
                        connection.createStatement().use { it.executeUpdate("INSERT INTO held VALUES (1)") }
                    }
                }.exceptionOrNull())
            }
            borrower.start()
            borrower.join(5_000L)

            assertFalse(borrower.isAlive)
            val failure = assertIs<SQLTimeoutException>(outcome.get())
            assertEquals("HYT00", failure.sqlState)
        }
    }

    @Test
    fun invalidPageCacheSize() {
        assertFailsWith<IllegalArgumentException> { dataSource.pageCacheSizeKiB = 0 }
        assertFailsWith<IllegalArgumentException> { dataSource.pageCacheSizeKiB = -1 }
    }

    @Test
    fun invalidCursorWindowSize() {
        assertFailsWith<IllegalArgumentException> { dataSource.cursorWindowSize = 0 }
        assertFailsWith<IllegalArgumentException> { dataSource.cursorWindowSize = -1 }
    }

    @Test
    fun invalidCursorWindowByteSize() {
        assertFailsWith<IllegalArgumentException> { dataSource.cursorWindowByteSize = 0 }
        assertFailsWith<IllegalArgumentException> {
            dataSource.cursorWindowByteSize = DatabaseConfiguration.MINIMUM_CURSOR_WINDOW_BYTE_SIZE - 1
        }
    }

    @Test
    fun invalidJournalMode() {
        assertFailsWith<IllegalArgumentException> {
            dataSource.journalMode = "INVALID"
        }
    }

    @Test
    fun validJournalModes(): Unit = dataSource.run {
        journalMode = "DELETE"
        assertEquals("DELETE", journalMode)
        journalMode = "wal"
        assertEquals("wal", journalMode)
        journalMode = "MEMORY"
        assertEquals("MEMORY", journalMode)
    }

    @Test
    fun loginTimeout(): Unit = dataSource.run {
        assertEquals(0, loginTimeout)
        loginTimeout = 30
        assertEquals(30, loginTimeout)
        assertFailsWith<SQLException> {
            loginTimeout = -1
        }
    }

    @Test
    fun logWriter(): Unit = dataSource.run {
        val writer = PrintWriter(System.out)
        logWriter = writer
        assertSame(writer, logWriter)
    }

    @Test
    fun getConnectionWithoutConfiguration() {
        assertFailsWith<SQLException> {
            dataSource.getConnection()
        }
    }

    @Test
    fun getConnectionRejectsExplicitUsername(): Unit = dataSource.run {
        databasePath = "/tmp/test.db"
        val thrown = assertFailsWith<SQLException> {
            getConnection("user", null)
        }
        assertEquals("28000", thrown.sqlState)
    }

    @Test
    fun getConnectionRejectsExplicitPassword(): Unit = dataSource.run {
        databasePath = "/tmp/test.db"
        val thrown = assertFailsWith<SQLException> {
            getConnection(null, "secret")
        }
        assertEquals("28000", thrown.sqlState)
    }

    @Test
    fun getConnectionRejectsBothCredentials(): Unit = dataSource.run {
        databasePath = "/tmp/test.db"
        val thrown = assertFailsWith<SQLException> {
            getConnection("user", "secret")
        }
        assertEquals("28000", thrown.sqlState)
    }

    @Test
    fun close(): Unit = dataSource.run {
        assertFalse(isClosed())
        close()
        assertTrue(isClosed())
        close()
        assertTrue(isClosed())
    }

    @Test
    fun getConnectionAfterClose(): Unit = dataSource.run {
        databasePath = "/tmp/test.db"
        close()
        assertFailsWith<SQLException> {
            getConnection()
        }
    }

    @Test
    fun wrapperInterface(): Unit = dataSource.run {
        assertTrue(isWrapperFor(SelektDataSource::class.java))
        assertFalse(isWrapperFor(String::class.java))
        val unwrapped = unwrap(SelektDataSource::class.java)
        assertSame(this, unwrapped)
        assertFailsWith<SQLException> {
            unwrap(String::class.java)
        }
    }

    @Test
    fun parentLogger(): Unit = dataSource.parentLogger.run {
        assertNotNull(this)
        assertEquals("com.bloomberg.selekt.jdbc.driver.SelektDataSource", name)
    }

    @Test
    fun urlGeneration(): Unit = dataSource.run {
        databasePath = "/path/to/test.db"
        maxPoolSize = 5
        busyTimeout = 2_000
        journalMode = "DELETE"
        foreignKeys = false
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))

        assertEquals("/path/to/test.db", databasePath)
        assertEquals(5, maxPoolSize)
        assertEquals(2_000, busyTimeout)
        assertEquals("DELETE", journalMode)
        assertFalse(foreignKeys)
        assertTrue(encryptionEnabled)
    }

    @Test
    fun setEncryptionWithNullKey(): Unit = dataSource.run {
        setEncryption(null)
        assertFalse(encryptionEnabled)
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        assertTrue(encryptionEnabled)
    }

    @Test
    fun literalEncryptionKeysUseContentEquality() {
        val first = EncryptionKeySource.Literal(VALID_KEY.toCharArray())
        val equal = EncryptionKeySource.Literal(VALID_KEY.toCharArray())
        val different = EncryptionKeySource.Literal("different-32-byte-key-material!!!".toCharArray())

        assertEquals(first, equal)
        assertEquals(first.hashCode(), equal.hashCode())
        assertFalse(first == different)
        assertFalse(first.equals("not a key"))
    }

    @Test
    fun getConnectionWithUsernamePassword(): Unit = dataSource.run {
        databasePath = File(tempDir, "user-pass.db").absolutePath
        val thrown = assertFailsWith<SQLException> {
            getConnection("user", "pass")
        }
        assertEquals("28000", thrown.sqlState)
    }

    @Test
    fun foreignKeysDefault() {
        assertTrue(dataSource.foreignKeys)
    }

    @Test
    fun encryptionDisabledByDefault() {
        assertFalse(dataSource.encryptionEnabled)
    }

    @Test
    fun maxPoolSizeDefault() {
        assertEquals(4, dataSource.maxPoolSize)
    }

    @Test
    fun busyTimeoutDefault() {
        assertEquals(2_500, dataSource.busyTimeout)
    }

    @Test
    fun pageCacheSizeUsesSQLiteDefaultByDefault() {
        assertEquals(null, dataSource.pageCacheSizeKiB)
    }

    @Test
    fun cursorWindowSizeDefault() {
        assertEquals(1024, dataSource.cursorWindowSize)
    }

    @Test
    fun cursorWindowByteSizeDefault() {
        assertEquals(2 * 1024 * 1024, dataSource.cursorWindowByteSize)
    }

    @Test
    fun journalModeDefault() {
        assertEquals("WAL", dataSource.journalMode)
    }

    @Test
    fun logWriterNullByDefault() {
        assertEquals(null, dataSource.logWriter)
    }

    @Test
    fun databasePathEmptyByDefault() {
        assertEquals("", dataSource.databasePath)
    }

    @Test
    fun getConnectionAttempt(): Unit = dataSource.run {
        databasePath = File(tempDir, "test.db").absolutePath
        getConnection().close()
    }

    @Test
    fun closingLastConnectionRetainsDatabaseForIdleReuse(): Unit = dataSource.run {
        databasePath = File(tempDir, "idle-reuse.db").absolutePath
        getConnection().close()
        assertEquals(1, cachedDatabaseCount)
        getConnection().close()
        assertEquals(1, cachedDatabaseCount)
    }

    @Test
    fun closingDataSourceDoesNotReleaseLiveConnection(): Unit = dataSource.run {
        databasePath = File(tempDir, "close-with-live-connection.db").absolutePath
        getConnection().use { connection ->
            close()
            assertEquals(0, cachedDatabaseCount)
            assertConnectionUsable(connection)
        }
    }

    private fun assertConnectionUsable(connection: java.sql.Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1").use { resultSet ->
                assertTrue(resultSet.next())
                assertEquals(1, resultSet.getInt(1))
            }
        }
    }

    @Test
    fun changingEncryptionReleasesIdleDatabases(): Unit = dataSource.run {
        databasePath = File(tempDir, "key-rotation-idle.db").absolutePath
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        getConnection().close()
        assertEquals(1, cachedDatabaseCount)

        setEncryption(EncryptionKeySource.Literal("REPLACEMENT-KEY-exactly-32bytes!".toCharArray()))

        assertEquals(0, cachedDatabaseCount)
    }

    @Test
    fun getConnectionWithUsernamePasswordAttempt(): Unit = dataSource.run {
        databasePath = File(tempDir, "test2.db").absolutePath
        val thrown = assertFailsWith<SQLException> {
            getConnection("user", "password")
        }
        assertEquals("28000", thrown.sqlState)
    }

    @Test
    fun getConnectionWithEncryption(): Unit = dataSource.run {
        databasePath = File(tempDir, "encrypted.db").absolutePath
        setEncryption(EncryptionKeySource.Literal(
            "0x0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF".toCharArray()))
        getConnection().close()
    }


    @Test
    fun getConnectionWithStringKey(): Unit = dataSource.run {
        databasePath = File(tempDir, "encrypted3.db").absolutePath
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        getConnection().close()
    }

    @Test
    fun getConnectionWithEncryptionDisabled(): Unit = dataSource.run {
        databasePath = File(tempDir, "plain.db").absolutePath
        setEncryption(null)
        getConnection().close()
    }

    @Test
    fun concurrentGetConnectionDoesNotRaceCacheEviction() {
        dataSource.databasePath = File(tempDir, "n2-race.db").absolutePath
        val threadCount = 32
        val iterations = 50
        val barrier = CyclicBarrier(threadCount)
        val latch = CountDownLatch(threadCount)
        val failures = AtomicInteger(0)
        repeat(threadCount) {
            Thread {
                try {
                    barrier.await()
                    repeat(iterations) {
                        dataSource.getConnection().use { connection ->
                            connection.createStatement().use { statement ->
                                statement.executeQuery("SELECT 1").use { resultSet ->
                                    resultSet.next()
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    failures.incrementAndGet()
                    e.printStackTrace()
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        latch.await()
        assertEquals(0, failures.get(),
            "Cache eviction race caused $failures/${threadCount * iterations} failures")
    }

    @Test
    fun getConnectionWithCustomPoolSize(): Unit = dataSource.run {
        databasePath = File(tempDir, "pooled.db").absolutePath
        maxPoolSize = 20
        getConnection().close()
    }

    @Test
    fun privateMemoryDatabaseForcesSingleConnectionPool(): Unit = dataSource.run {
        databasePath = ":memory:"
        maxPoolSize = 10
        getConnection().use(::verifyPrivateMemoryRoundTrip)
    }

    private fun verifyPrivateMemoryRoundTrip(connection: java.sql.Connection) {
        populatePrivateMemoryDatabase(connection)
        verifyPrivateMemoryDatabase(connection)
    }

    private fun populatePrivateMemoryDatabase(connection: java.sql.Connection) {
        connection.createStatement().use { statement ->
            statement.executeUpdate("CREATE TABLE test(value INTEGER)")
            statement.executeUpdate("INSERT INTO test VALUES (42)")
        }
    }

    private fun verifyPrivateMemoryDatabase(connection: java.sql.Connection) {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT value FROM test").use {
                assertTrue(it.next())
                assertEquals(42, it.getInt(1))
            }
        }
    }

    @Test
    fun encryptedPrivateMemoryDatabaseIsRejected() {
        dataSource.close()
        dataSource = SelektDataSource(SharedDatabaseCache(maxIdleEntries = 0))
        dataSource.databasePath = ":memory:"
        dataSource.setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))

        assertFailsWith<SQLException> { dataSource.getConnection() }
        dataSource.close()
        assertEquals(0, dataSource.cachedDatabaseCount)
    }

    @Test
    fun getConnectionWithCustomBusyTimeout(): Unit = dataSource.run {
        databasePath = File(tempDir, "timeout.db").absolutePath
        busyTimeout = 5000
        getConnection().close()
    }

    @Test
    fun pageCacheSizeProducesDistinctCachedConfiguration(): Unit = dataSource.run {
        databasePath = File(tempDir, "page-cache.db").absolutePath
        val defaultConnection = getConnection()
        pageCacheSizeKiB = 4_096
        val configuredConnection = getConnection()
        try {
            assertEquals(200, defaultConnection.pageCacheSize())
            assertEquals(-4_096, configuredConnection.pageCacheSize())
        } finally {
            defaultConnection.close()
            configuredConnection.close()
        }
    }

    @Test
    fun getConnectionWithDifferentJournalModes(): Unit = dataSource.run {
        listOf(
            "DELETE",
            "TRUNCATE",
            "PERSIST",
            "MEMORY",
            "WAL",
            "OFF"
        ).forEach {
            databasePath = File(tempDir, "journal-$it.db").absolutePath
            journalMode = it
            getConnection().close()
        }
    }

    @Test
    fun getConnectionWithForeignKeysDisabled(): Unit = dataSource.run {
        databasePath = File(tempDir, "nofk.db").absolutePath
        foreignKeys = false
        getConnection().close()
    }

    @Test
    fun getConnectionWithAllProperties(): Unit = dataSource.run {
        databasePath = File(tempDir, "all-props.db").absolutePath
        maxPoolSize = 15
        busyTimeout = 3000
        pageCacheSizeKiB = 8_192
        journalMode = "DELETE"
        foreignKeys = false
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        getConnection().close()
    }

    @Test
    fun getEncryptedSQLCipher5Connection(): Unit = dataSource.run {
        databasePath = File(tempDir, "sqlcipher-5.db").absolutePath
        sqlCipherCompatibility = SQLCipherCompatibility.V5
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        getConnection().close()
    }

    @Test
    fun setEncryptionWithKey(): Unit = dataSource.run {
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        assertTrue(encryptionEnabled)
    }

    @Test
    fun encryptionKeyMaterialIsWriteOnly() {
        val publicMethodNames = SelektDataSource::class.java.methods.mapTo(mutableSetOf()) { it.name }
        assertTrue("setEncryption" in publicMethodNames)
        assertFalse("getEncryptionKeySource" in publicMethodNames)
        assertFalse("setEncryptionKeySource" in publicMethodNames)
    }

    @Test
    fun setEncryptionLiteralReplacesLiteral(): Unit = dataSource.run {
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        val secondKey = "REPLACEMENT-KEY-exactly-32bytes!"
        setEncryption(EncryptionKeySource.Literal(secondKey.toCharArray()))
        assertTrue(encryptionEnabled)
    }

    @Test
    fun setEncryptionWithoutKey(): Unit = dataSource.run {
        setEncryption(null)
        assertFalse(encryptionEnabled)
    }

    @Test
    fun clearEncryption(): Unit = dataSource.run {
        setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        assertTrue(encryptionEnabled)
        setEncryption(null)
        assertFalse(encryptionEnabled)
    }

    @Test
    fun logWriterNull(): Unit = dataSource.run {
        logWriter = null
        assertNull(logWriter)
    }

    @Test
    fun closeIdempotent(): Unit = dataSource.run {
        close()
        assertTrue(isClosed())
        close()
        assertTrue(isClosed())
    }

    @Test
    fun setDatabasePathUpdatesUrl(): Unit = dataSource.run {
        databasePath = "/path/to/mydb.db"
        assertEquals("/path/to/mydb.db", databasePath)
    }

    @Test
    fun getConnectionWithHexKeyUppercaseX(): Unit = dataSource.run {
        databasePath = File(tempDir, "hex-upper.db").absolutePath
        setEncryption(EncryptionKeySource.Literal(
            "0X0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF".toCharArray()))
        getConnection().close()
    }

    @Test
    fun getConnectionWithHexKeyLowercaseX(): Unit = dataSource.run {
        databasePath = File(tempDir, "hex-lower.db").absolutePath
        setEncryption(EncryptionKeySource.Literal(
            "0x0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF".toCharArray()))
        getConnection().close()
    }

    @Test
    fun getConnectionWithNullEncryptionKey(): Unit = dataSource.run {
        databasePath = File(tempDir, "null-key.db").absolutePath
        setEncryption(null)
        getConnection().close()
    }

    @Test
    fun allJournalModesUppercase() {
        listOf(
            "DELETE",
            "TRUNCATE",
            "PERSIST",
            "MEMORY",
            "WAL",
            "OFF"
        ).forEach {
            SelektDataSource().run {
                try {
                    journalMode = it.uppercase()
                    assertEquals(it.uppercase(), journalMode)
                } finally {
                    close()
                }
            }
        }
    }

    @Test
    fun allJournalModesLowercase() {
        listOf(
            "delete",
            "truncate",
            "persist",
            "memory",
            "wal",
            "off"
        ).forEach {
            SelektDataSource().run {
                try {
                    journalMode = it
                    assertEquals(it, journalMode)
                } finally {
                    close()
                }
            }
        }
    }

    @Test
    fun allJournalModesMixedCase() {
        listOf(
            "Delete",
            "Truncate",
            "Persist",
            "Memory",
            "Wal",
            "Off"
        ).forEach {
            SelektDataSource().run {
                try {
                    journalMode = it
                    assertEquals(it, journalMode)
                } finally {
                    close()
                }
            }
        }
    }

    @Test
    fun validBusyTimeoutZero(): Unit = dataSource.run {
        busyTimeout = 0
        assertEquals(0, busyTimeout)
    }

    @Test
    fun validPoolSizeOne(): Unit = dataSource.run {
        maxPoolSize = 1
        assertEquals(1, maxPoolSize)
    }

    @Test
    fun validPoolSizeLarge(): Unit = dataSource.run {
        maxPoolSize = 1_000
        assertEquals(1_000, maxPoolSize)
    }

    @Test
    fun validBusyTimeoutLarge(): Unit = dataSource.run {
        busyTimeout = 60_000
        assertEquals(60_000, busyTimeout)
    }

    @Test
    fun validLoginTimeoutZero(): Unit = dataSource.run {
        loginTimeout = 0
        assertEquals(0, loginTimeout)
    }

    @Test
    fun validLoginTimeoutPositive(): Unit = dataSource.run {
        loginTimeout = 60
        assertEquals(60, loginTimeout)
    }

    @Test
    fun wrappedType(): Unit = dataSource.run {
        assertTrue(isWrapperFor(SelektDataSource::class.java))
        assertTrue(isWrapperFor(javax.sql.DataSource::class.java))
    }

    @Test
    fun notWrappedType(): Unit = dataSource.run {
        assertFalse(isWrapperFor(String::class.java))
        assertFalse(isWrapperFor(List::class.java))
    }

    @Test
    fun unwrapToDataSource(): Unit = dataSource.run {
        val unwrapped = unwrap(javax.sql.DataSource::class.java)
        assertSame(this, unwrapped)
    }

    @Test
    fun unwrapToSelektDataSource(): Unit = dataSource.run {
        assertSame(this, unwrap(SelektDataSource::class.java))
    }

    @Test
    fun unwrapToInvalidType() {
        assertFailsWith<SQLException> {
            dataSource.unwrap(List::class.java)
        }
    }

    @Test
    fun setEncryptionRejectsShortKey() {
        assertFailsWith<IllegalArgumentException> {
            dataSource.setEncryption(EncryptionKeySource.Literal("too-short".toCharArray()))
        }
    }

    @Test
    fun setEncryptionRejectsLongKey() {
        assertFailsWith<IllegalArgumentException> {
            dataSource.setEncryption(EncryptionKeySource.Literal(
                "this-key-is-way-too-long-for-aes-256-encryption!!".toCharArray()))
        }
    }

    @Test
    fun setEncryptionDoesNotZeroCallerOwnedArrayOnReplace(): Unit = dataSource.run {
        val callerArray = VALID_KEY.toCharArray()
        setEncryption(EncryptionKeySource.Literal(callerArray))
        setEncryption(EncryptionKeySource.Literal("REPLACEMENT-KEY-exactly-32bytes!".toCharArray()))
        assertEquals(VALID_KEY, String(callerArray))
    }

    @Test
    fun setEncryptionDoesNotZeroCallerOwnedArrayOnClose(): Unit = dataSource.run {
        val callerArray = VALID_KEY.toCharArray()
        setEncryption(EncryptionKeySource.Literal(callerArray))
        close()
        assertEquals(VALID_KEY, String(callerArray))
    }

    @Test
    fun concurrentGetConnectionDuringKeyRotationDoesNotObserveZeroedOrTornKey() {
        dataSource.databasePath = File(tempDir, "key-rotation-race.db").absolutePath
        dataSource.setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
        val threadCount = 8
        val iterations = 100
        val running = AtomicBoolean(true)
        val failures = AtomicInteger(0)
        val rotator = Thread {
            while (running.get()) {
                dataSource.setEncryption(EncryptionKeySource.Literal(VALID_KEY.toCharArray()))
            }
        }
        rotator.start()
        val latch = CountDownLatch(threadCount)
        repeat(threadCount) {
            Thread {
                try {
                    repeat(iterations) {
                        dataSource.getConnection().use { connection ->
                            connection.createStatement().use { statement ->
                                statement.executeQuery("SELECT 1").use { resultSet ->
                                    assertTrue(resultSet.next())
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    failures.incrementAndGet()
                    e.printStackTrace()
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        latch.await()
        running.set(false)
        rotator.join()
        assertEquals(0, failures.get(), "Key rotation race caused $failures unexpected failures")
    }
}

private fun Connection.pageCacheSize(): Int = createStatement().use { statement ->
    statement.executeQuery("PRAGMA cache_size").use { resultSet ->
        check(resultSet.next())
        resultSet.getInt(1)
    }
}
