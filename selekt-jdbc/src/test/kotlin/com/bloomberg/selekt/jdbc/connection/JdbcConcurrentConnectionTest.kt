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

package com.bloomberg.selekt.jdbc.connection

import com.bloomberg.selekt.CancellationSignal
import com.bloomberg.selekt.ColumnType
import com.bloomberg.selekt.ICursor
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.jdbc.driver.SelektDriver
import com.bloomberg.selekt.jdbc.result.JdbcResultSet
import com.bloomberg.selekt.jdbc.statement.JdbcStatement
import com.bloomberg.selekt.jdbc.statement.JdbcStatementState
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify

internal class JdbcConcurrentConnectionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun cursorCloseWaitsForTheActiveRead() {
        val connection = assertNotNull(SelektDriver().connect("jdbc:sqlite:${directory.resolve("state.db")}", Properties())) as JdbcConnection
        connection.use {
            val reading = CountDownLatch(1)
            val finishRead = CountDownLatch(1)
            val closing = CountDownLatch(1)
            val cursor = mock<ICursor> {
                whenever(it.columnCount) doReturn 1
                whenever(it.type(0)) doReturn ColumnType.INTEGER
                whenever(it.getInt(0)) doAnswer {
                    reading.countDown()
                    assertTrue(finishRead.await(10, TimeUnit.SECONDS))
                    42
                }
            }
            val statement = JdbcStatement(connection, mock<SQLDatabase>())
            val result = JdbcResultSet(cursor, statement)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val read = executor.submit(Callable { result.getInt(1) })
                assertTrue(reading.await(10, TimeUnit.SECONDS))
                val close = executor.submit(Callable {
                    closing.countDown()
                    result.close()
                })
                assertTrue(closing.await(10, TimeUnit.SECONDS))
                assertFailsWith<TimeoutException> { close.get(100, TimeUnit.MILLISECONDS) }
                finishRead.countDown()
                assertEquals(42, read.get(10, TimeUnit.SECONDS))
                close.get(10, TimeUnit.SECONDS)
                verify(cursor).close()
            } finally {
                finishRead.countDown()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
                statement.close()
            }
        }
    }

    @Test
    fun cancelCannotReachASignalInstalledAfterTheHandleCloses() {
        val connection = assertNotNull(SelektDriver().connect("jdbc:sqlite:${directory.resolve("state.db")}", Properties())) as JdbcConnection
        connection.use {
            val readingSignal = CompletableFuture<Unit>()
            val resumeRead = CountDownLatch(1)
            val installed = AtomicReference(CancellationSignal())
            val state = mock<JdbcStatementState>()
            val stale = JdbcStatement(connection, mock<SQLDatabase>(), statementState = state)
            val executor = Executors.newSingleThreadExecutor()
            try {
                // Initialize the worker's mock dispatch before timing the cancellation interleaving.
                executor.submit(Callable { stale.cancel() }).get(30, TimeUnit.SECONDS)
                whenever(state.currentSignal) doAnswer {
                    readingSignal.complete(Unit)
                    assertTrue(resumeRead.await(30, TimeUnit.SECONDS), "Signal read was not released")
                    installed.get()
                }
                val cancelled = CompletableFuture.supplyAsync({ runCatching { stale.cancel() }.exceptionOrNull() }, executor)
                CompletableFuture.anyOf(readingSignal, cancelled).get(30, TimeUnit.SECONDS)
                assertTrue(readingSignal.isDone, "cancel exited before reading its signal: ${cancelled.getNow(null)}")
                stale.close()
                val replacementSignal = CancellationSignal()
                installed.set(replacementSignal)
                resumeRead.countDown()
                assertIs<SQLException>(cancelled.get(30, TimeUnit.SECONDS))
                assertFalse(replacementSignal.isCancelled)
            } finally {
                resumeRead.countDown()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
                stale.close()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3])
    fun generatedKeyStateReadsShareTheConnectionLock(operation: Int) {
        val connection = assertNotNull(SelektDriver().connect("jdbc:sqlite:${directory.resolve("state.db")}", Properties())) as JdbcConnection
        connection.use {
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)")
                statement.executeUpdate("INSERT INTO items DEFAULT VALUES")
                statement.generatedKeys.use { keys ->
                    assertPositionReadWaits(connection) {
                        when (operation) {
                            0 -> keys.isBeforeFirst
                            1 -> keys.isAfterLast
                            2 -> keys.row
                            else -> keys.metaData
                        }
                    }
                }
            }
        }
    }

    @Test
    fun concurrentStatementsOnOneConnectionPreserveEveryWrite() {
        val file = directory.resolve("concurrent.db")
        assertNotNull(SelektDriver().connect("jdbc:sqlite:$file", Properties())).use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE TABLE test(worker INTEGER)") }
            runWorkers(List(8) { worker -> { exerciseConnection(connection, worker) } })
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM test").use { result ->
                    assertTrue(result.next())
                    assertEquals(1600, result.getInt(1))
                }
            }
        }
    }

    @Test
    fun concurrentCursorsOnOneConnectionPreserveTheirRows() {
        val file = directory.resolve("concurrent-cursors.db")
        assertNotNull(SelektDriver().connect("jdbc:sqlite:$file", Properties())).use { connection ->
            val statements = List(8) { connection.createStatement() }
            val cursors = statements.map { statement ->
                statement.executeQuery(
                    "WITH RECURSIVE rows(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM rows WHERE n < 200) " +
                        "SELECT n FROM rows"
                )
            }
            try {
                runWorkers(cursors.map { result -> { readCursor(result) } })
            } finally {
                statements.forEach { it.close() }
            }
        }
    }

    private fun assertPositionReadWaits(connection: JdbcConnection, read: () -> Any) {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        connection.operationLock.lock()
        try {
            val future = executor.submit(Callable {
                started.countDown()
                read()
            })
            assertTrue(started.await(10, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { future.get(100, TimeUnit.MILLISECONDS) }
        } finally {
            connection.operationLock.unlock()
            executor.shutdown()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    private fun exerciseConnection(connection: Connection, worker: Int) {
        repeat(200) {
            connection.prepareStatement("INSERT INTO test VALUES (?)").use { statement ->
                statement.setInt(1, worker)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                "SELECT count(*) FROM test WHERE worker = ?",
                ResultSet.TYPE_SCROLL_SENSITIVE,
                ResultSet.CONCUR_READ_ONLY
            ).use { statement ->
                statement.setInt(1, worker)
                statement.executeQuery().use { assertTrue(it.next()) }
            }
        }
    }

    private fun readCursor(result: ResultSet) = result.use {
        repeat(200) { index ->
            assertTrue(it.next())
            assertEquals(index + 1, it.getInt(1))
            assertEquals(1, it.metaData.columnCount)
        }
        assertEquals(false, it.next())
    }

    private fun runWorkers(workers: List<() -> Unit>) {
        val executor = Executors.newFixedThreadPool(workers.size)
        val start = CountDownLatch(1)
        try {
            val futures = workers.map { worker ->
                executor.submit(Callable {
                    assertTrue(start.await(10, TimeUnit.SECONDS))
                    worker()
                })
            }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }
}
