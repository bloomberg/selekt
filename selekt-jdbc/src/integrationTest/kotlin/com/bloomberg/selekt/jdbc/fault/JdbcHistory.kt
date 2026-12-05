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

import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

internal enum class JdbcFunction { READ, WRITE, CAS, TRANSFER, BALANCES, APPEND, CONTENTS, ROLLBACK }

internal data class JdbcCommand(
    val function: JdbcFunction,
    val value: Int = 0,
    val expected: Int = 0,
    val id: Int = 0
) {
    fun encode(): String = listOf(function.name, value, expected, id).joinToString(",")

    companion object {
        fun decode(text: String): JdbcCommand = text.split(",").let {
            JdbcCommand(JdbcFunction.valueOf(it[0]), it[1].toInt(), it[2].toInt(), it[3].toInt())
        }
    }
}

internal enum class JdbcOutcome { OK, FAIL, INFO }

internal data class JdbcOperation(
    val client: Int,
    val command: JdbcCommand,
    val invocation: Long,
    val completion: Long,
    val outcome: JdbcOutcome,
    val result: List<Int> = emptyList(),
    val error: String = ""
)

/** The same specification covers registers, CAS, atomic bank transfers and an append-only transaction ledger. */
internal data class JdbcModel(
    val register: Int = 0,
    val left: Int = 100,
    val right: Int = 100,
    val entries: Set<Int> = emptySet()
) {
    fun step(command: JdbcCommand): Pair<JdbcModel, List<Int>> = when (command.function) {
        JdbcFunction.READ -> this to listOf(register)
        JdbcFunction.WRITE -> copy(register = command.value) to emptyList()
        JdbcFunction.CAS -> if (register == command.expected) {
            copy(register = command.value) to listOf(1)
        } else {
            this to listOf(0)
        }
        JdbcFunction.TRANSFER -> transfer(command)
        JdbcFunction.BALANCES -> this to listOf(left, right)
        JdbcFunction.APPEND -> {
            check(command.id !in entries) { "Workload reused ledger ID " + command.id }
            copy(entries = entries + command.id) to listOf(1)
        }
        JdbcFunction.CONTENTS -> this to entries.sorted()
        JdbcFunction.ROLLBACK -> this to emptyList()
    }

    private fun transfer(command: JdbcCommand): Pair<JdbcModel, List<Int>> {
        val available = if (command.expected == 0) left else right
        if (available < command.value) return this to listOf(0)
        val delta = if (command.expected == 0) command.value else -command.value
        return copy(left = left - delta, right = right + delta, entries = entries + command.id) to listOf(1)
    }
}

internal class JdbcRemoteFailure(val outcome: JdbcOutcome, message: String) : Exception(message)

/** Invocation/completion order is recorded on one monotonic counter, independent of wall-clock adjustments. */
internal class JdbcHistory {
    private val clock = AtomicLong()
    val operations = CopyOnWriteArrayList<JdbcOperation>()
    private val faults = CopyOnWriteArrayList<String>()

    fun record(client: Int, command: JdbcCommand, action: () -> List<Int>): JdbcOperation {
        val invocation = clock.incrementAndGet()
        val operation = try {
            val result = action()
            JdbcOperation(client, command, invocation, clock.incrementAndGet(), JdbcOutcome.OK, result)
        } catch (failure: JdbcRemoteFailure) {
            JdbcOperation(
                client, command, invocation, clock.incrementAndGet(), failure.outcome,
                error = failure.message.orEmpty()
            )
        }
        operations += operation
        return operation
    }

    fun fault(description: String) {
        faults += clock.incrementAndGet().toString() + "\t" + description
    }

    fun save(directory: Path) {
        Files.createDirectories(directory)
        Files.write(
            directory.resolve("history.tsv"),
            listOf("invoke\tcomplete\tclient\tfunction\tvalue\texpected\tid\toutcome\tresult\terror") +
                operations.sortedBy { it.invocation }.map {
                    listOf(
                        it.invocation, it.completion, it.client, it.command.function, it.command.value,
                        it.command.expected, it.command.id, it.outcome, it.result.joinToString(","),
                        it.error.replace('\t', ' ').replace('\n', ' ')
                    ).joinToString("\t")
                }
        )
        Files.write(directory.resolve("faults.tsv"), faults)
    }
}

/**
 * Bounded exhaustive search over legal sequential executions respecting real-time precedence.
 *
 * A timed-out operation remains pending: it may be omitted or take effect at any later point. Its timeout is
 * deliberately NOT a completion edge. Definite failures have no effect. Search exhaustion is a test failure,
 * never a claim that the history is valid. Immutable states and memoized frontiers avoid redundant interleavings.
 */
internal object JdbcLinearizability {
    fun check(
        history: List<JdbcOperation>,
        initial: JdbcModel = JdbcModel(),
        maximumStates: Int = 1_000_000,
        timeout: Duration = Duration.ofSeconds(15)
    ): Boolean = Search(history, maximumStates, timeout).run(BigInteger.ZERO, initial)

    private class Search(history: List<JdbcOperation>, private val maximumStates: Int, timeout: Duration) {
        private val operations = history.filter { it.outcome != JdbcOutcome.FAIL }
        private val predecessors = operations.map { candidate ->
            operations.withIndex().fold(BigInteger.ZERO) { mask, (index, other) ->
                if (other.outcome == JdbcOutcome.OK && other.completion < candidate.invocation) {
                    mask.setBit(index)
                } else {
                    mask
                }
            }
        }
        private val complete = BigInteger.ONE.shiftLeft(operations.size).subtract(BigInteger.ONE)
        private val visited = HashSet<Pair<BigInteger, JdbcModel>>()
        private val deadline = System.nanoTime() + timeout.toNanos()

        init {
            require(operations.all { it.invocation < it.completion })
        }

        @Suppress("ReturnCount")
        fun run(done: BigInteger, model: JdbcModel): Boolean {
            if (done == complete) return true
            if (!visited.add(done to model)) return false
            check(visited.size <= maximumStates && System.nanoTime() < deadline) {
                "Linearizability search was inconclusive after " + visited.size + " states"
            }
            return operations.indices.any { index ->
                !done.testBit(index) && predecessors[index].andNot(done) == BigInteger.ZERO && advance(index, done, model)
            }
        }

        private fun advance(index: Int, done: BigInteger, model: JdbcModel): Boolean {
            val operation = operations[index]
            val next = done.setBit(index)
            if (operation.outcome == JdbcOutcome.INFO && run(next, model)) return true
            val (updated, result) = model.step(operation.command)
            return (operation.outcome == JdbcOutcome.INFO || operation.result == result) && run(next, updated)
        }
    }
}
