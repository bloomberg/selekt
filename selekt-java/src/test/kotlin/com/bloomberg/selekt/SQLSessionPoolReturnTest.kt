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

import com.bloomberg.selekt.pools.CommonObjectPool
import com.bloomberg.selekt.pools.IObjectFactory
import com.bloomberg.selekt.pools.PoolConfiguration
import com.bloomberg.selekt.pools.SingleObjectPool
import com.bloomberg.selekt.pools.TieredObjectPool
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

internal class SQLSessionPoolReturnTest {
    @Test
    fun primaryDestructionFailureDoesNotRepeatPoolReturn() = assertDestructionFailure(primary = true)

    @Test
    fun readerDestructionFailureDoesNotRepeatPoolReturn() = assertDestructionFailure(primary = false)

    private fun assertDestructionFailure(primary: Boolean) {
        val executor = mock<CloseableSQLExecutor> {
            on { isPrimary } doReturn primary
            on { prepareForRawStatement(any()) } doReturn mock()
        }
        var tag = false
        whenever(executor.tag) doAnswer { tag }
        doAnswer {
            tag = it.getArgument(0)
            null
        }.whenever(executor).tag = any()
        val factory = mock<IObjectFactory<CloseableSQLExecutor>> {
            on { makeObject() } doReturn executor
            on { makePrimaryObject() } doReturn executor
        }
        val failure = IllegalStateException("destruction failed")
        whenever(factory.destroyObject(executor)) doAnswer { throw failure }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val primaryPool = SingleObjectPool<String, CloseableSQLExecutor>(factory, scheduler, 0L, -1L)
            val readerPool = CommonObjectPool(factory, scheduler, PoolConfiguration(0L, -1L, 1), primaryPool)
            spy(TieredObjectPool(primaryPool, readerPool)).use { pool ->
                val session = SQLSession(pool)
                val sql = if (primary) { "UPDATE target SET value = 1" } else { "SELECT 1" }
                val statement = SQLRawStatement.prepare(session, sql)
                pool.close()

                assertSame(failure, assertFailsWith<IllegalStateException> { statement.close() })
                assertFalse(session.hasObject)
                verify(executor).onReturned()
                verify(pool).returnObject(executor)
                verify(factory).destroyObject(executor)

                statement.close()

                verify(executor).onReturned()
                verify(pool).returnObject(executor)
                verify(pool, never()).discardObject(executor)
                verify(factory).destroyObject(executor)
                assertFailsWith<IllegalStateException> { session.execute(primary) { } }
                assertFalse(session.hasObject)
            }
        } finally {
            scheduler.shutdownNow()
        }
    }
}
