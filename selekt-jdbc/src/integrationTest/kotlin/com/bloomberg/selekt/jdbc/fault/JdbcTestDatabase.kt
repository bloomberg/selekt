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

import java.io.Closeable
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal enum class JdbcJournal { WAL, DELETE }

/** Keeps the parent's history and on-disk database intact when the child is killed and replaced. */
internal class JdbcTestDatabase(val path: Path, val artifacts: Path, val journal: JdbcJournal) : Closeable {
    val history = JdbcHistory()
    private var incarnation = 0
    @Volatile
    private var process: JdbcProcess? = null

    init { restart() }

    fun request(action: String): String = checkNotNull(process).request(action)

    fun invoke(client: Int, command: JdbcCommand): JdbcOperation = history.record(client, command) {
        val current = process ?: throw JdbcRemoteFailure(JdbcOutcome.FAIL, "No process before dispatch")
        current.request("OP", command.encode()).split(",").filter(String::isNotEmpty).map(String::toInt)
    }

    fun awaitApplied() = checkNotNull(process).awaitApplied()

    fun crash() {
        history.fault("kill JDBC JVM")
        val current = checkNotNull(process)
        process = null
        current.use { it.crash() }
    }

    fun restart() {
        check(process == null)
        history.fault("start JDBC JVM incarnation=" + incarnation + " journal=" + journal)
        process = JdbcProcess(path, journal.name, artifacts, incarnation++)
    }

    fun checkHistory() {
        history.save(artifacts)
        assertTrue(JdbcLinearizability.check(history.operations), "Nonlinearizable history; artifacts: " + artifacts)
        assertTrue(history.operations.count { it.outcome == JdbcOutcome.OK } >= 4, "Vacuous history")
    }

    fun successful(command: JdbcCommand): List<Int> = invoke(9, command).let {
        assertEquals(JdbcOutcome.OK, it.outcome, it.error)
        it.result
    }

    fun finalReads() {
        listOf(JdbcFunction.READ, JdbcFunction.BALANCES, JdbcFunction.CONTENTS).forEach {
            successful(JdbcCommand(it))
        }
        assertEquals("ok", request("VERIFY"))
    }

    override fun close() {
        try {
            process?.close()
        } finally {
            history.save(artifacts)
        }
    }
}
