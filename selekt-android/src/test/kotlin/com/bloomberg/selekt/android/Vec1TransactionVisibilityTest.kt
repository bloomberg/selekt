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

package com.bloomberg.selekt.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class Vec1TransactionVisibilityTest {
    private val database = SQLiteDatabase.createInMemoryDatabase()

    @BeforeEach
    fun setUp() {
        database.exec("CREATE VIRTUAL TABLE vectors USING vec1(vector, tag)")
        database.exec("INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"flat\"}')")
    }

    @AfterEach
    fun tearDown() {
        database.close()
    }

    @Test
    fun searchesSeeBufferedInsertsAndLaterWrites(): Unit = database.transact {
        insertVector(1)
        assertEquals(listOf(1L), nearestIds())
        insertVector(2)
        assertEquals(listOf(1L, 2L), nearestIds())
        exec("DELETE FROM vectors WHERE rowid=1")
        assertEquals(listOf(2L), nearestIds())
    }

    @Test
    fun searchFlushRespectsSavepointRollback(): Unit = database.transact {
        insertVector(1)
        exec("SAVEPOINT visibility")
        insertVector(2)
        assertEquals(listOf(1L, 2L), nearestIds())
        exec("ROLLBACK TO visibility")
        assertEquals(listOf(1L), nearestIds())
        exec("RELEASE visibility")
        insertVector(3)
        assertEquals(listOf(1L, 3L), nearestIds())
    }

    @Test
    fun searchFlushRespectsTransactionRollback() {
        insertVector(0)
        assertFailsWith<IllegalStateException> {
            database.transact {
                insertVector(1)
                assertEquals(listOf(0L, 1L), nearestIds())
                error("roll back the insert after searching")
            }
        }
        assertEquals(listOf(0L), nearestIds())
    }

    @Test
    fun quantizedSearchesAlsoSeeBufferedInserts() {
        // Eight codebooks, one float per code, with all centroids at zero.
        val model = ByteBuffer.allocate(24 + 8 * 256 * Float.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
            .putInt(4).putInt(1).putInt(2).putInt(8).putInt(0).putInt(1).array()
        database.exec("INSERT INTO vectors(cmd,arg) VALUES('rebuild',?)", arrayOf(model))
        database.transact {
            insertVector(1)
            assertEquals(listOf(1L), nearestIds())
            insertVector(2)
            assertEquals(listOf(1L, 2L), nearestIds().sorted())
        }
    }

    private fun insertVector(rowid: Long) = database.exec(
        "INSERT INTO vectors(rowid,vector,tag) VALUES(?,vec1_from_json('[1,2]'),?)",
        arrayOf<Any>(rowid, "tag-$rowid")
    )

    private fun nearestIds(): List<Long> = database.query(
        "SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[1,2]') AND arg=10", emptyArray()
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(cursor.getLong(0))
            }
        }
    }.sorted()
}
