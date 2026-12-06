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

import com.bloomberg.selekt.pools.IObjectFactory
import com.bloomberg.selekt.pools.SingleObjectPool
import com.bloomberg.selekt.pools.TieredObjectPool
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class SQLSessionBorrowFailureTest {
    private val reader = mock<CloseableSQLExecutor> {
        on { prepareForRawStatement(any()) } doReturn mock()
    }
    private val writer = mock<CloseableSQLExecutor> {
        on { isPrimary } doReturn true
    }
    private val pool = mock<TieredObjectPool<String, CloseableSQLExecutor>> {
        on { borrowObject(any<String>()) } doReturn reader
        on { borrowPrimaryObject() } doReturn writer
    }
    private val session = SQLSession(pool)

    @Test
    fun failedPrimaryBorrowCallbackReleasesRealPoolForReplacement() {
        val replacement = mock<CloseableSQLExecutor> {
            on { isPrimary } doReturn true
        }
        val factory = mock<IObjectFactory<CloseableSQLExecutor>>()
        whenever(factory.makePrimaryObject()).thenReturn(writer, replacement)
        val failure = IllegalStateException("borrow callback failed")
        whenever(writer.onBorrowed()) doAnswer { throw failure }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            SingleObjectPool<String, CloseableSQLExecutor>(factory, scheduler, 0L, -1L, 0L).use { primaryPool ->
                val realSession = SQLSession(TieredObjectPool(primaryPool, null))

                assertSame(failure, assertFailsWith<IllegalStateException> {
                    realSession.execute(true) { error("Operation must not run") }
                })

                assertFalse(realSession.hasObject)
                verify(factory).destroyObject(writer)
                verify(writer, never()).onReturned()
                assertSame(replacement, realSession.execute(true) { it })
                assertFalse(realSession.hasObject)
                verify(replacement).onBorrowed()
                verify(replacement).onReturned()
            }
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun failedReaderBorrowCallbackDiscardsExecutorAndBorrowsReplacement() {
        val failure = IllegalStateException("borrow callback failed")
        whenever(reader.onBorrowed()) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> {
            session.execute(false, "SELECT 1") { error("Operation must not run") }
        })

        assertFalse(session.hasObject)
        verify(pool).discardObject(reader)
        verify(pool, never()).returnObject(reader)
        verify(reader, never()).onReturned()
        val replacement = mock<CloseableSQLExecutor>()
        whenever(pool.borrowObject(any<String>())) doReturn replacement
        assertSame(replacement, session.execute(false, "SELECT 2") { it })
        verify(pool).returnObject(replacement)
        assertFalse(session.hasObject)
    }

    @Test
    fun failedWriterBorrowCallbackPreservesOlderReader() {
        val olderReader = SQLRawStatement.prepare(session, "SELECT 1")
        val failure = IllegalStateException("borrow callback failed")
        whenever(writer.onBorrowed()) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> {
            session.execute(true) { error("Operation must not run") }
        })

        verify(pool).discardObject(writer)
        verify(pool, never()).returnObject(writer)
        verify(writer, never()).onReturned()
        session.execute(false) { assertSame(reader, it) }
        val replacement = mock<CloseableSQLExecutor> {
            on { isPrimary } doReturn true
        }
        whenever(pool.borrowPrimaryObject()) doReturn replacement
        session.execute(true) { assertSame(replacement, it) }
        verify(pool).returnObject(replacement)
        session.execute(false) { assertSame(reader, it) }
        olderReader.close()
        verify(pool).returnObject(reader)
        assertFalse(session.hasObject)
    }

    @Test
    fun discardFailureIsSuppressedByBorrowCallbackFailure() {
        val failure = IllegalStateException("borrow callback failed")
        val discardFailure = IllegalArgumentException("discard failed")
        whenever(writer.onBorrowed()) doAnswer { throw failure }
        whenever(pool.discardObject(writer)) doAnswer { throw discardFailure }

        assertSame(failure, assertFailsWith<IllegalStateException> {
            session.execute(true) { error("Operation must not run") }
        })

        assertEquals(listOf(discardFailure), failure.suppressed.toList())
        verify(pool).discardObject(writer)
        verify(pool, never()).returnObject(writer)
        verify(writer, never()).onReturned()
        assertFalse(session.hasObject)
    }
}
