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

import com.bloomberg.selekt.pools.TieredObjectPool
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class SQLSessionTransactionLeaseTest {
    private val reader = mock<CloseableSQLExecutor> {
        on { prepareForRawStatement(any()) } doReturn mock()
    }
    private val writer = mock<CloseableSQLExecutor> {
        on { isPrimary } doReturn true
        on { prepareForRawStatement(any()) } doReturn mock()
    }
    private val pool = mock<TieredObjectPool<String, CloseableSQLExecutor>> {
        on { hasSecondaryPool } doReturn true
        on { borrowObject(any<String>()) } doReturn reader
        on { borrowSecondaryObject(any<String>()) } doReturn reader
        on { borrowPrimaryObject() } doReturn writer
    }
    private val session = SQLSession(pool)

    @Test
    fun writerYieldRejectsExactlyOneAdditionalLeaseWithoutASeparateReader() {
        session.beginImmediateTransaction()
        assertTrue(session.yieldTransaction())
        val statement = SQLRawStatement.prepare(session, "SELECT 1")

        assertFailsWith<IllegalStateException> { session.yieldTransaction() }

        verify(writer).executeWithRetry("END")
        verify(pool).returnObject(writer)
        statement.close()
        assertTrue(session.yieldTransaction())
        session.endTransaction()
        verify(pool, times(3)).returnObject(writer)
        verify(pool, never()).borrowObject(any<String>())
        verify(pool, never()).borrowSecondaryObject(any<String>())
        assertFalse(session.inTransaction)
        assertFalse(session.hasObject)
    }

    @Test
    fun nestedWriterYieldChecksOnlyLeasesOnItsExecutor() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        session.beginImmediateTransaction()
        session.beginImmediateTransaction()
        val transactionRead = SQLRawStatement.prepare(session, "SELECT 2")

        assertFailsWith<IllegalStateException> { session.yieldTransaction() }
        verify(writer, never()).executeWithRetry("END")
        transactionRead.close()
        assertTrue(session.yieldTransaction())

        session.execute(false) { assertSame(writer, it) }
        verify(writer, times(2)).executeWithRetry(SQLiteTransactionMode.IMMEDIATE.sql)
        verify(writer, times(2)).execute("SAVEPOINT sp_auto_0")
        verify(writer).executeWithRetry("END")
        verify(pool, never()).returnObject(reader)
        session.endTransaction()
        assertTrue(session.inTransaction)
        session.endTransaction()
        assertFalse(session.inTransaction)
        session.execute(false) { assertSame(reader, it) }
        verify(pool, times(2)).returnObject(writer)
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun readOnlyTransactionPinsReaderAfterWriterRoundTrip() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        SQLRawStatement.prepare(session, "UPDATE target SET value = 1").close()
        session.beginReadOnlyTransaction()
        session.beginImmediateTransaction()

        session.execute(true) { assertSame(reader, it) }
        assertFailsWith<IllegalStateException> { session.yieldTransaction() }
        olderReader.close()
        assertTrue(session.yieldTransaction())
        session.execute(true) { assertSame(reader, it) }

        verify(pool).borrowPrimaryObject()
        verify(pool).returnObject(writer)
        verify(reader, times(2)).executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)
        verify(reader, times(2)).execute("SAVEPOINT sp_auto_0")
        session.endTransaction()
        session.endTransaction()
        verify(pool, times(2)).returnObject(reader)
        assertFalse(session.inTransaction)
        assertFalse(session.hasObject)
    }

    @Test
    fun readOnlyTransactionOnRetainedWriterYieldsBackToWriter() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")
        session.beginReadOnlyTransaction()
        writeStatement.close()

        assertTrue(session.yieldTransaction())
        session.execute(false) { assertSame(writer, it) }
        session.execute(true) { assertSame(writer, it) }

        verify(pool, times(2)).borrowPrimaryObject()
        verify(pool, never()).borrowSecondaryObject(any<String>())
        verify(pool, never()).returnObject(reader)
        verify(writer, times(2)).executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)
        session.endTransaction()
        session.execute(false) { assertSame(reader, it) }
        verify(pool, times(2)).returnObject(writer)
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun failedWriterBeginReleasesOnlyTheWriter() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        val failure = IllegalStateException("begin failed")
        whenever(writer.executeWithRetry(SQLiteTransactionMode.IMMEDIATE.sql)) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { session.beginImmediateTransaction() })

        assertFalse(session.inTransaction)
        session.execute(false) { assertSame(reader, it) }
        verify(pool).returnObject(writer)
        verify(pool, never()).returnObject(reader)
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun failedReadOnlyBeginPreservesReaderAfterWriterRoundTrip() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        SQLRawStatement.prepare(session, "UPDATE target SET value = 1").close()
        val failure = IllegalStateException("begin failed")
        whenever(reader.executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { session.beginReadOnlyTransaction() })

        assertFalse(session.inTransaction)
        session.execute(false) { assertSame(reader, it) }
        verify(pool).borrowPrimaryObject()
        verify(pool).returnObject(writer)
        verify(pool, never()).returnObject(reader)
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun failedWriterCommitReleasesOnlyTheTransactionLease() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        session.beginImmediateTransaction()
        session.setTransactionSuccessful()
        val failure = IllegalStateException("commit failed")
        whenever(writer.executeWithRetry("END")) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { session.endTransaction() })

        assertFalse(session.inTransaction)
        session.execute(false) { assertSame(reader, it) }
        verify(writer).execute("ROLLBACK")
        verify(pool).returnObject(writer)
        verify(pool, never()).returnObject(reader)
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }
}
