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
import kotlin.test.assertFails
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class Vec1LimitContractTest {
    private val source = SelektDataSource().apply { databasePath = ":memory:" }
    private val database = source.connection

    @BeforeEach
    fun setUp() {
        database.exec("CREATE VIRTUAL TABLE vectors USING vec1")
        database.exec("INSERT INTO vectors(vector) VALUES(vec1_from_json('[1,2]')),(vec1_from_json('[3,4]'))")
        database.exec("INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"flat\"}')")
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
    @ValueSource(longs = [2_147_483_647L, 2_147_483_648L, 4_294_967_296L, Long.MAX_VALUE])
    fun largeInferredLimitsDoNotWrap(limit: Long) {
        assertEquals(listOf(1L, 2L), nearest(limit))
    }

    @ParameterizedTest
    @ValueSource(longs = [2_147_483_648L, 4_294_967_296L, Long.MAX_VALUE, -1L, -4_294_967_296L])
    fun explicitKIsPreservedForLargeAndNegativeLimits(limit: Long) {
        assertEquals(listOf(1L), nearest(limit, " AND arg=1"))
    }

    @Test
    fun zeroLimitReturnsNoRows() {
        assertEquals(emptyList(), nearest(0))
    }

    @Test
    fun negativeLimitWithoutKStillRequiresAnExplicitK() {
        assertFails { nearest(-1) }
    }

    @Test
    fun unindexedLargeLimitDoesNotWrap() {
        database.exec("INSERT INTO vectors(cmd,arg) VALUES('rebuild','{\"index\":\"none\"}')")
        assertEquals(listOf(1L, 2L), nearest(4_294_967_296L))
    }

    private fun nearest(limit: Long, constraints: String = ""): List<Long> = database.prepareStatement(
        "SELECT rowid FROM vectors WHERE cmd=vec1_from_json('[1,2]')$constraints LIMIT ?"
    ).use { statement ->
        statement.setLong(1, limit)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) } }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.executeUpdate(sql) }
}
