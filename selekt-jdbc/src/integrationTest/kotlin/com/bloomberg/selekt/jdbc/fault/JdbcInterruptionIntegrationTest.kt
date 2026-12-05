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

package com.bloomberg.selekt.jdbc.fault

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.Stream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

internal enum class JdbcInterruption { CANCEL, TIMEOUT }

/** Cancellation must preserve atomicity and release a one-writer pool for a different client thread. */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
internal class JdbcInterruptionIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest(name = "interruption recovery journal={0} interruption={1} prepared={2}")
    @MethodSource("cases")
    fun interruptedTransactionsRollbackAndReleaseTheWriter(
        journal: JdbcJournal,
        interruption: JdbcInterruption,
        prepared: Boolean
    ) {
        val root = Files.createDirectories(Paths.get(System.getProperty("selekt.jdbc.fault.artifacts")))
        val artifacts = Files.createTempDirectory(root, "interruption-" + journal + "-" + interruption + "-")
        Files.write(artifacts.resolve("run.txt"), listOf(
            "journal=" + journal, "interruption=" + interruption, "prepared=" + prepared,
            "java=" + System.getProperty("java.version")
        ))
        val path = directory.resolve("interruption.db")
        try {
            val source = JdbcWorkload.source(path, journal.name, poolSize = 1)
            try {
                source.connection.use { keeper ->
                    // An active logical connection prevents idle-cache eviction from replacing a leaked writer pool.
                    JdbcWorkload.configureJournal(keeper, journal.name)
                    JdbcWorkload.initialize(source)
                    exercise(source, interruption, prepared, artifacts)
                }
            } finally {
                source.close()
            }
            verifyReopened(path, journal)
        } catch (failure: Throwable) {
            Files.write(artifacts.resolve("failure.txt"), failure.stackTraceToString().toByteArray(Charsets.UTF_8))
            throw AssertionError("JDBC interruption recovery failed; artifacts: " + artifacts, failure)
        }
    }

    private fun exercise(source: SelektDataSource, mode: JdbcInterruption, prepared: Boolean, artifacts: Path) {
        source.connection.use { connection ->
            stage(connection)
            val statement = if (prepared) connection.prepareStatement(RUNAWAY) else connection.createStatement()
            statement.use {
                interrupt(mode, it, artifacts) {
                    if (it is PreparedStatement) it.executeUpdate() else it.executeUpdate(RUNAWAY)
                }
            }
            // Native interruption can already have rolled the transaction back; the JDBC state must still reset.
            connection.rollback()
            assertOriginalState(connection)
        }
        commitFromAnotherThread(source)
    }

    private fun verifyReopened(path: Path, journal: JdbcJournal) {
        val reopened = JdbcWorkload.source(path, journal.name, poolSize = 1)
        try {
            reopened.connection.use {
                assertEquals(listOf(123), JdbcWorkload.query(it, "SELECT value FROM registers"))
                assertEquals(listOf(90, 110), JdbcWorkload.query(it, "SELECT balance FROM bank ORDER BY id"))
                assertEquals(listOf(2), JdbcWorkload.query(it, "SELECT id FROM ledger ORDER BY id"))
            }
            assertEquals("ok", JdbcWorkload.verifyRecovery(reopened))
        } finally {
            reopened.close()
        }
    }

    private fun stage(connection: Connection) {
        connection.autoCommit = false
        JdbcWorkload.update(connection, "UPDATE registers SET value=-1 WHERE id=1")
        JdbcWorkload.update(connection, "UPDATE bank SET balance=balance-17 WHERE id=0")
        JdbcWorkload.update(connection, "UPDATE bank SET balance=balance+17 WHERE id=1")
        JdbcWorkload.update(connection, "INSERT INTO ledger VALUES(1)")
        connection.setSavepoint("before_interruption")
    }

    private fun assertOriginalState(connection: Connection) {
        assertEquals(listOf(0), JdbcWorkload.query(connection, "SELECT value FROM registers"))
        assertEquals(listOf(100, 100), JdbcWorkload.query(connection, "SELECT balance FROM bank ORDER BY id"))
        assertEquals(emptyList(), JdbcWorkload.query(connection, "SELECT id FROM ledger"))
        // Do not leave the verification SELECT transaction open while returning the logical connection.
        connection.rollback()
    }

    private fun commitFromAnotherThread(source: SelektDataSource) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                source.connection.use { connection ->
                    connection.autoCommit = false
                    JdbcWorkload.update(connection, "UPDATE registers SET value=123 WHERE id=1")
                    JdbcWorkload.update(connection, "UPDATE bank SET balance=balance-10 WHERE id=0")
                    JdbcWorkload.update(connection, "UPDATE bank SET balance=balance+10 WHERE id=1")
                    JdbcWorkload.update(connection, "INSERT INTO ledger VALUES(2)")
                    connection.commit()
                }
            }.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Recovery writer leaked")
        }
    }

    private fun interrupt(mode: JdbcInterruption, statement: Statement, artifacts: Path, action: () -> Unit) {
        statement.queryTimeout = if (mode == JdbcInterruption.TIMEOUT) 1 else 10
        val start = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val canceller = if (mode == JdbcInterruption.CANCEL) {
            thread(isDaemon = true, name = "jdbc-fault-canceller") {
                check(start.await(5, TimeUnit.SECONDS))
                Thread.sleep(100)
                while (!finished.get()) {
                    statement.cancel()
                    Thread.sleep(25)
                }
            }
        } else {
            null
        }
        val invoked = System.nanoTime()
        try {
            start.countDown()
            val failure = assertFailsWith<SQLException> { action() }
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - invoked)
            Files.write(artifacts.resolve("interruption.txt"), listOf(
                "mode=" + mode, "elapsedMillis=" + elapsedMillis, "failure=" + failure.stackTraceToString()
            ))
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it is SQLTimeoutException })
            val limit = if (mode == JdbcInterruption.CANCEL) 5_000 else 10_000
            assertTrue(elapsedMillis < limit, "Interruption took " + elapsedMillis + " ms")
        } finally {
            finished.set(true)
            canceller?.join(5_000)
            assertFalse(canceller?.isAlive == true, "Cancellation worker leaked")
        }
    }

    private companion object {
        const val RUNAWAY = "UPDATE bank SET balance=balance+(WITH RECURSIVE r(n) AS " +
            "(SELECT 1 UNION ALL SELECT n+1 FROM r WHERE n<1000000000) SELECT count(*) FROM r) WHERE id=0"

        @JvmStatic
        fun cases(): Stream<Arguments> = JdbcJournal.values().flatMap { journal ->
            JdbcInterruption.values().flatMap { interruption ->
                listOf(false, true).map { Arguments.of(journal, interruption, it) }
            }
        }.stream()
    }
}
