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

import java.nio.ByteBuffer
import java.sql.SQLException
import java.util.stream.Stream
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.Mockito.mockConstruction
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.kotlin.argumentCaptor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.never
import org.mockito.kotlin.same

private val databaseConfiguration = DatabaseConfiguration(
    evictionDelayMillis = 5_000L,
    maxConnectionPoolSize = 1,
    maxSqlCacheSize = 5,
    timeBetweenEvictionRunsMillis = 5_000L
)

internal class SQLConnectionTest {
    @Mock lateinit var sqlite: SQLite

    @Suppress("Detekt.LongMethod")
    @BeforeEach
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        whenever(sqlite.withScopedArena(any<() -> Any?>())) doAnswer {
            @Suppress("UNCHECKED_CAST")
            (it.arguments[0] as () -> Any?).invoke()
        }
        whenever(sqlite.withScopedIntArena(any())) doAnswer {
            (it.arguments[0] as ScopedIntAction).run()
        }
        whenever(sqlite.newDatabaseHandle(any<Long>())) doAnswer { DatabaseHandle(it.getArgument(0)) }
        whenever(sqlite.newStatementHandle(any<Long>())) doAnswer { StatementHandle(it.getArgument(0)) }
        whenever(sqlite.newBlobHandle(any<Long>())) doAnswer { BlobHandle(it.getArgument(0)) }
        whenever(sqlite.prepareV2(any<DatabaseHandle>(), any<String>(), any<LongArray>())) doAnswer {
            sqlite.prepareV2((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as String, it.arguments[2] as LongArray)
        }
        whenever(sqlite.blobOpen(
            any<DatabaseHandle>(),
            any<String>(),
            any<String>(),
            any<String>(),
            any<Long>(),
            any<Int>(),
            any<LongArray>()
        )) doAnswer {
            sqlite.blobOpen(
                (it.arguments[0] as DatabaseHandle).pointer,
                it.arguments[1] as String,
                it.arguments[2] as String,
                it.arguments[3] as String,
                it.arguments[4] as Long,
                it.arguments[5] as Int,
                it.arguments[6] as LongArray
            )
        }
        whenever(sqlite.getAutocommit(any<DatabaseHandle>())) doAnswer { sqlite.getAutocommit((it.arguments[0] as DatabaseHandle).pointer) }
        whenever(sqlite.interrupt(any<DatabaseHandle>())) doAnswer {
            sqlite.interrupt((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(sqlite.isInterrupted(any<DatabaseHandle>())) doAnswer { sqlite.isInterrupted((it.arguments[0] as DatabaseHandle).pointer) }
        whenever(sqlite.progressHandler(any<DatabaseHandle>(), any<Int>(), any<SQLProgressHandler>())) doAnswer {
            sqlite.progressHandler((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int, it.arguments[2] as SQLProgressHandler?)
        }
        whenever(sqlite.progressHandler(any<DatabaseHandle>(), any<Int>(), isNull())) doAnswer {
            sqlite.progressHandler((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int, null)
        }
        whenever(sqlite.walCheckpointV2(any<DatabaseHandle>(), any<String>(), any<Int>())) doAnswer {
            sqlite.walCheckpointV2((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as String?, it.arguments[2] as Int)
        }
        whenever(sqlite.walCheckpointV2(any<DatabaseHandle>(), isNull(), any<Int>())) doAnswer {
            sqlite.walCheckpointV2((it.arguments[0] as DatabaseHandle).pointer, null, it.arguments[2] as Int)
        }
        whenever(sqlite.databaseConfig(any<DatabaseHandle>(), any<Int>(), any<Int>())) doAnswer {
            sqlite.databaseConfig((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int, it.arguments[2] as Int)
        }
        whenever(sqlite.databaseReleaseMemory(any<DatabaseHandle>())) doAnswer {
            sqlite.databaseReleaseMemory((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(sqlite.commitHook(any<DatabaseHandle>(), any<Boolean>(), any<SQLCommitListener>())) doAnswer {
            sqlite.commitHook((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Boolean, it.arguments[2] as SQLCommitListener?)
        }
        whenever(sqlite.commitHook(any<DatabaseHandle>(), any<Boolean>(), isNull())) doAnswer {
            sqlite.commitHook((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Boolean, null)
        }
        whenever(sqlite.extendedResultCodes(any<DatabaseHandle>(), any<Int>())) doAnswer {
            sqlite.extendedResultCodes((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.busyTimeout(any<DatabaseHandle>(), any<Int>())) doAnswer {
            sqlite.busyTimeout((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.exec(any<DatabaseHandle>(), any<String>())) doAnswer {
            sqlite.exec((it.arguments[0] as DatabaseHandle).pointer, it.arguments[1] as String)
        }
        whenever(sqlite.closeV2(any<DatabaseHandle>())) doAnswer {
            sqlite.closeV2((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(sqlite.changes(any<DatabaseHandle>())) doAnswer { sqlite.changes((it.arguments[0] as DatabaseHandle).pointer) }
        whenever(sqlite.totalChanges(any<DatabaseHandle>())) doAnswer { sqlite.totalChanges((it.arguments[0] as DatabaseHandle).pointer) }
        whenever(sqlite.lastInsertRowId(any<DatabaseHandle>())) doAnswer {
            sqlite.lastInsertRowId((it.arguments[0] as DatabaseHandle).pointer)
        }
        whenever(sqlite.bindParameterCount(any<StatementHandle>())) doAnswer {
            sqlite.bindParameterCount((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.columnCount(any<StatementHandle>())) doAnswer {
            sqlite.columnCount((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.columnType(any<StatementHandle>(), any<Int>())) doAnswer {
            sqlite.columnType((it.arguments[0] as StatementHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.columnName(any<StatementHandle>(), any<Int>())) doAnswer {
            sqlite.columnName((it.arguments[0] as StatementHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.columnInt(any<StatementHandle>(), any<Int>())) doAnswer {
            sqlite.columnInt((it.arguments[0] as StatementHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.columnInt64(any<StatementHandle>(), any<Int>())) doAnswer {
            sqlite.columnInt64((it.arguments[0] as StatementHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.columnText(any<StatementHandle>(), any<Int>())) doAnswer {
            sqlite.columnText((it.arguments[0] as StatementHandle).pointer, it.arguments[1] as Int)
        }
        whenever(sqlite.step(any<StatementHandle>())) doAnswer {
            sqlite.step((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.stepWithoutThrowing(any<StatementHandle>())) doAnswer {
            sqlite.stepWithoutThrowing((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.resetAndClearBindings(any<StatementHandle>())) doAnswer {
            sqlite.resetAndClearBindings((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.statementReadOnly(any<StatementHandle>())) doAnswer {
            sqlite.statementReadOnly((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.finalize(any<StatementHandle>())) doAnswer {
            sqlite.finalize((it.arguments[0] as StatementHandle).pointer)
        }
        whenever(sqlite.openV2(any(), any(), any())) doAnswer {
            requireNotNull(it.arguments[2] as? LongArray)[0] = DB
            0
        }
        whenever(sqlite.getAutocommit(any<Long>())) doReturn 1
    }

    @Test
    fun exceptionInConstruction(): Unit = sqlite.run {
        whenever(busyTimeout(any<Long>(), any<Int>())) doThrow IllegalStateException()
        assertFailsWith<IllegalStateException> {
            SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null)
        }
    }

    @Test
    fun constructionChecksNull(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 0L
            0
        }
        assertFailsWith<IllegalStateException> {
            SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null)
        }
    }

    @Test
    fun acceptsRequestedJournalMode(): Unit = sqlite.run {
        stubJournalModeResult("WaL")
        SQLConnection(
            "journal.db", this, databaseConfiguration.copy(journalMode = SQLiteJournalMode.WAL),
            SQL_OPEN_READWRITE, CommonThreadLocalRandom, null
        ).use {
            verify(this@run).columnText(JOURNAL_STATEMENT, 0)
        }
    }

    @Test
    fun unexpectedJournalModesCloseTheFailedConnection(): Unit = sqlite.run {
        listOf("delete", "memory", "unknown", null).forEach { actual ->
            stubJournalModeResult(actual)
            val failure = assertFailsWith<SQLException> {
                SQLConnection(
                    "journal.db", this, databaseConfiguration.copy(journalMode = SQLiteJournalMode.WAL),
                    SQL_OPEN_READWRITE, CommonThreadLocalRandom, null
                )
            }
            assertEquals("HY000", failure.sqlState)
            assertTrue(failure.message.orEmpty().contains("expected WAL"))
        }
        verify(this@run, times(4)).closeV2(DB)
        verify(this@run, times(4)).finalize(JOURNAL_STATEMENT)
    }

    @Test
    fun missingJournalModeResultClosesTheFailedConnection(): Unit = sqlite.run {
        stubJournalModeResult("wal")
        whenever(step(JOURNAL_STATEMENT)) doReturn SQL_DONE
        assertFailsWith<SQLException> {
            SQLConnection(
                "journal.db", this, databaseConfiguration.copy(journalMode = SQLiteJournalMode.WAL),
                SQL_OPEN_READWRITE, CommonThreadLocalRandom, null
            )
        }
        verify(this@run, never()).columnText(JOURNAL_STATEMENT, 0)
        verify(this@run).closeV2(DB)
    }

    @Test
    fun memoryDatabaseStillVerifiesOffMode(): Unit = sqlite.run {
        stubJournalModeResult("memory")
        assertFailsWith<SQLException> {
            SQLConnection(
                ":memory:", this, databaseConfiguration.copy(journalMode = SQLiteJournalMode.OFF),
                SQL_OPEN_READWRITE, CommonThreadLocalRandom, null
            )
        }
        verify(this@run).closeV2(DB)
    }

    private fun stubJournalModeResult(actual: String?) {
        whenever(sqlite.prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            it.getArgument<LongArray>(2)[0] = JOURNAL_STATEMENT
            SQL_OK
        }
        whenever(sqlite.step(JOURNAL_STATEMENT)) doReturn SQL_ROW
        whenever(sqlite.columnText(JOURNAL_STATEMENT, 0)) doReturn actual
    }

    @Test
    fun configuresPageCacheWhenRequested(): Unit = sqlite.run {
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration.copy(pageCacheSizeKiB = 2_048),
            0,
            CommonThreadLocalRandom,
            null
        ).use {
            verify(this@run).exec(DB, "PRAGMA cache_size=-2048")
        }
    }

    @Test
    fun preservesSQLitePageCacheDefaultWhenUnspecified(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            verify(this@run, never()).exec(DB, "PRAGMA cache_size=-2048")
        }
    }

    @Test
    fun configuresForeignKeysOnPhysicalConnections(): Unit = sqlite.run {
        listOf(true, false).forEach { enabled ->
            SQLConnection(
                "file::memory:",
                this,
                databaseConfiguration.copy(foreignKeys = enabled),
                0,
                CommonThreadLocalRandom,
                null
            ).use {
                verify(this@run).exec(DB, "PRAGMA foreign_keys=${if (enabled) { 1 } else { 0 }}")
            }
        }
    }

    @Test
    fun preservesForeignKeysDefaultWhenUnspecified(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            verify(this@run, never()).exec(DB, "PRAGMA foreign_keys=1")
            verify(this@run, never()).exec(DB, "PRAGMA foreign_keys=0")
        }
    }

    @Test
    fun encryptedConnectionAppliesCompatibilityAfterKey(): Unit = sqlite.run {
        val key = DatabaseKey(mock(), 1L, DatabaseKey.AES_256_LENGTH_BYTES)
        try {
            SQLConnection(
                "encrypted.db",
                this,
                databaseConfiguration.copy(sqlCipherCompatibility = SQLCipherCompatibility.V5),
                0,
                CommonThreadLocalRandom,
                key
            ).use {
                inOrder(this@run) {
                    verify(this@run).keyConventionally(any<DatabaseHandle>(), same(key))
                    verify(this@run).exec(eq(DB), eq("PRAGMA cipher_compatibility=5"))
                }
            }
        } finally {
            key.close()
        }
    }

    @Test
    fun migrationRunsImmediatelyAfterKey(): Unit = sqlite.run {
        stubMigration(SQL_OK)
        val key = DatabaseKey(mock(), 1L, DatabaseKey.AES_256_LENGTH_BYTES)
        try {
            SQLConnection(
                "encrypted.db",
                this,
                databaseConfiguration.copy(sqlCipherCompatibility = SQLCipherCompatibility.MIGRATE_TO_V5),
                0,
                CommonThreadLocalRandom,
                key
            ).use {
                inOrder(this@run) {
                    verify(this@run).keyConventionally(any<DatabaseHandle>(), same(key))
                    verify(this@run).prepareV2(
                        any<DatabaseHandle>(),
                        eq("PRAGMA cipher_migrate"),
                        any<LongArray>()
                    )
                    verify(this@run).step(any<StatementHandle>())
                }
                verify(this@run, never()).exec(eq(DB), eq("PRAGMA cipher_compatibility=5"))
            }
        } finally {
            key.close()
        }
    }

    @Test
    fun failedMigrationIsReported(): Unit = sqlite.run {
        stubMigration(SQL_ERROR)
        val expected = IllegalStateException("migration failed")
        // Kotlin inserts a Nothing-return check after Mockito records this stub.
        runCatching {
            doThrow(expected).whenever(this).throwSQLException(
                eq(SQL_ERROR),
                eq(SQL_ERROR),
                eq("PRAGMA cipher_migrate failed with result code $SQL_ERROR."),
                isNull()
            )
        }
        val key = DatabaseKey(mock(), 1L, DatabaseKey.AES_256_LENGTH_BYTES)
        try {
            assertSame(expected, assertFailsWith<IllegalStateException> {
                SQLConnection(
                    "encrypted.db",
                    this,
                    databaseConfiguration.copy(sqlCipherCompatibility = SQLCipherCompatibility.MIGRATE_TO_V5),
                    0,
                    CommonThreadLocalRandom,
                    key
                )
            })
            verify(this@run).finalize(any<StatementHandle>())
        } finally {
            key.close()
        }
    }

    @Test
    fun prepareChecksNull(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 0L
            0
        }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).apply {
            assertFailsWith<IllegalStateException> {
                prepare("INSERT INTO Foo VALUES (?)")
            }
        }
    }

    @Test
    fun isAutoCommit1(): Unit = sqlite.run {
        whenever(getAutocommit(any<Long>())) doReturn 1
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertTrue(it.isAutoCommit)
        }
    }

    @Test
    fun isAutoCommit2(): Unit = sqlite.run {
        whenever(getAutocommit(any<Long>())) doReturn 2
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertTrue(it.isAutoCommit)
        }
    }

    @Test
    fun isAutoCommitFalse(): Unit = sqlite.run {
        whenever(getAutocommit(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertFalse(it.isAutoCommit)
        }
    }

    @Test
    fun interrupt(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.interrupt()
            verify(this@run, times(1)).interrupt(eq(DB))
        }
    }

    @Test
    fun isInterruptedFalse(): Unit = sqlite.run {
        whenever(isInterrupted(any<Long>())) doReturn false
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertFalse(it.isInterrupted)
        }
    }

    @Test
    fun isInterruptedTrue(): Unit = sqlite.run {
        whenever(isInterrupted(any<Long>())) doReturn true
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertTrue(it.isInterrupted)
        }
    }

    @Test
    fun setProgressHandler(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setProgressHandler(100, handler)
            verify(this@run, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun clearProgressHandler(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setProgressHandler(0, null)
            verify(this@run, times(1)).progressHandler(eq(DB), eq(0), isNull())
        }
    }

    @Test
    fun closeResetsProgressHandler(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).close()
        verify(this@run, times(1)).progressHandler(eq(DB), eq(0), isNull())
    }

    @Test
    fun setProgressHandlerIfIdleAppliesWhenIdle(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setProgressHandlerIfIdle(100, handler)
            verify(this@run, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun setProgressHandlerIfIdleIsNoOpWhileCheckedOut(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.onBorrowed()
            it.setProgressHandlerIfIdle(100, handler)
            verify(this@run, never()).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun onReturnedReappliesSettingSkippedWhileCheckedOut(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        var setting: ProgressHandlerSetting? = null
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null) { setting }.use {
            it.onBorrowed()
            setting = ProgressHandlerSetting(100, handler)
            it.setProgressHandlerIfIdle(100, handler)
            verify(this@run, never()).progressHandler(eq(DB), eq(100), eq(handler))
            it.onReturned()
            verify(this@run, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun onReturnedIsNoOpWhenSettingUnchanged(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.onBorrowed()
            it.onReturned()
            verify(this@run, never()).progressHandler(eq(DB), any<Int>(), any<SQLProgressHandler>())
        }
    }

    @Test
    fun onReturnedRestoresAutocommitBeforePooling(): Unit = sqlite.run {
        whenever(getAutocommit(DB)).thenReturn(0, 1)
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.onBorrowed()
            it.onReturned()
        }
        verify(this@run).exec(DB, "ROLLBACK")
        verify(this@run, times(2)).getAutocommit(DB)
    }

    @Test
    fun onReturnedPropagatesRollbackFailure(): Unit = sqlite.run {
        val failure = IllegalStateException("rollback failed")
        val handler = SQLProgressHandler { 0 }
        whenever(getAutocommit(DB)) doReturn 0
        whenever(exec(DB, "ROLLBACK")) doThrow failure
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.onBorrowed()
            assertSame(failure, assertFailsWith<IllegalStateException> { it.onReturned() })
            it.setProgressHandlerIfIdle(100, handler)
        }
        verify(this@run).exec(DB, "ROLLBACK")
        verify(this@run, never()).progressHandler(eq(DB), eq(100), same(handler))
    }

    @Test
    fun onReturnedFailsWhenRollbackDoesNotRestoreAutocommit(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        whenever(getAutocommit(DB)) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.onBorrowed()
            val failure = assertFailsWith<IllegalStateException> { it.onReturned() }
            assertEquals("Failed to restore SQLite autocommit before returning a pooled connection.", failure.message)
            it.setProgressHandlerIfIdle(100, handler)
        }
        verify(this@run).exec(DB, "ROLLBACK")
        verify(this@run, times(2)).getAutocommit(DB)
        verify(this@run, never()).progressHandler(eq(DB), eq(100), same(handler))
    }

    @Test
    fun connectionAppliesCurrentSettingAtConstruction(): Unit = sqlite.run {
        val handler = SQLProgressHandler { 0 }
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ) { ProgressHandlerSetting(100, handler) }.use {
            verify(this@run, times(1)).progressHandler(eq(DB), eq(100), eq(handler))
        }
    }

    @Test
    fun checkpointDefault(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.checkpoint()
            verify(this@run, times(1)).walCheckpointV2(eq(DB), isNull(), eq(SQLCheckpointMode.PASSIVE()))
        }
    }

    @Test
    fun prepareChecksArgumentCount(): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertFailsWith<IllegalArgumentException> {
                it.executeForChangedRowCount("SELECT * FROM 'Foo' WHERE bar=?", emptyArray<Any>())
            }
        }
    }

    @Test
    fun prepareRejectsTooManyArguments(): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertFailsWith<IllegalArgumentException> {
                it.executeForChangedRowCount("SELECT * FROM 'Foo' WHERE bar=?", arrayOf(1, 2))
            }
        }
    }

    @Test
    fun preparedStatementCacheRetainsTextEncodingModes(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            SQL_OK
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(bindText(any<StatementHandle>(), any(), any(), any())) doAnswer {
            (it.arguments[3] as BooleanArray)[1] = true
            SQL_OK
        }
        val modes = argumentCaptor<BooleanArray>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            assertEquals(SQL_DONE, connection.execute("SELECT ?", arrayOf("café")))
            assertEquals(SQL_DONE, connection.execute("SELECT ?", arrayOf("ascii later")))
        }
        verify(this, times(2)).bindText(eq(StatementHandle(43L)), eq(1), any(), modes.capture())
        assertSame(modes.firstValue, modes.secondValue)
        assertTrue(modes.secondValue[1])
        verify(this, times(1)).prepareV2(any<Long>(), eq("SELECT ?"), any<LongArray>())
    }

    @Test
    fun insertResultCapturesCountAndKey() = assertInsertResult(prepared = false, count = 3)

    @Test
    fun preparedInsertResultCapturesCountAndKey() = assertInsertResult(prepared = true, count = 3)

    @Test
    fun zeroChangesSuppressesStaleInsertRowId() = assertInsertResult(prepared = false, count = 0)

    @Test
    fun zeroChangesSuppressesStalePreparedInsertRowId() = assertInsertResult(prepared = true, count = 0)

    private fun assertInsertResult(prepared: Boolean, count: Int): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(changes(any<Long>())) doReturn count
        whenever(lastInsertRowId(any<Long>())) doReturn 17L
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            val sql = "INSERT OR IGNORE INTO Foo VALUES (?)"
            val result = if (prepared) {
                connection.executeForInsertResult(sql, ParameterRow(1).apply { setInt(0, 42) })
            } else {
                connection.executeForInsertResult(sql, arrayOf(42))
            }
            assertEquals(count, result.changedRowCount)
            assertEquals(if (count > 0) { 17L } else { -1L }, result.lastInsertedRowId)
            verify(this, times(1)).step(any<Long>())
            verify(this, times(1)).changes(any<Long>())
            verify(this, times(if (count > 0) { 1 } else { 0 })).lastInsertRowId(any<Long>())
            verify(this, never()).prepareV2(any<Long>(), eq("SELECT changes()"), any<LongArray>())
        }
    }

    @Test
    fun scalarInsertPathsDoNotAllocateInsertResults(): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(changes(any<Long>())) doReturn 1
        whenever(lastInsertRowId(any<Long>())) doReturn 17L
        mockConstruction(SQLInsertResult::class.java) { result, _ ->
            whenever(result.lastInsertedRowId) doReturn 17L
        }.use { results ->
            SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
                val sql = "INSERT INTO Foo VALUES (?)"
                assertEquals(17L, connection.executeForLastInsertedRowId(sql, arrayOf(42)))
                assertEquals(17L, connection.executeForLastInsertedRowId(sql, ParameterRow(1).apply { setInt(0, 42) }))
                assertTrue(results.constructed().isEmpty(), "Scalar inserts must not construct SQLInsertResult")
                verify(this, times(2)).step(any<Long>())
                verify(this, times(2)).changes(any<Long>())
                verify(this, times(2)).lastInsertRowId(any<Long>())
            }
        }
    }

    @Test
    fun executeForLastInsertedRowIdChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1L, it.executeForLastInsertedRowId("INSERT INTO Foo VALUES (42)"))
        }
    }

    @Test
    fun executeForLastInsertedRowIdChecksChanges(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1L, it.executeForLastInsertedRowId("INSERT INTO Foo VALUES (42)"))
        }
    }

    @Test
    fun executeForChangedRowCountChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1, it.executeForChangedRowCount("INSERT INTO Foo VALUES (42)"))
        }
    }

    @Test
    fun preparedScalarExecutionBindsParameterRowDirectly(): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 3
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(changes(any<Long>())) doReturn 1
        whenever(lastInsertRowId(any<Long>())) doReturn 7L
        val row = ParameterRow(3).apply {
            setInt(0, 42)
            setLong(1, 43L)
            setObject(2, "value")
        }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            assertEquals(1, connection.executeForChangedRowCount("UPDATE Foo SET value=? WHERE id=? OR id=?", row))
            assertEquals(7L, connection.executeForLastInsertedRowId("INSERT INTO Foo VALUES (?, ?, ?)", row))
            connection.executeForForwardCursor("SELECT ?, ?, ?", row).close()
        }
        verify(this, times(3)).bindRow(eq(StatementHandle(43L)), same(row), any())
    }

    @Test
    fun executeForInt(): Unit = sqlite.run {
        val value = 7
        val statement = 43L
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = statement
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(columnInt(any<Long>(), any<Int>())) doReturn value
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(value, it.executeForInt("SELECT * FROM Foo LIMIT 1"))
        }
        verify(this, times(1)).columnInt(eq(statement), eq(0))
    }

    @Test
    fun executeForLong(): Unit = sqlite.run {
        val value = 7L
        val statement = 43L
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = statement
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(columnInt64(any<Long>(), any<Int>())) doReturn value
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(value, it.executeForLong("SELECT * FROM Foo LIMIT 1"))
        }
        verify(this, times(1)).columnInt64(eq(statement), eq(0))
    }

    @Test
    fun executeForString(): Unit = sqlite.run {
        val text = "hello"
        val statement = 43L
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = statement
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(columnText(any<Long>(), any<Int>())) doReturn text
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(text, it.executeForString("SELECT * FROM Foo LIMIT 1"))
        }
        verify(this, times(1)).columnText(eq(statement), eq(0))
    }

    @Test
    fun executeForBlobReadOnly(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(blobOpen(
            any<Long>(), any<String>(), any<String>(), any<String>(), any<Long>(), any<Int>(), any<LongArray>())
        ) doAnswer {
            (it.arguments[6] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        SQLConnection("file::memory:", this, databaseConfiguration, SQL_OPEN_READONLY, CommonThreadLocalRandom, null).use {
            assertTrue(it.executeForBlob("main", "Foo", "bar", 42L).readOnly)
        }
    }

    @Test
    fun batchExecuteForChangedRowCountSequenceChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1, it.executeBatchForChangedRowCount("INSERT INTO Foo VALUES (42)", sequenceOf(emptyArray())))
        }
    }

    @Test
    fun batchParameterRowsChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            SQL_OK
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(
                -1,
                it.executeBatchForChangedRowCountRows(
                    "INSERT INTO Foo VALUES (42)",
                    listOf(ParameterRow(0))
                )
            )
        }
    }

    @Test
    fun packedBatchRowsBindDirectlyFromChunkStorage(): Unit = sqlite.run {
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 2
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(totalChanges(any<Long>())).thenReturn(10, 12)
        val scratch = ParameterRow(2)
        val rows = ChunkedParameterRows(parameterCount = 2, initialChunkCapacity = 2).apply {
            scratch.setInt(0, 7)
            scratch.setDouble(1, 2.5)
            add(scratch)
            scratch.setLong(0, 8L)
            scratch.setObject(1, "value")
            add(scratch)
        }

        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(2, it.executeBatchForChangedRowCountRows("INSERT INTO Foo VALUES (?, ?)", rows))
        }

        verify(this, times(1)).bindRowPacked(
            any<StatementHandle>(), any(), any(), any(), eq(0), eq(2), any()
        )
        verify(this, times(1)).bindRowPacked(
            any<StatementHandle>(), any(), any(), any(), eq(2), eq(2), any()
        )
        verify(this, never()).bindRow(
            any<StatementHandle>(), any<ParameterRow>(), any<BooleanArray>()
        )
    }

