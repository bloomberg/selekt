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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Owns one process and records every concurrent invocation, including requests whose replies disappear. */
internal class JdbcProcess(
    database: Path,
    journal: String,
    artifacts: Path,
    incarnation: Int
) : Closeable {
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableFuture<String>>()
    private val ready = CompletableFuture<String>()
    private val applied = LinkedBlockingQueue<String>()
    private val unexpected = AtomicReference<AssertionError?>()
    private val process = ProcessBuilder(buildList {
        add(Paths.get(System.getProperty("java.home"), "bin", "java").toString())
        addAll(listOf("-Xms32m", "-Xmx192m", "-XX:ActiveProcessorCount=2"))
        if (Runtime.version().feature() >= 25) add("--enable-native-access=ALL-UNNAMED")
        addAll(listOf("-cp", checkNotNull(System.getProperty("selekt.jdbc.fault.classpath"))))
        addAll(listOf(JdbcNodeProcess::class.java.name, database.toString(), journal))
    }).redirectError(artifacts.resolve("process-" + incarnation + ".err").toFile()).start()
    private val input = process.outputStream.bufferedWriter()
    private val reader = thread(isDaemon = true, name = "jdbc-fault-output") {
        Files.newBufferedWriter(artifacts.resolve("process-" + incarnation + ".out")).use { log ->
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    log.write(line)
                    log.newLine()
                    log.flush()
                    receive(line)
                }
            } catch (failure: IOException) {
                log.write("Output closed: " + failure)
            } finally {
                val failure = JdbcRemoteFailure(JdbcOutcome.INFO, "JVM exited before reply")
                ready.completeExceptionally(failure)
                pending.values.forEach { it.completeExceptionally(failure) }
                pending.clear()
            }
        }
    }

    init {
        try {
            ready.get(45, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            crash()
            throw AssertionError("Child failed to start; artifacts: " + artifacts, failure)
        }
    }

    private fun receive(line: String) {
        if (line.startsWith("JDBC_FAULT\t")) {
            val fields = line.split("\t", limit = 4)
            val payload = JdbcNodeProcess.decode(fields[3])
            val future = if (fields[1] == "ready") ready else pending.remove(fields[1])
            when (fields[2]) {
                "OK" -> if (fields[1] == "applied") applied.add(payload) else future?.complete(payload)
                "FAIL" -> future?.completeExceptionally(JdbcRemoteFailure(JdbcOutcome.FAIL, payload))
                else -> {
                    val failure = AssertionError("Unexpected JDBC child error:\n" + payload)
                    unexpected.compareAndSet(null, failure)
                    future?.completeExceptionally(failure)
                }
            }
        }
    }

    @Suppress("ThrowsCount")
    fun request(action: String, payload: String = ""): String {
        unexpected.get()?.let { throw it }
        if (!process.isAlive) throw JdbcRemoteFailure(JdbcOutcome.FAIL, "Process stopped before dispatch")
        val id = sequence.incrementAndGet().toString()
        val future = CompletableFuture<String>()
        pending[id] = future
        try {
            synchronized(input) {
                input.write(id + "\t" + action + "\t" + JdbcNodeProcess.encode(payload))
                input.newLine()
                input.flush()
            }
            return future.get(20, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw checkNotNull(failure.cause)
        } catch (failure: TimeoutException) {
            throw JdbcRemoteFailure(JdbcOutcome.INFO, "Client timed out awaiting " + action)
        } catch (failure: IOException) {
            throw JdbcRemoteFailure(JdbcOutcome.INFO, "Client disconnected: " + failure.message)
        } finally {
            pending.remove(id)
        }
    }

    fun awaitApplied() {
        check(applied.poll(10, TimeUnit.SECONDS) != null) { "Commit did not reach the lost-reply barrier" }
    }

    fun crash() {
        process.destroyForcibly()
        check(process.waitFor(15, TimeUnit.SECONDS)) { "Child did not exit after kill" }
        reader.join(5_000)
        unexpected.get()?.let { throw it }
    }

    override fun close() {
        var interrupted = Thread.interrupted()
        try {
            if (process.isAlive) {
                synchronized(input) {
                    runCatching {
                        input.write("stop\tSTOP\t")
                        input.newLine()
                        input.flush()
                    }
                }
                process.waitFor(15, TimeUnit.SECONDS)
            }
        } catch (failure: InterruptedException) {
            interrupted = true
            throw failure
        } finally {
            try {
                if (process.isAlive) crash()
                reader.join(5_000)
                input.close()
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        unexpected.get()?.let { throw it }
    }
}
