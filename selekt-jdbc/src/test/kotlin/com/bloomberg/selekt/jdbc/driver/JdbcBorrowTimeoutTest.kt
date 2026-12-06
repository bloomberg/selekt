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
import java.sql.SQLTimeoutException
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcBorrowTimeoutTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun primaryBorrowDefaultsToBusyTimeout(dataSource: Boolean) {
        SelektDataSource().use { source ->
            source.databasePath = directory.resolve("default.db").toString()
            source.busyTimeout = 50
            val url = "jdbc:sqlite:${source.databasePath}?busyTimeout=50"
            assertBorrowTimesOut {
                if (dataSource) { source.connection } else { connect(url) }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, 50L])
    fun driverAcceptsExplicitBorrowTimeout(timeoutMillis: Long) {
        val url = "jdbc:sqlite:${directory.resolve("explicit.db")}?busyTimeout=60000&borrowWaitTimeoutMillis=$timeoutMillis"
        assertBorrowTimesOut(timeoutMillis) { connect(url) }
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, 50L])
    fun dataSourceAcceptsExplicitBorrowTimeout(timeoutMillis: Long) {
        SelektDataSource().use { source ->
            source.databasePath = directory.resolve("explicit.db").toString()
            source.busyTimeout = 60_000
            source.borrowWaitTimeoutMillis = timeoutMillis
            assertBorrowTimesOut(timeoutMillis) { source.connection }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [-1L, 0L, Long.MAX_VALUE])
    fun borrowTimeoutMetadataPreservesTheAcceptedNumericRange(timeoutMillis: Long) {
        val properties = Properties().apply { setProperty("borrowWaitTimeoutMillis", timeoutMillis.toString()) }
        val url = "jdbc:sqlite:${directory.resolve("metadata.db")}"
        val property = SelektDriver().getPropertyInfo(url, properties).single { it.name == "borrowWaitTimeoutMillis" }

        assertEquals(timeoutMillis.toString(), property.value)
        assertNull(property.choices)
        assertFalse(property.required)
        assertNotNull(SelektDriver().connect(url, properties)).use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE accepted(value INTEGER)") }
        }
    }

    @ParameterizedTest
    @CsvSource(
        "busyTimeout=75, 75",
        "borrowWaitTimeoutMillis=0, 0",
        "borrowWaitTimeoutMillis=-1, -1",
        "borrowWaitTimeoutMillis=9223372036854775807, 9223372036854775807"
    )
    fun borrowTimeoutMetadataReadsUrlProperties(query: String, expected: String) {
        val property = SelektDriver().getPropertyInfo("jdbc:sqlite::memory:?$query", Properties()).single {
            it.name == "borrowWaitTimeoutMillis"
        }
        assertEquals(expected, property.value)
    }

    @ParameterizedTest
    @CsvSource(
        "busyTimeout=75, busyTimeout, 100, 100",
        "borrowWaitTimeoutMillis=50, borrowWaitTimeoutMillis, 0, 0",
        "borrowWaitTimeoutMillis=50, borrowWaitTimeoutMillis, -1, -1",
        "borrowWaitTimeoutMillis=50, busyTimeout, 100, 50"
    )
    fun borrowTimeoutMetadataHonoursAdditionalPropertyPrecedence(
        query: String,
        name: String,
        value: String,
        expected: String
    ) {
        val properties = Properties().apply { setProperty(name, value) }
        val property = SelektDriver().getPropertyInfo("jdbc:sqlite::memory:?$query", properties).single {
            it.name == "borrowWaitTimeoutMillis"
        }
        assertEquals(expected, property.value)
    }

    @Test
    fun dataSourceDefaultTracksBusyTimeoutUntilExplicitlyConfigured() {
        SelektDataSource().use { source ->
            source.busyTimeout = 75
            assertEquals(75L, source.borrowWaitTimeoutMillis)
            source.borrowWaitTimeoutMillis = -1L
            source.busyTimeout = 100
            assertEquals(-1L, source.borrowWaitTimeoutMillis)
        }
    }

    private fun assertBorrowTimesOut(timeoutMillis: Long = 50L, open: () -> Connection) {
        open().use { holder ->
            holder.createStatement().use { it.executeUpdate("CREATE TABLE held(value INTEGER)") }
            holder.autoCommit = false
            holder.createStatement().use { it.executeUpdate("INSERT INTO held VALUES (1)") }
            val outcome = AtomicReference<Throwable?>()
            val attemptingWrite = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val elapsedNanos = AtomicLong()
            val borrower = Thread {
                try {
                    outcome.set(runCatching {
                        open().use { connection ->
                            connection.createStatement().use { statement ->
                                attemptingWrite.countDown()
                                val started = System.nanoTime()
                                try {
                                    statement.executeUpdate("INSERT INTO held VALUES (2)")
                                } finally {
                                    elapsedNanos.set(System.nanoTime() - started)
                                }
                            }
                        }
                    }.exceptionOrNull())
                } finally {
                    completed.countDown()
                }
            }
            borrower.start()
            try {
                assertTrue(attemptingWrite.await(10L, TimeUnit.SECONDS), "Borrower did not reach the contended write")
                assertTrue(completed.await(5L, TimeUnit.SECONDS), "Borrower ignored its connection wait timeout")
                assertEquals("HYT00", assertIs<SQLTimeoutException>(outcome.get()).sqlState)
                assertTrue(elapsedNanos.get() >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis), "Borrower timed out early")
            } finally {
                holder.rollback()
                borrower.join(5_000L)
            }
        }
    }

    private fun connect(url: String): Connection = assertNotNull(SelektDriver().connect(url, Properties()))
}
