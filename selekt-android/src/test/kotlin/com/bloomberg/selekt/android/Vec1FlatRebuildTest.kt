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

import kotlin.test.assertEquals
import kotlin.test.assertFails
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

internal class Vec1FlatRebuildTest {
    private val database = SQLiteDatabase.createInMemoryDatabase()

    @BeforeEach
    fun setUp() {
        database.exec("CREATE VIRTUAL TABLE vectors USING vec1(vector, tag)")
        database.exec("INSERT INTO vectors(rowid,vector,tag) VALUES(1,vec1_from_json('[1,2]'),'first')")
        database.exec("INSERT INTO vectors(rowid,vector,tag) VALUES(2,vec1_from_json('[3,4]'),'second')")
        rebuild("flat")
    }

    @AfterEach
    fun tearDown() {
        database.close()
    }

    @Test
    fun noArgumentRebuildPreservesVectorsAndMetadata() {
        repeat(2) {
            database.exec("INSERT INTO vectors(cmd) VALUES('rebuild')")
            assertContents()
        }
    }

    @Test
    fun explicitReplacementStillPreservesVectors() {
        rebuild("flat")
        assertContents()
        rebuild("none")
        assertContents()
    }

    @Test
    fun failedReplacementLeavesFlatIndexUsable() {
        assertFails {
            database.exec("INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"unknown\"}')")
        }
        assertContents()
        database.exec("INSERT INTO vectors(cmd) VALUES('rebuild')")
        assertContents()
    }

    private fun rebuild(index: String) = database.exec(
        "INSERT INTO vectors(cmd,arg) VALUES('rebuild',?)", arrayOf("{\"index\":\"$index\"}")
    )

    private fun assertContents() {
        database.query("SELECT vec1_to_json(vector),tag FROM vectors ORDER BY rowid", emptyArray()).use { cursor ->
            val rows = buildList {
                while (cursor.moveToNext()) {
                    add(cursor.getString(0) to cursor.getString(1))
                }
            }
            assertEquals(listOf("[1,2]" to "first", "[3,4]" to "second"), rows)
        }
        database.query(
            "SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[1,2]') AND arg=1", emptyArray()
        ).use { cursor ->
            assertEquals(true, cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
        }
    }
}
