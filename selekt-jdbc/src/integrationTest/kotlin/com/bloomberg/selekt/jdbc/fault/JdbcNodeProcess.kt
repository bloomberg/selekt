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
import java.nio.file.Paths
import java.sql.Connection
import java.sql.SQLException
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Test-owned child JVM. Stdin remains responsive while independent JDBC clients execute on worker threads. */
internal object JdbcNodeProcess {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val source = JdbcWorkload.source(Paths.get(arguments[0]), arguments[1])
        try {
            // Retain the database/pool between operations, including uncheckpointed WAL pages before a crash.
            source.connection.use {
                JdbcWorkload.configureJournal(it, arguments[1])
                Control(source).use { control -> serve(control) }
            }
        } finally {
            source.close()
        }
    }

    private fun serve(control: Control) {
        reply("ready", "OK", "")
        generateSequence(::readlnOrNull).forEach { if (!control.handle(it)) return }
    }

    private class Control(private val source: SelektDataSource) : AutoCloseable {
        private val workers = Executors.newFixedThreadPool(4)
        private val holdReply = AtomicBoolean(false)
        private val releaseReply = Semaphore(0)
        private var staged: Connection? = null

        fun handle(line: String): Boolean {
            val fields = line.split("\t", limit = 3)
            val id = fields[0]
            val action = fields[1]
            val payload = decode(fields.getOrElse(2) { "" })
            if (action == "STOP") return false
            if (action == "OP") {
                workers.submit { respond(id) { operation(id, payload) } }
            } else {
                respond(id) { command(action) }
            }
            return true
        }

        private fun operation(id: String, payload: String): String {
            val result = JdbcWorkload.execute(source, JdbcCommand.decode(payload)).joinToString(",")
            if (holdReply.compareAndSet(true, false)) {
                reply("applied", "OK", id)
                check(releaseReply.tryAcquire(30, TimeUnit.SECONDS)) { "Lost-reply barrier was not released" }
            }
            return result
        }

        private fun command(action: String): String = when (action) {
            "INITIALIZE" -> { JdbcWorkload.initialize(source); "" }
            "HOLD_REPLY" -> { holdReply.set(true); "" }
            "STAGE_UNCOMMITTED" -> { stage(); "" }
            "VERIFY" -> JdbcWorkload.verifyRecovery(source)
            else -> error("Unknown control: " + action)
        }

        private fun stage() {
            check(staged == null)
            val connection = JdbcWorkload.connect(source)
            staged = connection
            connection.createStatement().use {
                it.execute("PRAGMA cache_size=64")
                it.execute("PRAGMA cache_spill=ON")
            }
            connection.autoCommit = false
            JdbcWorkload.update(connection, "UPDATE registers SET value=-999 WHERE id=1")
            JdbcWorkload.update(connection, "UPDATE bank SET balance=balance+99 WHERE id=0")
            JdbcWorkload.update(connection, "INSERT INTO ledger VALUES(-999)")
            // Exceed the page cache so crash recovery must handle dirty spilled pages, not just Java state.
            JdbcWorkload.update(connection, "INSERT INTO payload VALUES(1, zeroblob(8388608))")
        }

        override fun close() {
            releaseReply.release()
            workers.shutdown()
            check(workers.awaitTermination(15, TimeUnit.SECONDS)) { "JDBC workers did not terminate" }
            staged?.close()
        }
    }

    private fun respond(id: String, action: () -> String) {
        try {
            reply(id, "OK", action())
        } catch (failure: Exception) {
            // SQLite BUSY/LOCKED has no effect after execute() rolls back and closes the logical connection.
            // Transport loss is classified by the parent as INFO; arbitrary SQL errors must fail the test.
            val outcome = if (failure is SQLException && failure.errorCode and 0xff in listOf(5, 6)) "FAIL" else "ERROR"
            reply(id, outcome, failure.stackTraceToString())
        }
    }

    @Synchronized
    private fun reply(id: String, outcome: String, payload: String) {
        println("JDBC_FAULT\t" + id + "\t" + outcome + "\t" + encode(payload))
        System.out.flush()
    }

    fun encode(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    fun decode(text: String): String = String(Base64.getDecoder().decode(text), Charsets.UTF_8)
}
