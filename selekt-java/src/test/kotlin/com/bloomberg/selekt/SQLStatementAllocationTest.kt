/*
 * Copyright 2027 Bloomberg Finance L.P.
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

package com.bloomberg.selekt

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class SQLStatementAllocationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun statementPreparationDoesNotDependOnEscapeAnalysis() {
        val bean = ManagementFactory.getThreadMXBean()
        assumeTrue(bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported, "Requires allocation counters")
        val output = directory.resolve("probe.log")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xms64m", "-Xmx64m", "-XX:-DoEscapeAnalysis", "-cp",
            assertNotNull(System.getProperty("selekt.java.allocation.classpath")),
            SQLStatementAllocationProbe::class.java.name
        ).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Statement preparation allocation probe timed out")
            assertEquals(0, process.exitValue(), Files.readString(output))
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Statement preparation allocation probe did not stop")
            }
        }
    }
}

internal object SQLStatementAllocationProbe {
    @Volatile
    private var sink = 0

    @Volatile
    private var informationSink: SQLStatementInformation? = null

    @JvmStatic
    fun main(args: Array<String>) {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        bean.isThreadAllocatedMemoryEnabled = true
        val statements = arrayOf(
            "UPDATE items SET value=2 WHERE id=1", "INSERT INTO items VALUES (1)",
            "DELETE FROM items", "SELECT value FROM items", "BEGIN TRANSACTION", "COMMIT",
            "ROLLBACK /* target */ TRANSACTION TO sp", "-- audit\r\n SAVEPOINT sp"
        )
        repeat(200_000) { sink = classify(statements) }
        val threadId = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(threadId)
        repeat(300_000) { sink = classify(statements) }
        val allocated = bean.getThreadAllocatedBytes(threadId) - before
        println("Classification allocated $allocated bytes for 2,400,000 statements; checksum=$sink")
        check(allocated <= 300_000L * statements.size) { "Classification allocated temporary objects" }
        val names = emptyArray<String>()
        val metadata = emptyArray<ColumnMetadata>()
        repeat(200_000) { informationSink = sqlStatementInformation(false, 0, names, metadata) }
        val beforeMetadata = bean.getThreadAllocatedBytes(threadId)
        repeat(300_000) { informationSink = sqlStatementInformation(false, 0, names, metadata) }
        val metadataBytes = bean.getThreadAllocatedBytes(threadId) - beforeMetadata
        println("Empty writable metadata allocated $metadataBytes bytes for 300,000 preparations")
        check(metadataBytes <= 300_000L) { "Empty writable metadata allocated temporary objects" }
    }

    private fun classify(statements: Array<String>): Int {
        var result = 0
        for (sql in statements) {
            result += sql.resolvedSqlStatementType().ordinal
            if (sql.isRollbackToSavepointClause()) {
                ++result
            }
        }
        return result
    }
}
