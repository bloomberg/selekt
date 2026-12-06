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

import com.bloomberg.selekt.jdbc.driver.SelektDriver
import java.nio.file.Files
import java.sql.Connection
import java.sql.ResultSet
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcConcurrentConnectionTest {
    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun generatedKeyPositionReadsShareTheConnectionLock(operation: Int) {
        val connection = assertNotNull(SelektDriver().connect("jdbc:sqlite::memory:", Properties())) as JdbcConnection
        connection.use {
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(id INTEGER PRIMARY KEY)")
                statement.executeUpdate("INSERT INTO items DEFAULT VALUES")
                statement.generatedKeys.use { keys ->
                    assertPositionReadWaits(connection) {
                        when (operation) {
                            0 -> keys.isBeforeFirst
                            1 -> keys.isAfterLast
                            else -> keys.row
                        }
                    }
                }
            }
        }
    }

    @Test
    fun concurrentStatementsOnOneConnectionPreserveEveryWrite() {
        val file = Files.createTempFile("jdbc-concurrent-", ".db")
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
        val file = Files.createTempFile("jdbc-concurrent-cursors-", ".db")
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
