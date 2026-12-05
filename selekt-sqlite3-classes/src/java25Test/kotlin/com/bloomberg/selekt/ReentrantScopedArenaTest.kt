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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal class ReentrantScopedArenaTest {
    private val sqlite = externalSQLiteSingleton()
    private val scopedSlabBinding = ExternalSQLite::class.java.getDeclaredField("SCOPED_SLAB").run {
        check(trySetAccessible())
        get(null) as ScopedValue<*>
    }

    @Test
    fun `callback query preserves the outer SQL tail`() {
        assertReentrantQuery("SELECT 42 /* ${"scratch ".repeat(24)} */")
    }

    @Test
    fun `callback query can grow its slab without resetting outer allocations`() {
        assertReentrantQuery("SELECT '${"x".repeat(8_192)}'")
    }

    private fun assertReentrantQuery(nestedSql: String) {
        val database = open()
        val other = open()
        try {
            assertEquals(SQL_OK, sqlite.exec(database, "CREATE TABLE probe(value INTEGER)"))
            var nestedResult = -1
            var called = false
            assertEquals(SQL_OK, sqlite.commitHook(database, true, object : SQLCommitListener {
                override fun onCommit(): Int {
                    if (!called) {
                        called = true
                        nestedResult = sqlite.exec(other, nestedSql)
                    }
                    return 0
                }

                override fun onRollback() = Unit
            }))
            sqlite.withScopedArena {
                val slab = scopedSlabBinding.get() as SlabArena
                val result = sqlite.exec(database, "INSERT INTO probe VALUES(1); INSERT INTO probe VALUES(2)")
                assertEquals(SQL_OK, nestedResult)
                assertEquals(SQL_OK, result)
                assertFalse(slab.inUse, "Outer slab lease must be released after reentry")
                assertEquals(SQL_OK, sqlite.exec(database, "INSERT INTO probe VALUES(3)"))
                assertFalse(slab.inUse, "Outer slab must remain reusable in the same scope")
            }
            sqlite.commitHook(database, false, null)
            val statement = LongArray(1)
            val query = "SELECT count(*) FROM probe"
            assertEquals(SQL_OK, sqlite.prepareV2(database, query, query.length, statement))
            try {
                assertEquals(SQL_ROW, sqlite.step(statement.single()))
                assertEquals(3, sqlite.columnInt(statement.single(), 0))
            } finally {
                sqlite.finalize(statement.single())
            }
        } finally {
            sqlite.commitHook(database, false, null)
            sqlite.closeV2(database)
            sqlite.closeV2(other)
        }
    }

    private fun open(): Long {
        val holder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(":memory:", SQL_OPEN_READWRITE_CREATE, holder))
        return holder.single()
    }

    private companion object {
        const val SQL_OPEN_READWRITE_CREATE = 6
        const val SQL_ROW = 100
    }
}