    @Test
    fun batchExecuteForChangedRowCountEmptyArrayChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(0, it.executeBatchForChangedRowCount("INSERT INTO Foo VALUES (42)", emptyArray()))
        }
    }

    @Test
    fun batchExecuteForChangedRowCountWithRangeChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        val bindArgs = (1..4).map { i -> arrayOf<Any?>(i) }.toTypedArray()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1, it.executeBatchForChangedRowCount("INSERT INTO Foo VALUES (?)", bindArgs, 1, 3))
        }
    }

    @Test
    fun batchExecuteForChangedRowCountWithRangeSuccess(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(step(any<Long>())) doReturn SQL_DONE
        whenever(totalChanges(any<Long>())) doReturn 10 doReturn 12
        val bindArgs = (1..4).map { i -> arrayOf<Any?>(i) }.toTypedArray()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(2, it.executeBatchForChangedRowCount(
                "INSERT INTO Foo VALUES (?)",
                bindArgs,
                1,
                3
            ))
        }
    }

    @Test
    fun batchExecuteForChangedRowCountIterableChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(-1, it.executeBatchForChangedRowCount("INSERT INTO Foo VALUES (42)", listOf(emptyArray())))
        }
    }

    @Test
    fun batchExecuteForChangedRowCountStreamChecksDone(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(step(any<Long>())) doReturn SQL_ROW
        whenever(changes(any<Long>())) doReturn 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            assertEquals(
                -1,
                it.executeBatchForChangedRowCount(
                    "INSERT INTO Foo VALUES (42)",
                    Stream.of(emptyArray<Any?>())
                )
            )
        }
    }

    @Test
    fun releaseMemory(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.releaseMemory()
            verify(this@run, times(1)).databaseReleaseMemory(any<Long>())
        }
    }

    @Test
    fun setTransactionListenerRegistersHooks(): Unit = sqlite.run {
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            verify(this@run, times(1)).commitHook(eq(DB), eq(true), any())
        }
    }

    @Test
    fun setTransactionListenerToNullUnregistersHooks(): Unit = sqlite.run {
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            it.setTransactionListener(null)
            verify(this@run, times(1)).commitHook(eq(DB), eq(true), any())
            verify(this@run, times(1)).commitHook(eq(DB), eq(false), isNull())
        }
    }

    @Test
    fun setTransactionListenerReplacingListenerStillCallsHook(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(mock<SQLTransactionListener>())
            it.setTransactionListener(mock<SQLTransactionListener>())
            verify(this@run, times(2)).commitHook(eq(DB), eq(true), any())
            verify(this@run, never()).commitHook(eq(DB), eq(false), any())
        }
    }

    @Test
    fun closeUnregistersHooksWhenListenerSet(): Unit = sqlite.run {
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
        }
        verify(this, times(1)).commitHook(eq(DB), eq(false), isNull())
    }

    @Test
    fun closeDoesNotUnregisterHooksWhenNoListenerSet(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {}
        verify(this, never()).commitHook(any<Long>(), eq(false), any<SQLCommitListener>())
    }

    @Test
    fun nativeCommitListenerDelegatesToCommitListener(): Unit = sqlite.run {
        val commitListenerCaptor = argumentCaptor<SQLCommitListener>()
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            verify(this@run).commitHook(eq(DB), eq(true), commitListenerCaptor.capture())
            val result = commitListenerCaptor.firstValue.onCommit()
            verify(listener, times(1)).onCommit()
            assertEquals(0, result)
        }
    }

    @Test
    fun nativeCommitListenerDelegatesToRollbackListener(): Unit = sqlite.run {
        val commitListenerCaptor = argumentCaptor<SQLCommitListener>()
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            verify(this@run).commitHook(eq(DB), eq(true), commitListenerCaptor.capture())
            commitListenerCaptor.firstValue.onRollback()
            verify(listener, times(1)).onRollback()
        }
    }

    @Test
    fun nativeCommitListenerHandlesNullCommitListener(): Unit = sqlite.run {
        val commitListenerCaptor = argumentCaptor<SQLCommitListener>()
        val listener = mock<SQLTransactionListener>()
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            verify(this@run).commitHook(eq(DB), eq(true), commitListenerCaptor.capture())
            it.setTransactionListener(null)
            val result = commitListenerCaptor.firstValue.onCommit()
            commitListenerCaptor.firstValue.onRollback()
            assertEquals(0, result)
            verify(listener, never()).onCommit()
            verify(listener, never()).onRollback()
        }
    }

    @Test
    fun nativeCommitListenerIsClearedWhenUnregistrationFails(): Unit = sqlite.run {
        val commitListenerCaptor = argumentCaptor<SQLCommitListener>()
        val listener = mock<SQLTransactionListener>()
        val cleanupFailure = IllegalStateException("cleanup failed")
        var failUnregistration = false
        whenever(commitHook(any<DatabaseHandle>(), eq(false), isNull())) doAnswer {
            if (failUnregistration) {
                failUnregistration = false
                throw cleanupFailure
            }
            commitHook((it.arguments[0] as DatabaseHandle).pointer, false, null)
        }
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.setTransactionListener(listener)
            verify(this@run).commitHook(eq(DB), eq(true), commitListenerCaptor.capture())
            failUnregistration = true

            assertSame(cleanupFailure, assertFailsWith { it.setTransactionListener(null) })
            commitListenerCaptor.firstValue.onCommit()
            commitListenerCaptor.firstValue.onRollback()

            verify(listener, never()).onCommit()
            verify(listener, never()).onRollback()
        }
    }

    @Test
    fun databaseConfig(): Unit = sqlite.run {
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            it.databaseConfig(1010, 1)
            verify(this@run, times(1)).databaseConfig(eq(DB), eq(1010), eq(1))
        }
    }

    @Test
    fun executeForForwardCursorStreamsRows(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        var stepCount = 0
        whenever(step(any<Long>())) doAnswer { if (stepCount++ < 2) { SQL_ROW } else { SQL_DONE } }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnType(any<Long>(), any<Int>())) doReturn ColumnType.INTEGER.sqlDataType
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        whenever(columnInt64(any<Long>(), any<Int>())) doReturn 99L
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            val cursor = it.executeForForwardCursor("SELECT * FROM Foo", emptyArray())
            assertTrue(cursor.moveToNext())
            assertEquals(99L, cursor.getLong(0))
            assertTrue(cursor.moveToNext())
            assertFalse(cursor.moveToNext())
            cursor.close()
        }
    }

    @Test
    fun executeForForwardCursorReleasesStatementOnClose(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            val cursor = it.executeForForwardCursor("SELECT * FROM Foo", emptyArray())
            cursor.close()
            verify(this@run, times(1)).resetAndClearBindings(eq(43L))
        }
    }

    @Test
    fun overlappingSameSqlForwardCursorsReleaseExclusiveStatementAndReuseCachedStatement(): Unit = sqlite.run {
        var nextStatement = 43L
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = nextStatement++
            SQL_OK
        }
        whenever(bindParameterCount(any<Long>())) doReturn 1
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "value"
        val sql = "SELECT ?"

        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            val first = connection.executeForForwardCursor(sql, arrayOf(1))
            val second = connection.executeForForwardCursor(sql, arrayOf(2))
            first.close()
            second.close()

            connection.executeForForwardCursor(sql, arrayOf(3)).close()

            verify(this, times(2)).prepareV2(any<Long>(), eq(sql), any<LongArray>())
            verify(this).bindInt(eq(StatementHandle(43L)), eq(1), eq(1))
            verify(this).bindInt(eq(StatementHandle(44L)), eq(1), eq(2))
            verify(this).bindInt(eq(StatementHandle(43L)), eq(1), eq(3))
            verify(this).finalize(eq(44L))
            verify(this, never()).finalize(eq(43L))
        }
        verify(this).finalize(eq(43L))
    }

    @Test
    fun executeForForwardCursorInvokesAdditionalOnClose(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        var additionalClosed = false
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            val cursor = it.executeForForwardCursor("SELECT * FROM Foo", emptyArray()) {
                additionalClosed = true
            }
            assertFalse(additionalClosed)
            cursor.close()
            assertTrue(additionalClosed)
        }
    }

    @Test
    fun executeForForwardCursorCloseIsIdempotent(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        var closeCount = 0
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            val cursor = it.executeForForwardCursor("SELECT * FROM Foo", emptyArray()) {
                closeCount++
            }
            cursor.close()
            cursor.close()
            assertEquals(1, closeCount)
        }
    }

    @Test
    fun executeForForwardCursorStatementSurvivesCacheEviction(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        val pointers = mutableMapOf<String, Long>()
        var nextPointer = 100L
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            val sql = it.arguments[1] as String
            val pointer = pointers.getOrPut(sql) { nextPointer++ }
            (it.arguments[2] as LongArray)[0] = pointer
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        whenever(step(any<Long>())) doReturn SQL_DONE
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use {
            val cursor = it.executeForForwardCursor("SELECT * FROM Foo", emptyArray())
            val cursorStatementPointer = pointers.getValue("SELECT * FROM Foo")
            repeat(databaseConfiguration.maxSqlCacheSize) { index ->
                it.execute("SELECT $index", emptyArray())
            }
            verify(this@run, never()).finalize(eq(cursorStatementPointer))
            assertFalse(cursor.moveToNext())
            verify(this@run, times(1)).finalize(eq(cursorStatementPointer))
            cursor.close()
            verify(this@run, times(1)).finalize(eq(cursorStatementPointer))
        }
    }

    @Test
    fun executeForCursorWindowUsesNativeWindowWhenEnabled(): Unit = sqlite.run {
        whenever(capabilities) doReturn PlatformCapabilities(useNativeCursorWindow = true)
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(fillCursorWindow(any<StatementHandle>(), any(), any(), any(), any())) doAnswer {
            ByteBuffer.allocate(2 * Int.SIZE_BYTES).apply { putInt(0, 0); putInt(Int.SIZE_BYTES, 0) }
        }
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ).use { connection ->
            connection.executeForCursorWindow("SELECT * FROM Foo", emptyArray()).window.use {
                assertTrue(it is NativeCursorWindow)
            }
        }
    }

    @Test
    fun executeForCursorWindowUsesSimpleWindowWhenDisabled(): Unit = sqlite.run {
        whenever(capabilities) doReturn PlatformCapabilities(useNativeCursorWindow = false)
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        whenever(columnType(any<Long>(), any<Int>())) doReturn ColumnType.INTEGER.sqlDataType
        whenever(columnInt64(any<Long>(), any<Int>())) doReturn 42L
        var remainingRows = 1
        whenever(step(any<Long>())) doAnswer { if (remainingRows-- > 0) SQL_ROW else SQL_DONE }
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ).use { connection ->
            val page = connection.executeForCursorWindow("SELECT * FROM Foo", emptyArray())
            assertEquals(1, page.count)
            assertTrue(page.window is SimpleCursorWindow)
            assertEquals(1, page.window.numberOfRows())
            assertEquals(42L, page.window.getLong(0, 0))
            page.window.close()
        }
        verify(this@run, never()).fillCursorWindow(any<StatementHandle>(), any(), any(), any(), any())
    }

    @Test
    fun executeForCursorWindowRejectsOversizedBlobBeforeCopyingIt(): Unit = sqlite.run {
        whenever(capabilities) doReturn PlatformCapabilities(useNativeCursorWindow = false)
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "value"
        whenever(columnType(any<Long>(), any<Int>())) doReturn ColumnType.BLOB.sqlDataType
        whenever(columnBytes(any<StatementHandle>(), any<Int>())) doReturn 256
        whenever(step(any<Long>())) doReturn SQL_ROW

        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            assertFailsWith<IllegalStateException> {
                connection.executeForCursorWindow(
                    "SELECT value FROM oversized",
                    emptyArray(),
                    windowByteSize = 128
                )
            }
        }

        verify(this@run).columnBytes(any<StatementHandle>(), eq(0))
        verify(this@run, never()).columnBlob(any<StatementHandle>(), any<Int>())
    }

    private fun SQLite.stubRowsForCursorWindow(rowCount: Int) {
        whenever(capabilities) doReturn PlatformCapabilities(useNativeCursorWindow = false)
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            0
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            0
        }
        whenever(columnCount(any<Long>())) doReturn 1
        whenever(columnName(any<Long>(), any<Int>())) doReturn "id"
        whenever(columnType(any<Long>(), any<Int>())) doReturn ColumnType.INTEGER.sqlDataType
        var row = -1
        whenever(step(any<Long>())) doAnswer { if (++row < rowCount) SQL_ROW else SQL_DONE }
        whenever(columnInt64(any<Long>(), any<Int>())) doAnswer { row.toLong() }
    }

    @Test
    fun executeForCursorWindowCountsEveryRowWhileStoringOnlyTheWindow(): Unit = sqlite.run {
        stubRowsForCursorWindow(rowCount = 10)
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ).use { connection ->
            val page = connection.executeForCursorWindow("SELECT * FROM Foo", emptyArray(), 3, 4, true)
            assertEquals(10, page.count)
            assertEquals(3, page.startPosition)
            assertEquals(4, page.window.numberOfRows())
            assertEquals(3L, page.window.getLong(0, 0))
            assertEquals(6L, page.window.getLong(3, 0))
            page.window.close()
        }
    }

    @Test
    fun executeForCursorWindowStopsEarlyWhenNotCountingAllRows(): Unit = sqlite.run {
        stubRowsForCursorWindow(rowCount = 10)
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ).use { connection ->
            val page = connection.executeForCursorWindow("SELECT * FROM Foo", emptyArray(), 2, 3, false)
            assertEquals(3, page.window.numberOfRows())
            assertEquals(2L, page.window.getLong(0, 0))
            assertEquals(4L, page.window.getLong(2, 0))
            page.window.close()
        }
        verify(this@run, times(5)).step(any<Long>())
    }

    @Test
    fun executeForCursorWindowAcceptsParameterRow(): Unit = sqlite.run {
        stubRowsForCursorWindow(rowCount = 1)
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            connection.executeForCursorWindow(
                "SELECT * FROM Foo",
                ParameterRow(0)
            ).page.window.close()
        }
    }

    @Test
    fun parameterRowForwardCursorReleasesStatementWhenBindingFails(): Unit = sqlite.run {
        whenever(openV2(any(), any(), any())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 42L
            SQL_OK
        }
        whenever(prepareV2(any<Long>(), any<String>(), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = 43L
            SQL_OK
        }
        val row = ParameterRow(0)
        whenever(bindRow(any<StatementHandle>(), same(row), any())) doThrow IllegalStateException("bind failed")
        SQLConnection("file::memory:", this, databaseConfiguration, 0, CommonThreadLocalRandom, null).use { connection ->
            assertFailsWith<IllegalStateException> {
                connection.executeForForwardCursor("SELECT 1", row)
            }
        }
        verify(this@run).resetAndClearBindings(StatementHandle(43L))
    }

    @Test
    fun executeForCursorWindowStepsEveryRowWhenCountingAllRows(): Unit = sqlite.run {
        stubRowsForCursorWindow(rowCount = 10)
        SQLConnection(
            "file::memory:",
            this,
            databaseConfiguration,
            0,
            CommonThreadLocalRandom,
            null
        ).use { connection ->
            connection.executeForCursorWindow("SELECT * FROM Foo", emptyArray(), 0, 3, true).window.close()
        }
        verify(this@run, times(11)).step(any<Long>())
    }

    private fun SQLite.stubMigration(status: SQLCode) {
        whenever(prepareV2(any<DatabaseHandle>(), eq("PRAGMA cipher_migrate"), any<LongArray>())) doAnswer {
            (it.arguments[2] as LongArray)[0] = MIGRATION_STATEMENT
            SQL_OK
        }
        whenever(step(any<StatementHandle>())) doReturn SQL_ROW
        whenever(columnInt(any<StatementHandle>(), eq(0))) doReturn status
    }

    private companion object {
        const val DB = 1L
        const val JOURNAL_STATEMENT = 2L
        const val MIGRATION_STATEMENT = 3L
    }
}
