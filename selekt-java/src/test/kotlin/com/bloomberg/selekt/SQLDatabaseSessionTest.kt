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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class SQLDatabaseSessionTest {
    @Test
    fun `read only session retains and releases a reader without claiming the writer`() {
        val transitions = mutableListOf<Boolean>()
        val fixture = SessionFixture(secondary = true, transactionChanged = { transitions += it })
        fixture.session.beginReadOnlyTransaction()
        fixture.sqlSession.setSavepoint("nested")

        fixture.session.close()

        assertFalse(fixture.sqlSession.inTransaction)
        assertTrue(transitions.isEmpty())
        verify(fixture.pool, never()).borrowPrimaryObject()
        verify(fixture.executor).execute("ROLLBACK")
        verify(fixture.pool).returnObject(fixture.executor)
    }

    @Test
    fun `failed reader begin clears state and returns the reader`() {
        val fixture = SessionFixture(secondary = true)
        val failure = IllegalStateException("reader begin failed")
        whenever(fixture.executor.executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.session.beginReadOnlyTransaction() })

        assertFalse(fixture.sqlSession.inTransaction)
        verify(fixture.pool).returnObject(fixture.executor)
        fixture.session.close()
        verify(fixture.pool, times(1)).returnObject(fixture.executor)
    }

    @Test
    fun `read only single connection transaction claims the primary`() {
        val transitions = mutableListOf<Boolean>()
        val fixture = SessionFixture(transactionChanged = { transitions += it })
        fixture.session.beginReadOnlyTransaction()

        fixture.session.close()

        assertEquals(listOf(true, false), transitions)
        verify(fixture.pool).borrowPrimaryObject()
        verify(fixture.pool).returnObject(fixture.executor)
    }

    @Test
    fun `read only begin and yield preserve an already retained primary even when readers exist`() {
        val transitions = mutableListOf<Boolean>()
        val fixture = SessionFixture(secondary = true, transactionChanged = { transitions += it })
        whenever(fixture.executor.isPrimary) doReturn true
        fixture.sqlSession.execute(primary = true) {
            assertSame(fixture.executor, it)
            fixture.session.beginReadOnlyTransaction()
        }
        assertEquals(listOf(true), transitions)
        verify(fixture.pool, never()).returnObject(fixture.executor)

        assertTrue(fixture.sqlSession.yieldTransaction())

        assertTrue(fixture.sqlSession.inTransaction)
        assertEquals(listOf(true, false, true), transitions)
        fixture.session.close()
        assertEquals(listOf(true, false, true, false), transitions)
        verify(fixture.pool, times(2)).borrowPrimaryObject()
        verify(fixture.pool, never()).borrowSecondaryObject(any<String>())
        verify(fixture.executor, times(2)).executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)
        verify(fixture.pool, times(2)).returnObject(fixture.executor)
    }

    @Test
    fun `yielding a read only single connection transaction restores primary ownership and savepoints`() {
        assertReadOnlyYield(secondary = false)
    }

    @Test
    fun `yielding a read only reader transaction restores its reader and savepoints without claiming the writer`() {
        assertReadOnlyYield(secondary = true)
    }

    @Test
    fun `active state delegates to database`() {
        val sqlSession = mock<SQLSession>()
        val database = mock<SQLDatabase> {
            whenever(it.isSessionActive(sqlSession)) doReturn false
        }
        val session = SQLDatabaseSession(database, sqlSession)

        assertFalse(session.isActiveOnCurrentThread)
        whenever(database.isSessionActive(sqlSession)) doReturn true
        assertTrue(session.isActiveOnCurrentThread)
    }

    @Test
    fun `close rolls back every nested transaction and returns the writer`() {
        val fixture = SessionFixture()
        fixture.sqlSession.beginImmediateTransaction()
        fixture.sqlSession.beginImmediateTransaction()
        fixture.sqlSession.beginImmediateTransaction()

        fixture.session.close()

        assertFalse(fixture.sqlSession.inTransaction)
        verify(fixture.executor).execute("ROLLBACK")
        verify(fixture.pool).returnObject(fixture.executor)
        verify(fixture.database).release()
    }

    @Test
    fun `close rolls back an outer transaction marked successful`() {
        val fixture = SessionFixture()
        fixture.sqlSession.beginImmediateTransaction()
        fixture.sqlSession.setTransactionSuccessful()

        fixture.session.close()

        assertFalse(fixture.sqlSession.inTransaction)
        verify(fixture.executor).execute("ROLLBACK")
        verify(fixture.executor, never()).executeWithRetry("END")
        verify(fixture.pool).returnObject(fixture.executor)
    }

    @Test
    fun `close without a transaction is idempotent and never borrows a connection`() {
        val fixture = SessionFixture()

        fixture.session.close()
        fixture.session.close()

        verify(fixture.pool, never()).borrowPrimaryObject()
        verify(fixture.database).release()
        assertFailsWith<IllegalStateException> { fixture.session.execute { } }
    }

    @Test
    fun `repeated close rolls back and releases only once`() {
        val fixture = SessionFixture()
        fixture.sqlSession.beginImmediateTransaction()

        fixture.session.close()
        fixture.session.close()

        verify(fixture.executor).execute("ROLLBACK")
        verify(fixture.pool).returnObject(fixture.executor)
        verify(fixture.database).release()
    }

    @Test
    fun `listener cleanup failure still clears transaction and releases the writer and database`() {
        val fixture = SessionFixture(useNativeListeners = true)
        fixture.sqlSession.beginImmediateTransactionWithListener(mock())
        val failure = IllegalStateException("listener cleanup failed")
        whenever(fixture.executor.setTransactionListener(isNull())) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.session.close() })

        assertFalse(fixture.sqlSession.inTransaction)
        verify(fixture.executor).execute("ROLLBACK")
        verify(fixture.pool).returnObject(fixture.executor)
        verify(fixture.database).release()
        fixture.session.close()
        verify(fixture.database, times(1)).release()
    }

    @Test
    fun `failed writer return discards it after clearing native listeners`() {
        val fixture = SessionFixture(useNativeListeners = true)
        fixture.sqlSession.beginImmediateTransactionWithListener(mock())
        val failure = IllegalStateException("writer rollback failed")
        whenever(fixture.executor.onReturned()) doAnswer { throw failure }

        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.session.close() })

        assertFalse(fixture.sqlSession.inTransaction)
        verify(fixture.executor).setTransactionListener(null)
        verify(fixture.pool).discardObject(fixture.executor)
        verify(fixture.pool, never()).returnObject(fixture.executor)
        verify(fixture.database).release()
    }

    private fun assertReadOnlyYield(secondary: Boolean) {
        val transitions = mutableListOf<Boolean>()
        val fixture = SessionFixture(secondary = secondary, transactionChanged = { transitions += it })
        fixture.session.beginReadOnlyTransaction()
        fixture.sqlSession.setSavepoint("nested")

        assertTrue(fixture.sqlSession.yieldTransaction())

        assertTrue(fixture.sqlSession.inTransaction)
        fixture.sqlSession.rollbackToSavepoint("nested")
        assertEquals(if (secondary) emptyList() else listOf(true, false, true), transitions)
        fixture.session.close()
        assertFalse(fixture.sqlSession.inTransaction)
        assertEquals(if (secondary) emptyList() else listOf(true, false, true, false), transitions)
        verify(fixture.executor, times(2)).executeWithRetry(SQLiteTransactionMode.DEFERRED.sql)
        verify(fixture.executor).executeWithRetry("END")
        verify(fixture.executor).execute("ROLLBACK TO nested")
        verify(fixture.pool, times(2)).returnObject(fixture.executor)
        if (secondary) {
            verify(fixture.pool, never()).borrowPrimaryObject()
            verify(fixture.pool, times(2)).borrowSecondaryObject(any<String>())
        } else {
            verify(fixture.pool, times(2)).borrowPrimaryObject()
            verify(fixture.pool, never()).borrowSecondaryObject(any<String>())
        }
    }

    @Suppress("UseDataClass") // Each fixture owns distinct mocks and mutable session state.
    private class SessionFixture(
        useNativeListeners: Boolean = false,
        secondary: Boolean = false,
        transactionChanged: (Boolean) -> Unit = {}
    ) {
        val executor = mock<CloseableSQLExecutor> {
            on { isPrimary } doReturn !secondary
        }
        val pool = mock<TieredObjectPool<String, CloseableSQLExecutor>> {
            on { borrowPrimaryObject() } doReturn executor
            on { hasSecondaryPool } doReturn secondary
            on { borrowSecondaryObject(any<String>()) } doReturn executor
        }
        val sqlSession = SQLSession(pool, useNativeListeners, onTransactionStateChanged = transactionChanged)
        val database = mock<SQLDatabase>()
        val session = SQLDatabaseSession(database, sqlSession)

        init {
            whenever(database.withSession(eq(sqlSession), any<SQLDatabase.() -> Unit>())) doAnswer {
                it.getArgument<SQLDatabase.() -> Unit>(1).invoke(database)
            }
        }
    }
}
