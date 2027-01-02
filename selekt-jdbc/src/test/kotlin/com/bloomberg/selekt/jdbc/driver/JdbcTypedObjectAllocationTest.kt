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

package com.bloomberg.selekt.jdbc.driver

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcTypedObjectAllocationTest {
    @ParameterizedTest
    @CsvSource("1024, 1003, 16", "1024.75, 1003, 16", "1024, 1005, 16", "1024.75, 1005, 16")
    fun typedIntegralReadDoesNotAllocateIntermediateBoxes(sqlValue: String, cursorType: Int, bytesPerRead: Long) {
        assertTypedReadAllocation(sqlValue, cursorType, bytesPerRead)
    }

    @ParameterizedTest
    @ValueSource(ints = [1003, 1005])
    fun typedLongReadDoesNotAllocateAnIntermediateBox(cursorType: Int) {
        assertTypedReadAllocation("1024", cursorType, 24, "LONG")
    }

    private fun assertTypedReadAllocation(
        sqlValue: String,
        cursorType: Int,
        bytesPerRead: Long,
        target: String = "INT"
    ) {
        val bean = ManagementFactory.getThreadMXBean()
        assumeTrue(bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported, "Requires allocation counters")

        val directory = Files.createTempDirectory("selekt-typed-allocation-")
        val output = directory.resolve("probe.log")
        val command = mutableListOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xms64m", "-Xmx64m", "-Djava.io.tmpdir=$directory"
        )
        if (Runtime.version().feature() >= 25) {
            command.add("--enable-native-access=ALL-UNNAMED")
        }
        command.addAll(listOf(
            "-cp", assertNotNull(System.getProperty("selekt.jdbc.allocation.classpath")),
            JdbcTypedObjectAllocationBenchmark::class.java.name, sqlValue, cursorType.toString(),
            bytesPerRead.toString(), target
        ))
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "Allocation probe timed out")
            assertEquals(0, process.exitValue(), Files.readString(output))
        } finally {
            stopProcess(process)
            directory.toFile().deleteRecursively()
        }
    }

    private fun stopProcess(process: Process) {
        if (process.isAlive) {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly().waitFor()
        }
    }
}
