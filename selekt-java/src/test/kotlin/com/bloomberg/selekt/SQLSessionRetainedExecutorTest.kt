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
import java.io.Closeable
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

internal class SQLSessionRetainedExecutorTest {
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
    fun failedWriterPreparationReleasesOnlyItsExecutor() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        val sql = "UPDATE target SET value = 1"
        val failure = IllegalStateException("prepare failed")
        whenever(writer.prepareForRawStatement(sql)) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { SQLRawStatement.prepare(session, sql) })

        verify(writer).onReturned()
        verify(pool).returnObject(writer)
        verify(pool, never()).returnObject(reader)
        session.execute(false) { assertSame(reader, it) }
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun additionalReadLeasesReuseOneReaderAndThePrimary() {
        val unusedReader = mock<CloseableSQLExecutor>()
        whenever(pool.borrowSecondaryObject(any<String>())).thenReturn(reader, unusedReader)
        whenever(pool.borrowObject(any<String>())) doReturn unusedReader
        val cursor = openReaderCursor()
        val firstRead = SQLRawStatement.prepare(session, "SELECT 1")
        val secondRead = SQLRawStatement.prepare(session, "SELECT 2")
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")
        val readOnWriter = SQLRawStatement.prepare(session, "SELECT 3")

        session.execute(false) { assertSame(writer, it) }
        readOnWriter.close()
        writeStatement.close()
        session.execute(false) { assertSame(reader, it) }
        firstRead.close()
        secondRead.close()
        cursor.close()

        verify(pool).borrowSecondaryObject(any<String>())
        verify(pool, never()).borrowObject(any<String>())
        verify(pool).borrowPrimaryObject()
        verify(pool).returnObject(reader)
        verify(pool).returnObject(writer)
        verifyNoInteractions(unusedReader)
        assertFalse(session.hasObject)
    }

    @Test
    fun readsReuseRetainedWriterThenReturnToOlderReader() {
        val readStatement = SQLRawStatement.prepare(session, "SELECT 1")
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")

        session.execute(false, "SELECT 2") { assertSame(writer, it) }
        writeStatement.close()

        verify(pool).returnObject(writer)
        verify(pool, never()).returnObject(reader)
        session.execute(false, "SELECT 3") { assertSame(reader, it) }
        readStatement.close()
        verify(pool).returnObject(reader)
        verify(reader).onBorrowed()
        verify(writer).onBorrowed()
    }

    @Test
    fun closingOlderCursorPreservesRetainedWriter() {
        val cursor = openReaderCursor()
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")

        cursor.close()
        cursor.close()

        verify(pool).returnObject(reader)
        verify(pool, never()).returnObject(writer)
        session.execute(false) { assertSame(writer, it) }
        writeStatement.close()
        verify(pool).returnObject(writer)
        verify(reader).onReturned()
        verify(writer).onReturned()
    }

    @Test
    fun closingOlderCursorPreservesTransactionWriter() {
        val cursor = openReaderCursor()
        session.beginImmediateTransaction()

        session.execute(false) { assertSame(writer, it) }
        cursor.close()
        session.execute(false) { assertSame(writer, it) }

        verify(pool, never()).returnObject(writer)
        session.endTransaction()
        verify(writer).execute("ROLLBACK")
        verify(pool).returnObject(reader)
        verify(pool).returnObject(writer)
    }

    @Test
    fun readOnlyTransactionKeepsReaderForPrimaryRequests() {
        val readStatement = SQLRawStatement.prepare(session, "SELECT 1")
        session.beginReadOnlyTransaction()

        session.execute(true) { assertSame(reader, it) }
        readStatement.close()
        session.execute(false) { assertSame(reader, it) }

        verify(pool, never()).returnObject(reader)
        session.endTransaction()
        verify(reader).execute("ROLLBACK")
        verify(pool).returnObject(reader)
        verify(pool, never()).borrowPrimaryObject()
    }

    @Test
    fun failedWriterCallbackPreservesReaderAndDoesNotRepeatRelease() = assertFailedWriterReturn(callbackFails = true)

    @Test
    fun failedWriterPoolReturnPreservesReaderAndDoesNotRepeatRelease() = assertFailedWriterReturn(callbackFails = false)

    @Test
    fun failedCursorCallbackPreservesWriterAndDoesNotRepeatRelease() = assertFailedCursorReturn(callbackFails = true)

    @Test
    fun failedCursorPoolReturnPreservesWriterAndDoesNotRepeatRelease() = assertFailedCursorReturn(callbackFails = false)

    @Test
    fun successfulCursorCloseIsIsolatedFromWriterCallbackFailure() =
        assertSuccessfulCloseBeforeFailure(closeReaderFirst = true, callbackFails = true)

    @Test
    fun successfulCursorCloseIsIsolatedFromWriterPoolReturnFailure() =
        assertSuccessfulCloseBeforeFailure(closeReaderFirst = true, callbackFails = false)

    @Test
    fun successfulWriterCloseIsIsolatedFromCursorCallbackFailure() =
        assertSuccessfulCloseBeforeFailure(closeReaderFirst = false, callbackFails = true)

    @Test
    fun successfulWriterCloseIsIsolatedFromCursorPoolReturnFailure() =
        assertSuccessfulCloseBeforeFailure(closeReaderFirst = false, callbackFails = false)

    private fun assertFailedWriterReturn(callbackFails: Boolean) {
        val cursor = openReaderCursor()
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")
        val failure = IllegalStateException("return failed")
        if (callbackFails) {
            whenever(writer.onReturned()) doAnswer { throw failure }
        } else {
            whenever(pool.returnObject(writer)) doAnswer { throw failure }
        }

        assertSame(failure, assertFailsWith<IllegalStateException> { writeStatement.close() })
        verify(writer).onReturned()
        if (!callbackFails) {
            verify(pool).returnObject(writer)
        }
        session.execute(false) { assertSame(reader, it) }
        writeStatement.close()
        session.execute(false) { assertSame(reader, it) }

        verify(writer).onReturned()
        if (callbackFails) {
            verify(pool).discardObject(writer)
            verify(pool, never()).returnObject(writer)
        } else {
            verify(pool).returnObject(writer)
            verify(pool, never()).discardObject(writer)
        }
        val replacement = mock<CloseableSQLExecutor> {
            on { isPrimary } doReturn true
        }
        whenever(pool.borrowPrimaryObject()) doReturn replacement
        session.execute(true) { assertSame(replacement, it) }
        verify(pool, times(2)).borrowPrimaryObject()
        verify(pool).returnObject(replacement)
        cursor.close()
        cursor.close()
        assertFalse(session.hasObject)
        verify(reader).onReturned()
        verify(pool).returnObject(reader)
    }

    private fun assertFailedCursorReturn(callbackFails: Boolean) {
        val cursor = openReaderCursor()
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")
        val failure = IllegalStateException("return failed")
        if (callbackFails) {
            whenever(reader.onReturned()) doAnswer { throw failure }
        } else {
            whenever(pool.returnObject(reader)) doAnswer { throw failure }
        }

        assertSame(failure, assertFailsWith<IllegalStateException> { cursor.close() })
        verify(reader).onReturned()
        if (!callbackFails) {
            verify(pool).returnObject(reader)
        }
        session.execute(false) { assertSame(writer, it) }
        cursor.close()
        session.execute(false) { assertSame(writer, it) }

        verify(reader).onReturned()
        if (callbackFails) {
            verify(pool).discardObject(reader)
            verify(pool, never()).returnObject(reader)
        } else {
            verify(pool).returnObject(reader)
            verify(pool, never()).discardObject(reader)
        }
        writeStatement.close()
        writeStatement.close()
        assertFalse(session.hasObject)
        verify(writer).onReturned()
        verify(pool).returnObject(writer)
    }

    private fun assertSuccessfulCloseBeforeFailure(closeReaderFirst: Boolean, callbackFails: Boolean) {
        val cursor = openReaderCursor()
        val writeStatement = SQLRawStatement.prepare(session, "UPDATE target SET value = 1")
        val successful: Closeable = if (closeReaderFirst) { cursor } else { writeStatement }
        val failing: Closeable = if (closeReaderFirst) { writeStatement } else { cursor }
        val returnedExecutor = if (closeReaderFirst) { reader } else { writer }
        val remainingExecutor = if (closeReaderFirst) { writer } else { reader }

        successful.close()
        verify(returnedExecutor).onReturned()
        verify(pool).returnObject(returnedExecutor)
        session.execute(false) { assertSame(remainingExecutor, it) }
        val failure = IllegalStateException("return failed")
        if (callbackFails) {
            whenever(remainingExecutor.onReturned()) doAnswer { throw failure }
        } else {
            whenever(pool.returnObject(remainingExecutor)) doAnswer { throw failure }
        }

        assertSame(failure, assertFailsWith<IllegalStateException> { failing.close() })
        verify(remainingExecutor).onReturned()
        assertFalse(session.hasObject)
        successful.close()
        failing.close()
        verify(returnedExecutor).onReturned()
        verify(pool).returnObject(returnedExecutor)
        verify(remainingExecutor).onReturned()
        if (callbackFails) {
            verify(pool).discardObject(remainingExecutor)
            verify(pool, never()).returnObject(remainingExecutor)
        } else {
            verify(pool).returnObject(remainingExecutor)
            verify(pool, never()).discardObject(remainingExecutor)
        }
        val replacement = mock<CloseableSQLExecutor>()
        whenever(pool.borrowObject(any<String>())) doReturn replacement
        session.execute(false, "SELECT 4") { assertSame(replacement, it) }
        verify(pool).returnObject(replacement)
        assertFalse(session.hasObject)
    }

    private fun openReaderCursor(): ForwardCursor {
        val statement = mock<SQLPreparedStatement> {
            on { columnNames } doReturn arrayOf("value")
            on { columnMetadata } doReturn emptyArray()
        }
        whenever(reader.executeForForwardCursor(any(), any<Array<out Any?>>(), any())) doAnswer {
            ForwardCursor(statement, it.getArgument(2))
        }
        return session.executeForForwardCursor("SELECT value FROM source", emptyArray())
    }
}
