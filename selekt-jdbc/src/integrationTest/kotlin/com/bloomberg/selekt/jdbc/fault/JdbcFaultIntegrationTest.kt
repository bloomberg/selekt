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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource

/** Local JDBC correctness under real process death, concurrent clients and lost acknowledgments. */
@Timeout(value = 3, unit = TimeUnit.MINUTES)
internal class JdbcFaultIntegrationTest {
    @TempDir
    lateinit var directory: Path
    private val ids = AtomicInteger()
    private val stress = System.getProperty("selekt.jdbc.fault.profile", "smoke") == "stress"
    private val offset = System.getProperty("selekt.jdbc.fault.seed", "0").toLong()

    @ParameterizedTest(name = "concurrent history journal={0} seed={1}")
    @MethodSource("historyCases")
    fun concurrentHistoriesSurviveAbruptRestart(journal: JdbcJournal, seed: Long) = scenario("concurrent", journal, seed) { db ->
        assertEquals(emptyList(), db.successful(JdbcCommand(JdbcFunction.WRITE, value = 1)))
        assertEquals(listOf(1), db.successful(JdbcCommand(JdbcFunction.CAS, value = 2, expected = 1)))
        assertEquals(listOf(0), db.successful(JdbcCommand(JdbcFunction.CAS, value = 3, expected = 1)))
        assertEquals(listOf(0), db.successful(JdbcCommand(JdbcFunction.TRANSFER, value = 201, id = ids.incrementAndGet())))
        db.successful(JdbcCommand(JdbcFunction.ROLLBACK, id = ids.incrementAndGet()))
        repeat(if (stress) 3 else 1) { round ->
            concurrent(db, seed + offset + round, crash = true)
            db.restart()
            concurrent(db, seed + offset + round + 1_000, crash = false)
        }
        val balances = db.successful(JdbcCommand(JdbcFunction.BALANCES))
        assertEquals(200, balances.sum(), "Transfers lost or created money")
        assertTrue(balances.all { it >= 0 })
        db.finalReads()
        db.checkHistory()
        assertTrue(db.history.operations.count { it.outcome == JdbcOutcome.OK } >= 15, "Too little useful work completed")
    }

    @ParameterizedTest(name = "dirty-page crash recovery journal={0}")
    @EnumSource(JdbcJournal::class)
    fun acknowledgedCommitsSurviveWhileUncommittedSpilledPagesDisappear(journal: JdbcJournal) =
        scenario("durability", journal, 211) { db ->
            val acknowledged = ArrayList<Int>()
            repeat(if (stress) 96 else 24) {
                val id = ids.incrementAndGet()
                assertEquals(listOf(1), db.successful(JdbcCommand(JdbcFunction.APPEND, id = id)))
                acknowledged += id
            }
            db.successful(JdbcCommand(JdbcFunction.WRITE, value = 7))
            val transferId = ids.incrementAndGet()
            assertEquals(listOf(1), db.successful(JdbcCommand(JdbcFunction.TRANSFER, value = 11, id = transferId)))
            acknowledged += transferId
            stageDirtyPages(db)
            db.crash()
            db.restart()

            assertEquals(listOf(7), db.successful(JdbcCommand(JdbcFunction.READ)))
            assertEquals(listOf(89, 111), db.successful(JdbcCommand(JdbcFunction.BALANCES)))
            assertEquals(acknowledged, db.successful(JdbcCommand(JdbcFunction.CONTENTS)))
            db.successful(JdbcCommand(JdbcFunction.APPEND, id = ids.incrementAndGet()))
            db.finalReads()
            db.checkHistory()
        }

