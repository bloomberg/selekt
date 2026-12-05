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

import java.sql.Connection
import kotlin.test.assertEquals
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class Vec1CollationContractTest {
    private val source = SelektDataSource().apply { databasePath = ":memory:" }
    private val database = source.connection

    @BeforeEach
    fun setUp() {
        database.exec("CREATE VIRTUAL TABLE vectors USING vec1(vector, category, tag)")
        database.exec("INSERT INTO vectors VALUES(vec1_from_json('[0,0]'),0,'unmatched')")
        database.exec("INSERT INTO vectors VALUES(vec1_from_json('[1,1]'),1,'alpha')")
        database.exec("INSERT INTO vectors VALUES(vec1_from_json('[2,2]'),1,'ALPHA')")
        database.exec("INSERT INTO vectors VALUES(vec1_from_json('[3,3]'),2,'alpha ')")
    }

    @AfterEach
    fun tearDown() {
        try {
            database.close()
        } finally {
            source.close()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["none", "flat"])
    fun caseInsensitiveMetadataFiltersPreserveEveryMatch(index: String) {
        rebuild(index)
        assertEquals(listOf(2L, 3L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=10"))
        assertEquals(listOf(3L), nearest(" AND tag='ALPHA' COLLATE BINARY", " AND arg=10"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["none", "flat"])
    fun filtersRunBeforeKAndLimit(index: String) {
        rebuild(index)
        assertEquals(listOf(2L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=1"))
        assertEquals(listOf(2L), nearest(" AND tag='ALPHA' COLLATE NOCASE", limit = " LIMIT 1"))
        assertEquals(listOf(2L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=10", " LIMIT 1"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["none", "flat"])
    fun otherCollationsAndGroupedInFiltersUseSQLiteSemantics(index: String) {
        rebuild(index)
        assertEquals(listOf(2L, 4L), nearest(" AND tag='alpha' COLLATE RTRIM", " AND arg=10"))
        assertEquals(listOf(2L, 3L), nearest(
            " AND tag COLLATE NOCASE IN('ALPHA','unused') AND category=1", " AND arg=10"
        ))
        assertEquals(listOf(2L, 3L), nearest(
            " AND tag IS 'ALPHA' COLLATE NOCASE AND category IN(0,1)", " AND arg=10"
        ))
    }

    @ParameterizedTest
    @ValueSource(strings = ["none", "flat"])
    fun pendingWritesAndRollbackKeepRequestedCollation(index: String) {
        rebuild(index)
        database.autoCommit = false
        database.exec("INSERT INTO vectors VALUES(vec1_from_json('[0.5,0.5]'),1,'AlPhA')")
        assertEquals(listOf(2L, 3L, 5L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=10"))
        assertEquals(listOf(5L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=1"))
        database.rollback()
        assertEquals(listOf(2L, 3L), nearest(" AND tag='ALPHA' COLLATE NOCASE", " AND arg=10"))
    }

    private fun rebuild(index: String) = database.exec(
        "INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"$index\"}')"
    )

    private fun nearest(filters: String, constraints: String = "", limit: String = ""): List<Long> =
        database.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[0,0]')$filters$constraints$limit"
            ).use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) }.sorted() }
        }

    private fun Connection.exec(sql: String) = createStatement().use { it.executeUpdate(sql) }
}
