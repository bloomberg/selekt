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

package com.bloomberg.selekt

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

internal class ExternalSQLiteFfmCoverageTest {
    private companion object {
        const val SQL_OPEN_READWRITE_OR_CREATE = 6
        const val SQL_ROW = 100
    }

    @TempDir
    lateinit var tempDir: File

    private val sqlite = externalSQLiteSingleton()
    private val externalType = Class.forName("com.bloomberg.selekt.ExternalSQLite")
    private val normalizedSqlHandle by lazy {
        val symbol = SymbolLookup.loaderLookup().find("sqlite3_normalized_sql").orElseThrow()
        Linker.nativeLinker().downcallHandle(
            symbol,
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
        )
    }

    @Test
    fun `configured singleton overload retains the singleton`() {
        assertSame(sqlite, externalSQLiteSingleton(SQLiteConfiguration(1)))
    }

    @Test
    fun `prepare keeps output pointer alive when SQL grows the allocation slab`() {
        val dbHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.openV2(":memory:", SQL_OPEN_READWRITE_OR_CREATE, dbHolder))
        val statementHolder = LongArray(1)
        val sql = "SELECT '${"x".repeat(8_192)}'"
        try {
            assertEquals(SQL_OK, sqlite.prepareV2(dbHolder.single(), sql, sql.length, statementHolder))
        } finally {
            statementHolder.single().takeIf { it != 0L }?.let(sqlite::finalize)
            sqlite.closeV2(dbHolder.single())
        }
    }

    @Test
    fun `failed opens close returned database handles`() {
        val inaccessiblePath = File(tempDir, "missing/database.db").absolutePath
        assertTrue(sqlite.openV2(inaccessiblePath, SQL_OPEN_READWRITE_OR_CREATE, LongArray(1)) != SQL_OK)
        val memoryBefore = sqlite.memoryUsed()

        repeat(100) {
            val holder = LongArray(1)
            assertTrue(sqlite.openV2(inaccessiblePath, SQL_OPEN_READWRITE_OR_CREATE, holder) != SQL_OK)
            assertEquals(0L, holder.single())
        }

        assertEquals(memoryBefore, sqlite.memoryUsed())
    }

    @Test
    fun `empty cursor window native result codes are translated`() {
        assertFailsWith<OutOfMemoryError> { emptyCursorWindow(-2) }
        assertFailsWith<OutOfMemoryError> { emptyCursorWindow(-3) }
        assertFailsWith<IllegalStateException> { emptyCursorWindow(-4) }
        assertFailsWith<IllegalArgumentException> { emptyCursorWindow(-5) }
        assertNull(emptyCursorWindow(0))
    }

    @Test
    fun `secret allocation pointer is validated`() {
        assertEquals(1L, invokeExternalKt("requireSecretPointer", 1L))
        assertFailsWith<OutOfMemoryError> { invokeExternalKt("requireSecretPointer", 0L) }
    }

    @Test
    fun `callback failure stack grows beyond its initial capacity`() {
        val type = Class.forName("com.bloomberg.selekt.ExternalSQLite\$CallbackFailureStack")
        val constructor = type.getDeclaredConstructor().apply { trySetAccessible() }
        val enter = type.getDeclaredMethod("enter").apply { trySetAccessible() }
        val leave = type.getDeclaredMethod("leave", Int::class.javaPrimitiveType).apply { trySetAccessible() }
        val stack = constructor.newInstance()
        val scopes = List(5) { enter.invoke(stack) as Int }

        scopes.asReversed().forEach { assertNull(leave.invoke(stack, it)) }
    }

    @Test
    fun `callback failure bookkeeping only runs while a callback delegate is active`() {
        val subject = newExternalSQLite(CursorWindowOwnershipRegistry())
        val callbackFailures = externalType.getDeclaredField("callbackFailures").run {
            trySetAccessible()
            get(subject) as ThreadLocal<*>
        }
        val databases = LongArray(2)
        databases.indices.forEach {
            val holder = LongArray(1)
            assertEquals(SQL_OK, subject.openV2(":memory:", SQL_OPEN_READWRITE_OR_CREATE, holder))
            databases[it] = holder.single()
        }
        val listener = object : SQLCommitListener {
            override fun onCommit(): Int = 0

            override fun onRollback() = Unit
        }
        try {
            callbackFailures.remove()
            prepareAndFinalize(subject, databases[0])
            assertNull(callbackFailures.get())

            subject.progressHandler(databases[0], 1) { 0 }
            callbackFailures.remove()
            prepareAndFinalize(subject, databases[0])
            assertNotNull(callbackFailures.get())

            assertEquals(SQL_OK, subject.commitHook(databases[1], true, listener))
            subject.progressHandler(databases[0], 0, null)
            callbackFailures.remove()
            prepareAndFinalize(subject, databases[0])
            assertNotNull(callbackFailures.get())

            assertEquals(SQL_OK, subject.commitHook(databases[1], false, null))
            callbackFailures.remove()
            prepareAndFinalize(subject, databases[0])
            assertNull(callbackFailures.get())
        } finally {
            subject.progressHandler(databases[0], 0, null)
            subject.commitHook(databases[1], false, null)
            databases.forEach(subject::closeV2)
            callbackFailures.remove()
        }
    }

    @Test
    fun `statement segments accept explicit and absent attachments`() = withStatement { statement ->
        assertEquals(SQL_ROW, sqlite.step(StatementHandle(statement)))
        assertEquals(SQL_OK, sqlite.reset(statement))
        assertEquals(SQL_ROW, sqlite.step(StatementHandle(statement, java.lang.foreign.MemorySegment.ofAddress(statement))))
    }

    @Test
    fun `UTF8 allocation is released when a closed statement segment rejects a bind`() = withStatement { statement ->
        val arena = Arena.ofConfined()
        val closedSegment = arena.allocate(1)
        arena.close()

        assertFailsWith<IllegalStateException> {
            sqlite.bindText(StatementHandle(statement, closedSegment), 1, "café")
        }
    }

    @Test
    fun `SQLite heap pressure uses the transient UTF8 fallback`() = withStatement { statement ->
        val hardLimit = externalType.getDeclaredField("sqlite3_hard_heap_limit64").run {
            trySetAccessible()
            get(null) as MethodHandle
        }
        hardLimit.invokeWithArguments(1L)
        try {
            sqlite.bindText(statement, 1, "café")
        } finally {
            hardLimit.invokeWithArguments(0L)
        }
    }

    @Test
    fun `null SQL pointer decodes as an empty string`() {
        assertEquals("", sqlite.sql(0L))
    }

    @Test
    fun `native SQL normalization removes trace-sensitive values`() {
        assertNormalized(
            "SELECT 'trace-secret', 42, x'CAFE', :private_parameter /* secret-comment */",
            sensitiveValues = listOf("trace-secret", "42", "CAFE", "private_parameter", "secret-comment"),
            retainedStructure = listOf("SELECT")
        )
        assertNormalized(
            "PRAGMA key = 'pragma-secret'",
            sensitiveValues = listOf("pragma-secret"),
            retainedStructure = listOf("PRAGMA", "KEY")
        )
        assertNormalized(
            "ATTACH DATABASE 'secret.db' AS attached KEY 'attach-secret'",
            sensitiveValues = listOf("secret.db", "attach-secret"),
            retainedStructure = listOf("ATTACH", "DATABASE", "attached", "KEY")
        )
    }

    @Test
    fun `cursor ownership failures release or reject native buffers`() = withStatement { statement ->
        val registry = mock<CursorWindowOwnershipRegistry>()
        val subject = newExternalSQLite(registry)
        whenever(registry.register(any())).thenThrow(IllegalStateException("registration failed"))
        assertFailsWith<IllegalStateException> {
            (subject as INativeCursorWindowSQLite).fillCursorWindow(statement, 0, 1, false)
        }

        val unowned = ByteBuffer.allocateDirect(8)
        whenever(registry.consume(unowned)).thenReturn(unowned)
        val failure = assertFailsWith<IllegalStateException> {
            (subject as INativeCursorWindowSQLite).freeCursorWindow(unowned)
        }
        assertTrue(failure.message.orEmpty().contains("ownership"))
    }

    private fun emptyCursorWindow(result: Long): ByteBuffer? = try {
        invokeExternalKt("emptyCursorWindow", result) as ByteBuffer?
    } catch (failure: InvocationTargetException) {
        throw checkNotNull(failure.cause)
    }

    private fun invokeExternalKt(name: String, argument: Long): Any? = try {
        Class.forName("com.bloomberg.selekt.ExternalSQLiteKt")
            .getDeclaredMethod(name, Long::class.javaPrimitiveType)
            .invoke(null, argument)
    } catch (failure: InvocationTargetException) {
        throw checkNotNull(failure.cause)
    }

    private fun newExternalSQLite(registry: CursorWindowOwnershipRegistry): IExternalSQLite =
        externalType.getDeclaredConstructor(
            SQLiteConfiguration::class.java,
            Function0::class.java,
            CursorWindowOwnershipRegistry::class.java
        ).apply { trySetAccessible() }
            .newInstance(SQLiteConfiguration(), { Unit }, registry) as IExternalSQLite

    private fun prepareAndFinalize(sqlite: IExternalSQLite, database: Long) {
        val statementHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(database, "SELECT 1", 8, statementHolder))
        assertEquals(SQL_OK, sqlite.finalize(statementHolder.single()))
    }

    private fun assertNormalized(
        sql: String,
        sensitiveValues: List<String>,
        retainedStructure: List<String>
    ) {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(
                File.createTempFile("normalized-", ".db", tempDir).absolutePath,
                SQL_OPEN_READWRITE_OR_CREATE,
                dbHolder
            )
        )
        val statementHolder = LongArray(1)
        try {
            assertEquals(SQL_OK, sqlite.prepareV2(dbHolder.single(), sql, sql.length, statementHolder))
            val pointer = normalizedSqlHandle.invoke(MemorySegment.ofAddress(statementHolder.single())) as MemorySegment
            assertTrue(pointer.address() != 0L)
            val normalized = pointer.reinterpret(Long.MAX_VALUE).getString(0)
            assertTrue("?" in normalized, "Expected normalized placeholders in: $normalized")
            sensitiveValues.forEach {
                assertFalse(it in normalized, "Sensitive value '$it' remained in: $normalized")
            }
            retainedStructure.forEach {
                assertTrue(it in normalized, "SQL structure '$it' missing from: $normalized")
            }
        } finally {
            statementHolder.single().takeIf { it != 0L }?.let(sqlite::finalize)
            sqlite.closeV2(dbHolder.single())
        }
    }

    private inline fun withStatement(block: (Long) -> Unit) {
        val dbHolder = LongArray(1)
        assertEquals(
            SQL_OK,
            sqlite.openV2(File(tempDir, "coverage.db").absolutePath, SQL_OPEN_READWRITE_OR_CREATE, dbHolder)
        )
        val statementHolder = LongArray(1)
        assertEquals(SQL_OK, sqlite.prepareV2(dbHolder.single(), "SELECT 1", 8, statementHolder))
        try {
            block(statementHolder.single())
        } finally {
            sqlite.finalize(statementHolder.single())
            sqlite.closeV2(dbHolder.single())
        }
    }
}