    @ParameterizedTest(name = "committed write with lost reply journal={0}")
    @EnumSource(JdbcJournal::class)
    fun committedWriteWithLostReplyRemainsVisible(journal: JdbcJournal) = scenario("lost-reply", journal, 401) { db ->
        db.successful(JdbcCommand(JdbcFunction.APPEND, id = ids.incrementAndGet()))
        db.request("HOLD_REPLY")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<JdbcOperation> { db.invoke(0, JdbcCommand(JdbcFunction.WRITE, value = 42)) }
            db.awaitApplied()
            assertTrue(!pending.isDone, "Commit reply escaped the barrier")
            db.history.fault("JDBC commit returned; kill before delivering its reply to the parent")
            db.crash()
            assertEquals(JdbcOutcome.INFO, pending.get(10, TimeUnit.SECONDS).outcome)
            db.restart()
            assertEquals(listOf(42), db.successful(JdbcCommand(JdbcFunction.READ)))
            db.finalReads()
            db.checkHistory()
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS), "Lost-reply client leaked")
        }
    }

    private fun stageDirtyPages(db: JdbcTestDatabase) {
        val suffix = if (db.journal == JdbcJournal.WAL) "-wal" else "-journal"
        val recoveryFile = db.path.resolveSibling(db.path.fileName.toString() + suffix)
        // WAL spills dirty frames to the WAL; rollback mode spills them to the database behind its undo journal.
        val spillFile = if (db.journal == JdbcJournal.WAL) recoveryFile else db.path
        val before = if (Files.exists(spillFile)) Files.size(spillFile) else 0L
        db.history.fault("stage uncommitted register/bank/ledger writes and 8 MiB of dirty pages")
        db.request("STAGE_UNCOMMITTED")
        assertTrue(Files.exists(recoveryFile) && Files.size(recoveryFile) > 512, "Recovery file was not populated")
        val growth = Files.size(spillFile) - before
        assertTrue(growth > 1_048_576, "Uncommitted pages did not spill to disk: growth=" + growth)
        db.history.fault("recovery file=" + recoveryFile.fileName + " bytes=" + Files.size(recoveryFile) + "; spill growth=" + growth)
    }

    private fun concurrent(db: JdbcTestDatabase, seed: Long, crash: Boolean) {
        val executor = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        val completed = CountDownLatch(6)
        try {
            val clients = (0 until 3).map { client ->
                executor.submit {
                    val random = Random(seed + client * 10_007)
                    check(start.await(10, TimeUnit.SECONDS))
                    repeat(if (stress) 60 else 18) {
                        db.invoke(client, command(random))
                        completed.countDown()
                        Thread.sleep(random.nextInt(4).toLong())
                    }
                }
            }
            start.countDown()
            check(completed.await(15, TimeUnit.SECONDS)) { "Concurrent clients made no progress" }
            if (crash) db.crash()
            clients.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS), "Concurrent clients leaked")
        }
    }

    private fun command(random: Random): JdbcCommand = when (random.nextInt(8)) {
        0 -> JdbcCommand(JdbcFunction.READ)
        1 -> JdbcCommand(JdbcFunction.WRITE, value = ids.incrementAndGet())
        2 -> JdbcCommand(JdbcFunction.CAS, value = ids.incrementAndGet(), expected = random.nextInt(ids.get() + 1))
        3 -> JdbcCommand(JdbcFunction.BALANCES)
        4 -> JdbcCommand(JdbcFunction.APPEND, id = ids.incrementAndGet())
        5 -> JdbcCommand(JdbcFunction.CONTENTS)
        6 -> JdbcCommand(JdbcFunction.ROLLBACK, id = ids.incrementAndGet())
        else -> JdbcCommand(JdbcFunction.TRANSFER, value = random.nextInt(40) + 1, expected = random.nextInt(2), id = ids.incrementAndGet())
    }

    private fun scenario(name: String, journal: JdbcJournal, seed: Long, action: (JdbcTestDatabase) -> Unit) {
        val root = Files.createDirectories(Paths.get(System.getProperty("selekt.jdbc.fault.artifacts")))
        val artifacts = Files.createTempDirectory(root, name + "-" + journal + "-" + (seed + offset) + "-")
        Files.write(artifacts.resolve("run.txt"), listOf(
            "journal=" + journal, "seed=" + (seed + offset), "stress=" + stress,
            "java=" + System.getProperty("java.version"), "database=" + directory.resolve("test.db")
        ))
        try {
            JdbcTestDatabase(directory.resolve("test.db"), artifacts, journal).use { db ->
                db.request("INITIALIZE")
                action(db)
            }
        } catch (failure: Throwable) {
            throw AssertionError("JDBC scenario " + name + " journal=" + journal + "; artifacts: " + artifacts, failure)
        }
    }

    private companion object {
        @JvmStatic
        fun historyCases(): Stream<Arguments> = JdbcJournal.values().flatMap { journal ->
            listOf(7L, 19L, 73L).map { Arguments.of(journal, it) }
        }.stream()
    }
}
