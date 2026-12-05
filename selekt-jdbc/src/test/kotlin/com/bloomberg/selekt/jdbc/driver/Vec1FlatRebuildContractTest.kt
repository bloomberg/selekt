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

import java.nio.file.Path
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertFails
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class Vec1FlatRebuildContractTest {
    @TempDir
    lateinit var directory: Path
    private lateinit var source: SelektDataSource
    private lateinit var database: Connection

    @BeforeEach
    fun setUp() {
        open()
        database.exec("CREATE VIRTUAL TABLE vectors USING vec1(vector, tag)")
        database.exec("INSERT INTO vectors(rowid,vector,tag) VALUES(1,vec1_from_json('[1,2]'),'first')")
        database.exec("INSERT INTO vectors(rowid,vector,tag) VALUES(2,vec1_from_json('[3,4]'),'second')")
        rebuild("flat")
    }

    @AfterEach
    fun tearDown() = close()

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

    @Test
    fun noArgumentRebuildPreservesVectorsAfterReopen() {
        close()
        open()
        database.exec("INSERT INTO vectors(cmd) VALUES('rebuild')")
        assertContents()
    }

    private fun open() {
        source = SelektDataSource().apply { databasePath = directory.resolve("vectors.db").toString() }
        database = source.connection
    }

    private fun close() {
        try {
            database.close()
        } finally {
            source.close()
        }
    }

    private fun rebuild(index: String) = database.exec(
        "INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"$index\"}')"
    )

    private fun assertContents() {
        database.createStatement().use { statement ->
            statement.executeQuery("SELECT vec1_to_json(vector),tag FROM vectors ORDER BY rowid").use { rows ->
                assertEquals(listOf("[1,2]" to "first", "[3,4]" to "second"), buildList {
                    while (rows.next()) add(rows.getString(1) to rows.getString(2))
                })
            }
            statement.executeQuery(
                "SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[1,2]') AND arg=1"
            ).use { rows ->
                check(rows.next())
                assertEquals(1L, rows.getLong(1))
            }
        }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.executeUpdate(sql) }
}
