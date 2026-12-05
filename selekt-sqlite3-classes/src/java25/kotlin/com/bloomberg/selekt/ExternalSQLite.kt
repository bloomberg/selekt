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

import com.bloomberg.selekt.commons.loadLibrary
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_DOUBLE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.NotThreadSafe
import kotlin.concurrent.withLock

fun externalSQLiteSingleton() = externalSQLiteSingleton(SQLiteConfiguration())

fun externalSQLiteSingleton(
    configuration: SQLiteConfiguration = SQLiteConfiguration()
) = ExternalSQLite.Singleton(configuration) {}

internal fun emptyCursorWindow(result: Long): ByteBuffer? = when (result) {
    -2L -> throw OutOfMemoryError("fillCursorWindow")
    -3L -> throw OutOfMemoryError("Cursor window exceeds the maximum Java buffer capacity")
    -4L -> error("Unexpected failure while filling cursor window")
    -5L -> throw IllegalArgumentException("Cursor window bounds must be valid")
    -6L -> error("Cursor row exceeds the configured window byte size; use a forward-only cursor")
    else -> null
}

internal fun requireSecretPointer(pointer: Long): Long {
    if (pointer == 0L) {
        throw OutOfMemoryError("allocateSecret")
    }
    return pointer
}

private val NATIVE_READER: MemorySegment = MemorySegment.ofAddress(0L).reinterpret(Long.MAX_VALUE)

@Suppress("NOTHING_TO_INLINE")
private inline fun MemorySegment.getConfinedString(): String = address().let {
    if (it == 0L) {
        ""
    } else {
        NATIVE_READER.getString(it)
    }
}

@Suppress("NOTHING_TO_INLINE")
private inline fun MemorySegment.getNullableConfinedString(): String? = address().let {
    if (it == 0L) {
        null
    } else {
        NATIVE_READER.getString(it)
    }
}

internal inline fun <T> MemorySegment.useSQLiteAllocation(
    free: (MemorySegment) -> Unit,
    block: MemorySegment.() -> T
): T = try {
    block()
} finally {
    free(this)
}

@Suppress("Detekt.LongParameterList", "Detekt.TooManyFunctions")
internal class ExternalSQLite(
    configuration: SQLiteConfiguration,
    loader: () -> Unit,
    private val cursorWindowOwnership: CursorWindowOwnershipRegistry = CursorWindowOwnershipRegistry()
) : IExternalSQLite, INativeCursorWindowSQLite {
    private val callbackRegistryLock = ReentrantLock()
    @GuardedBy("callbackRegistryLock")
    private val activeListeners = mutableMapOf<Long, CommitHookRegistration>()
    @GuardedBy("callbackRegistryLock")
    private val progressHandlerRegistrations = mutableMapOf<Long, ProgressHandlerRegistration>()
    @Volatile
    private var callbacksMayRun = false
    private val callbackFailures = ThreadLocal<CallbackFailureStack>()

    @NotThreadSafe
    private class StatementAttachment(pointer: Long) {
        class TextBatchDescriptors(
            private val arena: Arena,
            val pointers: MemorySegment,
            val lengths: MemorySegment,
            val capacity: Int
        ) {
            fun close() = arena.close()
        }

        private val statementArena = Arena.ofShared()
        val statement: MemorySegment = MemorySegment.ofAddress(pointer)
        var asciiText: MemorySegment? = statementArena.allocate(ASCII_BIND_BUFFER_SIZE.toLong())
            private set
        private var textReadBuffer: ByteArray? = null
        private var exactTextColumns = BooleanArray(0)
        private var textBatchDescriptors: TextBatchDescriptors? = null

        fun textReadBuffer(index: Int, size: Int): ByteArray? {
            if (index < exactTextColumns.size && exactTextColumns[index]) {
                return null
            }
            val current = textReadBuffer
            return when {
                size == 0 -> EMPTY_BYTE_ARRAY
                current != null && current.size >= size -> current
                size > MAX_RETAINED_TEXT_READ_BUFFER_SIZE -> ByteArray(size)
                else -> {
                    var capacity = maxOf(INITIAL_TEXT_READ_BUFFER_SIZE, current?.size ?: 0)
                    while (capacity < size) {
                        capacity *= 2
                    }
                    current?.fill(0)
                    ByteArray(capacity).also { textReadBuffer = it }
                }
            }
        }

        fun recordTextRead(index: Int, byteSize: Int, value: String) {
            // A shorter decoded value proves multibyte UTF-8. Exact-sized arrays are faster for those values on JDK 25.
            // Equality is only a performance hint: both paths still use the same length-bounded UTF-8 decoder.
            if (value.length != byteSize) {
                if (index >= exactTextColumns.size) {
                    exactTextColumns = exactTextColumns.copyOf(index + 1)
                }
                exactTextColumns[index] = true
            }
        }

        fun requiresExactTextRead(index: Int): Boolean =
            index >= 0 && index < exactTextColumns.size && exactTextColumns[index]

        fun hasExactTextReads(): Boolean = exactTextColumns.isNotEmpty()

        fun textBatchDescriptors(count: Int): TextBatchDescriptors {
            val current = textBatchDescriptors
            if (current != null && current.capacity >= count) {
                return current
            }
            val arena = Arena.ofShared()
            try {
                val pointers = arena.allocate(
                    Math.multiplyExact(ADDRESS.byteSize(), count.toLong()),
                    ADDRESS.byteAlignment()
                )
                val lengths = arena.allocate(
                    Math.multiplyExact(JAVA_INT.byteSize(), count.toLong()),
                    JAVA_INT.byteAlignment()
                )
                return TextBatchDescriptors(arena, pointers, lengths, count).also { descriptors ->
                    textBatchDescriptors?.close()
                    textBatchDescriptors = descriptors
                }
            } catch (exception: Throwable) {
                arena.close()
                throw exception
            }
        }

        fun wipeAsciiText() {
            asciiText?.fill(0)
        }

        fun release() {
            try {
                wipeAsciiText()
                textReadBuffer?.fill(0)
            } finally {
                asciiText = null
                textReadBuffer = null
                exactTextColumns = BooleanArray(0)
                textBatchDescriptors?.close()
                textBatchDescriptors = null
                statementArena.close()
            }
        }
    }

    private class CallbackFailureStack {
        private var failures = arrayOfNulls<Throwable>(INITIAL_CALLBACK_DEPTH)
        private var secondaryFailures = arrayOfNulls<Throwable>(INITIAL_CALLBACK_DEPTH)
        private var depth = 0

        fun enter(): Int {
            if (depth == failures.size) {
                failures = failures.copyOf(failures.size shl 1)
                secondaryFailures = secondaryFailures.copyOf(secondaryFailures.size shl 1)
            }
            failures[depth] = null
            secondaryFailures[depth] = null
            return depth++
        }

        fun record(failure: Throwable) {
            if (depth > 0) {
                val scope = depth - 1
                when {
                    failures[scope] == null -> failures[scope] = failure
                    failures[scope] !== failure && secondaryFailures[scope] == null -> {
                        secondaryFailures[scope] = failure
                    }
                }
            }
        }

        fun leave(scope: Int): Throwable? {
            check(scope == depth - 1)
            val failure = failures[scope]
            val secondaryFailure = secondaryFailures[scope]
            failures[scope] = null
            secondaryFailures[scope] = null
            depth--
            if (failure != null && secondaryFailure != null) {
                try {
                    failure.addSuppressed(secondaryFailure)
                } catch (_: Throwable) { /* Preserve the primary failure. */ }
            }
            return failure
        }
    }

    private data class CommitHookRegistration(
        val commitStub: MemorySegment,
        val rollbackStub: MemorySegment,
        val arena: Arena
    )

    private data class ProgressHandlerRegistration(
        val dispatcher: ProgressHandlerDispatcher,
        val stub: MemorySegment,
        val arena: Arena
    ) {
        fun close() {
            dispatcher.delegate = null
            arena.close()
        }
    }

    private inner class CommitHookDispatcher(
        private val delegate: SQLCommitListener
    ) : SQLCommitListener {
        override fun onCommit(): Int = try {
            delegate.onCommit()
        } catch (failure: Throwable) {
            recordCallbackFailure(failure)
            1
        }

        override fun onRollback() {
            try {
                delegate.onRollback()
            } catch (failure: Throwable) {
                recordCallbackFailure(failure)
            }
        }
    }

    private inner class ProgressHandlerDispatcher(
        @Volatile var delegate: SQLProgressHandler?
    ) : SQLProgressHandler {
        override fun onProgress(): Int = try {
            delegate?.onProgress() ?: 1
        } catch (failure: Throwable) {
            recordCallbackFailure(failure)
            1
        }
    }

    private fun recordCallbackFailure(failure: Throwable) {
        callbackFailures.get()?.record(failure)
    }

    @GuardedBy("callbackRegistryLock")
    private fun refreshCallbacksMayRun() {
        callbacksMayRun = activeListeners.isNotEmpty() ||
            progressHandlerRegistrations.values.any { it.dispatcher.delegate != null }
    }

    private inline fun <T> withCallbackRegistryLock(block: () -> T): T = callbackRegistryLock.withLock {
        callbacksMayRun = true
        try {
            block()
        } finally {
            refreshCallbacksMayRun()
        }
    }

    private inline fun <T> withCallbackFailurePropagation(block: () -> T): T {
        if (!callbacksMayRun) {
            return block()
        }
        val failures = callbackFailures.get() ?: CallbackFailureStack().also(callbackFailures::set)
        val scope = failures.enter()
        val result = try {
            block()
        } catch (nativeFailure: Throwable) {
            val callbackFailure = failures.leave(scope)
            if (callbackFailure != null && callbackFailure !== nativeFailure) {
                callbackFailure.addSuppressed(nativeFailure)
                throw callbackFailure
            }
            throw nativeFailure
        }
        failures.leave(scope)?.let { throw it }
        return result
    }

    init {
        loader()
        nativeInit(configuration.softHeapLimit)
    }

    internal object Singleton {
        private val lock = ReentrantLock()

        @Volatile
        private var instance: IExternalSQLite? = null

        operator fun invoke(
            configuration: SQLiteConfiguration,
            loader: () -> Unit
        ): IExternalSQLite = instance ?: lock.withLock {
            instance ?: ExternalSQLite(configuration, loader).also { instance = it }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> withScopedArena(block: () -> T): T = if (SCOPED_SLAB.isBound()) {
        block()
    } else {
        SlabArena().use { slab ->
            ScopedValue.where(SCOPED_SLAB, slab).call<T, Throwable>(block)
        }
    }

    override fun withScopedIntArena(action: ScopedIntAction): Int = if (SCOPED_SLAB.isBound()) {
        action.run()
    } else {
        withScopedArena(action::run)
    }

    private inline fun <T> withSlab(block: (SlabArena) -> T): T = if (SCOPED_SLAB.isBound()) {
        val slab = SCOPED_SLAB.get()
        if (slab.inUse) {
            // A callback may reenter while native code still holds pointers into the scoped slab.
            SlabArena().use(block)
        } else {
            slab.reset()
            slab.inUse = true
            try {
                block(slab)
            } finally {
                slab.inUse = false
            }
        }
    } else {
        SlabArena().use(block)
    }

    private fun requireRawKeyLength(length: Int) {
        require(length == KEY_LENGTH) { "Key must be $KEY_LENGTH bytes in size." }
    }

    private fun requireRawKeyLength(key: ByteArray, length: Int) {
        requireRawKeyLength(length)
        require(key.size == length) { "Key array size must match the declared length." }
    }

    private fun requireRegisteredSecret(result: SQLCode): SQLCode {
        require(result != SQL_MISMATCH) {
            "Secret pointer must reference a live allocation whose size matches the key length."
        }
        return result
    }

    private fun registeredRawKey(db: Long, pointer: Long, length: Int): SQLCode {
        requireRawKeyLength(length)
        return requireRegisteredSecret(
            selekt_secret_key.invoke(
                MemorySegment.ofAddress(db),
                MemorySegment.ofAddress(pointer),
                length
            ) as Int
        )
    }

    private fun requireArrayLength(operation: String, arraySize: Int, length: Int) {
        if (length !in 0..arraySize) {
            throw IndexOutOfBoundsException("$operation: length is out of bounds.")
        }
    }

    private fun requireOutputHolder(operation: String, holderSize: Int) {
        if (holderSize < 1) {
            throw IndexOutOfBoundsException("$operation: holder must contain at least one element.")
        }
    }

    private inline fun publishAddress(
        holder: LongArray,
        pointer: MemorySegment,
        release: (MemorySegment) -> Unit
    ) {
        try {
            holder[0] = pointer.address()
        } catch (@Suppress("TooGenericExceptionCaught") throwable: Throwable) {
            release(pointer)
            throw throwable
        }
    }

    private fun databaseSegment(db: DatabaseHandle): MemorySegment =
        (db.attachment as? MemorySegment) ?: MemorySegment.ofAddress(db.pointer)

    private fun statementSegment(statement: StatementHandle): MemorySegment = when (val attachment = statement.attachment) {
        is StatementAttachment -> attachment.statement
        is MemorySegment -> attachment
        else -> MemorySegment.ofAddress(statement.pointer)
    }

    private fun StatementHandle.wipeAsciiText() {
        (attachment as? StatementAttachment)?.wipeAsciiText()
    }

    private fun blobSegment(blob: BlobHandle): MemorySegment =
        (blob.attachment as? MemorySegment) ?: MemorySegment.ofAddress(blob.pointer)

    override fun newDatabaseHandle(pointer: Long): DatabaseHandle =
        DatabaseHandle(pointer, if (pointer != 0L) {
            MemorySegment.ofAddress(pointer)
        } else {
            null
        })

    override fun newStatementHandle(pointer: Long): StatementHandle =
        StatementHandle(pointer, if (pointer != 0L) {
            StatementAttachment(pointer)
        } else {
            null
        })

    override fun newBlobHandle(pointer: Long): BlobHandle =
        BlobHandle(pointer, if (pointer != 0L) {
            MemorySegment.ofAddress(pointer)
        } else {
            null
        })

    override fun allocateSecret(size: Int): Long {
        require(size > 0) { "Secret size must be positive." }
        return requireSecretPointer((selekt_secret_alloc.invoke(size) as MemorySegment).address())
    }

    override fun freeSecret(pointer: Long, size: Int) {
        require(size > 0) { "Secret size must be positive." }
        val result = selekt_secret_free.invoke(MemorySegment.ofAddress(pointer), size) as Int
        require(result == SQL_OK) {
            "Secret size must match the allocation size."
        }
    }

    override fun storeSecret(pointer: Long, capacity: Int, source: ByteArray, length: Int) {
        requireArrayLength("storeSecret", source.size, length)
        if (capacity < 0 || length > capacity) {
            throw IndexOutOfBoundsException("storeSecret: length is out of bounds.")
        }
        val result = withSlab { slab ->
            val nativeSource = slab.allocate(length.toLong())
            try {
                MemorySegment.copy(source, 0, nativeSource, JAVA_BYTE, 0, length)
                selekt_secret_store.invoke(
                    MemorySegment.ofAddress(pointer),
                    capacity,
                    nativeSource,
                    length
                ) as Int
            } finally {
                nativeSource.fill(0)
            }
        }
        if (result != SQL_OK) {
            throw IndexOutOfBoundsException("storeSecret: capacity does not match the allocation size.")
        }
    }

    override fun bindBlob(statement: StatementHandle, index: Int, blob: ByteArray, length: Int): SQLCode {
        requireArrayLength("bindBlob", blob.size, length)
        return bindBlob(statementSegment(statement), index, blob, length)
    }

    override fun bindDouble(statement: StatementHandle, index: Int, value: Double): SQLCode =
        sqlite3_bind_double.invoke(statementSegment(statement), index, value) as Int

    override fun bindInt(statement: StatementHandle, index: Int, value: Int): SQLCode =
        sqlite3_bind_int.invoke(statementSegment(statement), index, value) as Int

    override fun bindInt64(statement: StatementHandle, index: Int, value: Long): SQLCode =
        sqlite3_bind_int64.invoke(statementSegment(statement), index, value) as Int

    override fun bindNull(statement: StatementHandle, index: Int): SQLCode =
        sqlite3_bind_null.invoke(statementSegment(statement), index) as Int

    override fun bindParameterCount(statement: StatementHandle): Int =
        sqlite3_bind_parameter_count.invoke(statementSegment(statement)) as Int

    override fun bindParameterIndex(statement: StatementHandle, name: String): Int = withSlab { slab ->
        sqlite3_bind_parameter_index.invoke(statementSegment(statement), slab.allocateFrom(name)) as Int
    }

    override fun bindText(statement: StatementHandle, index: Int, value: String): SQLCode =
        bindTextUtf8(statementSegment(statement), index, value)

    override fun bindText(
        statement: StatementHandle,
        index: Int,
        value: String,
        utf8TextParameters: BooleanArray
    ): SQLCode {
        val attachment = statement.attachment as? StatementAttachment
        return bindText(
            statementSegment(statement),
            index,
            value,
            utf8TextParameters,
            attachment?.asciiText
        )
    }

    override fun bindTextAscii(statement: StatementHandle, index: Int, value: String): SQLCode {
        val attachment = statement.attachment as? StatementAttachment
        return bindTextAscii(statementSegment(statement), index, value, attachment?.asciiText)
    }

    override fun bindZeroBlob(
        statement: StatementHandle,
        index: Int,
        length: Int
    ): SQLCode = sqlite3_bind_zeroblob.invoke(statementSegment(statement), index, length) as Int

    override fun clearBindings(statement: StatementHandle): SQLCode = try {
        sqlite3_clear_bindings.invoke(statementSegment(statement)) as Int
    } finally {
        statement.wipeAsciiText()
    }

    override fun finalize(statement: StatementHandle): SQLCode = try {
        withCallbackFailurePropagation {
            sqlite3_finalize.invoke(statementSegment(statement)) as Int
        }
    } finally {
        (statement.attachment as? StatementAttachment)?.release()
    }

    override fun columnBlob(statement: StatementHandle, index: Int): ByteArray? {
        return columnBlob(statementSegment(statement), index)
    }

    override fun columnBytes(statement: StatementHandle, index: Int): Int =
        sqlite3_column_bytes.invoke(statementSegment(statement), index) as Int

    override fun columnCount(statement: StatementHandle): Int =
        sqlite3_column_count.invoke(statementSegment(statement)) as Int

    override fun columnDatabaseName(statement: StatementHandle, index: Int): String? =
        (sqlite3_column_database_name.invoke(statementSegment(statement), index) as MemorySegment)
            .getNullableConfinedString()

    override fun columnDeclType(statement: StatementHandle, index: Int): String? =
        (sqlite3_column_decltype.invoke(statementSegment(statement), index) as MemorySegment).getNullableConfinedString()

    override fun columnDouble(statement: StatementHandle, index: Int): Double =
        sqlite3_column_double.invoke(statementSegment(statement), index) as Double

    override fun columnInt(statement: StatementHandle, index: Int): Int =
        sqlite3_column_int.invoke(statementSegment(statement), index) as Int

    override fun columnInt64(statement: StatementHandle, index: Int): Long =
        sqlite3_column_int64.invoke(statementSegment(statement), index) as Long

    override fun columnName(statement: StatementHandle, index: Int): String =
        (sqlite3_column_name.invoke(statementSegment(statement), index) as MemorySegment).run(MemorySegment::getConfinedString)

    override fun columnOriginName(statement: StatementHandle, index: Int): String? =
        (sqlite3_column_origin_name.invoke(statementSegment(statement), index) as MemorySegment).getNullableConfinedString()

    override fun columnTableName(statement: StatementHandle, index: Int): String? =
        (sqlite3_column_table_name.invoke(statementSegment(statement), index) as MemorySegment).getNullableConfinedString()

    override fun columnText(statement: StatementHandle, index: Int): String? = columnText(
        statementSegment(statement),
        index,
        statement.attachment as? StatementAttachment
    )

    override fun columnTexts(
        statement: StatementHandle,
        firstIndex: Int,
        destination: Array<String?>
    ) {
        if (destination.isEmpty()) {
            return
        }
        val attachment = statement.attachment as? StatementAttachment
        if (attachment == null) {
            super<IExternalSQLite>.columnTexts(statement, firstIndex, destination)
            return
        }
        val statementSegment = statementSegment(statement)
        if (!attachment.hasExactTextReads()) {
            if (destination.size == 1) {
                destination[0] = columnText(statementSegment, firstIndex, attachment)
            } else {
                columnTexts(statementSegment, firstIndex, destination, 0, destination.size, attachment)
            }
            return
        }
        var destinationOffset = 0
        while (destinationOffset < destination.size) {
            val columnIndex = firstIndex + destinationOffset
            if (attachment.requiresExactTextRead(columnIndex)) {
                destination[destinationOffset] = columnText(statementSegment, columnIndex, attachment)
                ++destinationOffset
                continue
            }
            var runEnd = destinationOffset + 1
            while (
                runEnd < destination.size &&
                !attachment.requiresExactTextRead(firstIndex + runEnd)
            ) {
                ++runEnd
            }
            val count = runEnd - destinationOffset
            if (count == 1) {
                destination[destinationOffset] = columnText(statementSegment, columnIndex, attachment)
            } else {
                columnTexts(
                    statementSegment,
                    columnIndex,
                    destination,
                    destinationOffset,
                    count,
                    attachment
                )
            }
            destinationOffset = runEnd
        }
    }

    private fun columnTexts(
        statement: MemorySegment,
        firstIndex: Int,
        destination: Array<String?>,
        destinationOffset: Int,
        count: Int,
        attachment: StatementAttachment
    ) {
        val descriptors = attachment.textBatchDescriptors(count)
        selekt_column_text_batch.invoke(
            statement,
            firstIndex,
            count,
            descriptors.pointers,
            descriptors.lengths
        )
        for (offset in 0 until count) {
            val address = descriptors.pointers.getAtIndex(ADDRESS, offset.toLong()).address()
            val size = descriptors.lengths.getAtIndex(JAVA_INT, offset.toLong())
            destination[destinationOffset + offset] = columnText(address, size, firstIndex + offset, attachment)
        }
    }

    override fun columnType(statement: StatementHandle, index: Int): SQLDataType =
        sqlite3_column_type.invoke(statementSegment(statement), index) as Int

    override fun statementBusy(statement: StatementHandle): Int =
        sqlite3_stmt_busy.invoke(statementSegment(statement)) as Int

    override fun statementReadOnly(statement: StatementHandle): Int =
        sqlite3_stmt_readonly.invoke(statementSegment(statement)) as Int

    override fun reset(statement: StatementHandle): SQLCode = withCallbackFailurePropagation {
        sqlite3_reset.invoke(statementSegment(statement)) as Int
    }

    override fun resetAndClearBindings(statement: StatementHandle): SQLCode = try {
        withCallbackFailurePropagation {
            sqlite3_reset_and_clear_bindings.invoke(statementSegment(statement)) as Int
        }
    } finally {
        statement.wipeAsciiText()
    }

    override fun step(statement: StatementHandle): SQLCode = withCallbackFailurePropagation {
        sqlite3_step.invoke(statementSegment(statement)) as Int
    }

    override fun databaseHandle(statement: StatementHandle): Long =
        (sqlite3_db_handle.invoke(statementSegment(statement)) as MemorySegment).address()

    override fun blobBytes(blob: BlobHandle): Int = sqlite3_blob_bytes.invoke(blobSegment(blob)) as Int

    override fun blobClose(blob: BlobHandle): SQLCode = withCallbackFailurePropagation {
        sqlite3_blob_close.invoke(blobSegment(blob)) as Int
    }

    override fun blobRead(
        blob: BlobHandle,
        offset: Int,
        destination: ByteArray,
        destinationOffset: Int,
        length: Int
    ): SQLCode = withSlab { slab ->
        val buffer = slab.allocate(length.toLong())
        val result = sqlite3_blob_read.invoke(blobSegment(blob), buffer, length, offset) as Int
        if (result == 0) {
            MemorySegment.copy(buffer, JAVA_BYTE, 0, destination, destinationOffset, length)
        }
        result
    }

    override fun blobReopen(blob: BlobHandle, row: Long): SQLCode = withCallbackFailurePropagation {
        sqlite3_blob_reopen.invoke(blobSegment(blob), row) as Int
    }

    override fun blobWrite(
        blob: BlobHandle,
        offset: Int,
        source: ByteArray,
        sourceOffset: Int,
        length: Int
    ): SQLCode = withSlab { slab ->
        val buffer = slab.allocate(length.toLong())
        MemorySegment.copy(source, sourceOffset, buffer, JAVA_BYTE, 0, length)
        sqlite3_blob_write.invoke(blobSegment(blob), buffer, length, offset) as Int
    }

    override fun blobOpen(
        db: DatabaseHandle,
        name: String,
        table: String,
        column: String,
        row: Long,
        flags: Int,
        holder: LongArray
    ): SQLCode {
        requireOutputHolder("blobOpen", holder.size)
        return withSlab { slab ->
            val nameSegment = slab.allocateFrom(name)
            val tableSegment = slab.allocateFrom(table)
            val columnSegment = slab.allocateFrom(column)
            val blobPointer = slab.allocate(ADDRESS)
            val result = sqlite3_blob_open.invoke(
                databaseSegment(db),
                nameSegment,
                tableSegment,
                columnSegment,
                row,
                flags,
                blobPointer
            ) as Int
            if (result == 0) {
                publishAddress(holder, blobPointer.get(ADDRESS, 0), sqlite3_blob_close::invoke)
            }
            result
        }
    }

    override fun bindBlob(
        statement: Long,
        index: Int,
        blob: ByteArray,
        length: Int
    ): SQLCode {
        requireArrayLength("bindBlob", blob.size, length)
        return bindBlob(MemorySegment.ofAddress(statement), index, blob, length)
    }

    override fun bindDouble(
        statement: Long,
        index: Int,
        value: Double
    ): SQLCode = sqlite3_bind_double.invoke(
        MemorySegment.ofAddress(statement),
        index,
        value
    ) as Int

    override fun bindInt(
        statement: Long,
        index: Int,
        value: Int
    ): SQLCode = sqlite3_bind_int.invoke(
        MemorySegment.ofAddress(statement),
        index,
        value
    ) as Int

    override fun bindInt64(
        statement: Long,
        index: Int,
        value: Long
    ): SQLCode = sqlite3_bind_int64.invoke(
        MemorySegment.ofAddress(statement),
        index,
        value
    ) as Int

    override fun bindNull(
        statement: Long,
        index: Int
    ): SQLCode = sqlite3_bind_null.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as Int

    override fun bindParameterCount(
        statement: Long
    ): Int = sqlite3_bind_parameter_count.invoke(MemorySegment.ofAddress(statement)) as Int

    override fun bindParameterIndex(
        statement: Long,
        name: String
    ): Int = withSlab { slab ->
        sqlite3_bind_parameter_index.invoke(
            MemorySegment.ofAddress(statement),
            slab.allocateFrom(name)
        ) as Int
    }

    override fun bindText(
        statement: Long,
        index: Int,
        value: String
    ): SQLCode = bindTextUtf8(MemorySegment.ofAddress(statement), index, value)

    override fun bindTextAscii(
        statement: Long,
        index: Int,
        value: String
    ): SQLCode = bindTextAscii(MemorySegment.ofAddress(statement), index, value)

    override fun bindZeroBlob(
        statement: Long,
        index: Int,
        length: Int
    ): SQLCode = sqlite3_bind_zeroblob.invoke(
        MemorySegment.ofAddress(statement),
        index,
        length
    ) as Int

    override fun bindRowTyped(
        statement: Long,
        tags: ByteArray,
        ints: IntArray,
        longs: LongArray,
        doubles: DoubleArray,
        objects: Array<out Any?>,
        size: Int
    ): SQLCode = bindRowTyped(
        MemorySegment.ofAddress(statement),
        tags,
        ints,
        longs,
        doubles,
        objects,
        size,
        null
    )

    override fun bindRowTyped(
        statement: StatementHandle,
        tags: ByteArray,
        ints: IntArray,
        longs: LongArray,
        doubles: DoubleArray,
        objects: Array<out Any?>,
        size: Int,
        utf8TextParameters: BooleanArray
    ): SQLCode = bindRowTyped(
        statementSegment(statement),
        tags,
        ints,
        longs,
        doubles,
        objects,
        size,
        utf8TextParameters
    )

    @Suppress("Detekt.CognitiveComplexMethod", "Detekt.LongParameterList")
    private fun bindRowTyped(
        statement: MemorySegment,
        tags: ByteArray,
        ints: IntArray,
        longs: LongArray,
        doubles: DoubleArray,
        objects: Array<out Any?>,
        size: Int,
        utf8TextParameters: BooleanArray?
    ): SQLCode {
        for (i in 0 until size) {
            val position = i + 1
            val result = when (tags[i]) {
                1.toByte() -> sqlite3_bind_int.invoke(statement, position, ints[i]) as Int
                2.toByte() -> sqlite3_bind_int64.invoke(statement, position, longs[i]) as Int
                3.toByte() -> sqlite3_bind_double.invoke(statement, position, doubles[i]) as Int
                4.toByte() -> {
                    when (val obj = objects[i]) {
                        is String -> if (utf8TextParameters == null) {
                            bindTextUtf8(statement, position, obj)
                        } else {
                            bindText(statement, position, obj, utf8TextParameters)
                        }
                        is ByteArray -> bindBlob(statement, position, obj, obj.size)
                        else -> sqlite3_bind_null.invoke(statement, position) as Int
                    }
                }
                else -> sqlite3_bind_null.invoke(statement, position) as Int
            }
            if (result != SQL_OK) {
                return result
            }
        }
        return SQL_OK
    }

    override fun bindRowPacked(
        statement: StatementHandle,
        tags: ByteArray,
        values: LongArray,
        objects: Array<out Any?>,
        offset: Int,
        size: Int,
        utf8TextParameters: BooleanArray
    ): SQLCode {
        val attachment = statement.attachment as? StatementAttachment
        val statementSegment = statementSegment(statement)
        for (i in 0 until size) {
            val source = offset + i
            val position = i + 1
            val result = when (tags[source]) {
                1.toByte() -> sqlite3_bind_int.invoke(statementSegment, position, values[source].toInt()) as Int
                2.toByte() -> sqlite3_bind_int64.invoke(statementSegment, position, values[source]) as Int
                3.toByte() -> sqlite3_bind_double.invoke(
                    statementSegment,
                    position,
                    Double.fromBits(values[source])
                ) as Int
                4.toByte() -> when (val obj = objects[source]) {
                    is String -> bindText(statementSegment, position, obj, utf8TextParameters, attachment?.asciiText)
                    is ByteArray -> bindBlob(statementSegment, position, obj, obj.size)
                    else -> sqlite3_bind_null.invoke(statementSegment, position) as Int
                }
                else -> sqlite3_bind_null.invoke(statementSegment, position) as Int
            }
            if (result != SQL_OK) {
                return result
            }
        }
        return SQL_OK
    }

    private fun bindBlob(
        statement: MemorySegment,
        index: Int,
        blob: ByteArray,
        length: Int
    ): SQLCode = if (length == 0) {
        sqlite3_bind_zeroblob.invoke(statement, index, 0) as Int
    } else if (length <= BLOB_SLAB_THRESHOLD) {
        withSlab { slab ->
            val segment = slab.allocate(length.toLong())
            MemorySegment.copy(blob, 0, segment, JAVA_BYTE, 0, length)
            sqlite3_bind_blob.invoke(statement, index, segment, length, sqliteTransient) as Int
        }
    } else {
        val allocation = sqlite3_malloc64.invoke(length.toLong()) as MemorySegment
        if (allocation.address() == 0L) {
            SQL_NOMEM
        } else {
            val segment = allocation.reinterpret(length.toLong())
            MemorySegment.copy(blob, 0, segment, JAVA_BYTE, 0, length)
            try {
                sqlite3_bind_blob.invoke(statement, index, segment, length, sqliteFree) as Int
            } catch (failure: Throwable) {
                sqlite3_free.invoke(allocation)
                throw failure
            }
        }
    }

    private fun bindText(
        statement: MemorySegment,
        index: Int,
        value: String,
        utf8TextParameters: BooleanArray,
        reusableText: MemorySegment? = null
    ): SQLCode {
        if (utf8TextParameters[index]) {
            return bindTextUtf8(statement, index, value)
        }
        val result = bindTextAscii(statement, index, value, reusableText)
        if (result != SQL_MISMATCH) {
            return result
        }
        utf8TextParameters[index] = true
        return bindTextUtf8(statement, index, value)
    }

    private fun bindTextUtf8(
        statement: MemorySegment,
        index: Int,
        value: String
    ): SQLCode = bindTextUtf8(statement, index, value.toByteArray(Charsets.UTF_8))

    private fun bindTextUtf8(statement: MemorySegment, index: Int, bytes: ByteArray): SQLCode {
        val size = bytes.size
        val allocation = sqlite3_malloc64.invoke(size.toLong() + 1L) as MemorySegment
        if (allocation.address() == 0L) {
            return withSlab { slab ->
                val text = slab.allocate(size.toLong() + 1L).also { segment ->
                    MemorySegment.copy(bytes, 0, segment, JAVA_BYTE, 0, size)
                    segment.set(JAVA_BYTE, size.toLong(), 0)
                }
                sqlite3_bind_text.invoke(
                    statement,
                    index,
                    text,
                    size,
                    sqliteTransient
                ) as Int
            }
        }
        val text = allocation.reinterpret(size.toLong() + 1L).also { segment ->
            MemorySegment.copy(bytes, 0, segment, JAVA_BYTE, 0, size)
            segment.set(JAVA_BYTE, size.toLong(), 0)
        }
        return try {
            sqlite3_bind_text.invoke(statement, index, text, size, sqliteFree) as Int
        } catch (failure: Throwable) {
            sqlite3_free.invoke(allocation)
            throw failure
        }
    }

    private fun bindTextAscii(
        statement: MemorySegment,
        index: Int,
        value: String,
        reusableText: MemorySegment? = null
    ): SQLCode = if (value.length <= DIRECT_ASCII_BIND_MAX_LENGTH) {
        if (reusableText != null) {
            bindAsciiFrom(statement, index, value, reusableText)
        } else {
            withSlab { slab ->
                val text = slab.allocateFromAscii(value)
                if (text == null) {
                    SQL_MISMATCH
                } else {
                    sqlite3_bind_text.invoke(
                        statement,
                        index,
                        text,
                        value.length,
                        sqliteTransient
                    ) as Int
                }
            }
        }
    } else {
        val bytes = value.toByteArray(Charsets.UTF_8)
        // For well-formed UTF-16, UTF-8 byte length equals UTF-16 length only for ASCII.
        // String.toByteArray replaces malformed surrogates with one-byte '?', matching bindText.
        if (bytes.size == value.length) {
            bindTextUtf8(statement, index, bytes)
        } else {
            SQL_MISMATCH
        }
    }

    private fun bindAsciiFrom(
        statement: MemorySegment,
        index: Int,
        value: String,
        text: MemorySegment
    ): SQLCode = try {
        if (text.copyFromAscii(value)) {
            sqlite3_bind_text.invoke(
                statement,
                index,
                text,
                value.length,
                sqliteTransient
            ) as Int
        } else {
            SQL_MISMATCH
        }
    } finally {
        text.fill(0)
    }

    private fun columnBlob(statement: MemorySegment, index: Int): ByteArray? {
        val blob = sqlite3_column_blob.invoke(statement, index) as MemorySegment
        val size = sqlite3_column_bytes.invoke(statement, index) as Int
        if (size == 0) {
            val type = sqlite3_column_type.invoke(statement, index) as Int
            return if (type == SQLITE_NULL) {
                null
            } else {
                EMPTY_BYTE_ARRAY
            }
        }
        return ByteArray(size).also {
            MemorySegment.copy(blob, JAVA_BYTE, 0, it, 0, size)
        }
    }

    private fun columnText(
        statement: MemorySegment,
        index: Int,
        attachment: StatementAttachment? = null
    ): String? {
        val text = sqlite3_column_text.invoke(statement, index) as MemorySegment
        if (text.address() == 0L) {
            return null
        }
        val size = sqlite3_column_bytes.invoke(statement, index) as Int
        val bytes = attachment?.textReadBuffer(index, size) ?: ByteArray(size)
        MemorySegment.copy(text, JAVA_BYTE, 0, bytes, 0, size)
        return decodeColumnText(bytes, size, index, attachment)
    }

    private fun columnText(
        address: Long,
        size: Int,
        index: Int,
        attachment: StatementAttachment?
    ): String? {
        if (address == 0L) {
            return null
        }
        val bytes = attachment?.textReadBuffer(index, size) ?: ByteArray(size)
        MemorySegment.copy(NATIVE_READER, JAVA_BYTE, address, bytes, 0, size)
        return decodeColumnText(bytes, size, index, attachment)
    }

    private fun decodeColumnText(
        bytes: ByteArray,
        size: Int,
        index: Int,
        attachment: StatementAttachment?
    ): String = String(bytes, 0, size, Charsets.UTF_8).also { value ->
        attachment?.recordTextRead(index, size, value)
    }

    override fun blobBytes(
        blob: Long
    ): Int = sqlite3_blob_bytes.invoke(MemorySegment.ofAddress(blob)) as Int

    override fun blobClose(
        blob: Long
    ): SQLCode = withCallbackFailurePropagation {
        sqlite3_blob_close.invoke(MemorySegment.ofAddress(blob)) as Int
    }

    override fun blobOpen(
        db: Long,
        name: String,
        table: String,
        column: String,
        row: Long,
        flags: Int,
        holder: LongArray
    ): SQLCode {
        requireOutputHolder("blobOpen", holder.size)
        return withSlab { slab ->
            val nameSegment = slab.allocateFrom(name)
            val tableSegment = slab.allocateFrom(table)
            val columnSegment = slab.allocateFrom(column)
            val blobPointer = slab.allocate(ADDRESS)
            val result = sqlite3_blob_open.invoke(
                MemorySegment.ofAddress(db),
                nameSegment,
                tableSegment,
                columnSegment,
                row,
                flags,
                blobPointer
            ) as Int
            if (result == 0) {
                publishAddress(holder, blobPointer.get(ADDRESS, 0), sqlite3_blob_close::invoke)
            }
            result
        }
    }

    override fun blobRead(
        blob: Long,
        offset: Int,
        destination: ByteArray,
        destinationOffset: Int,
        length: Int
    ): SQLCode = withSlab { slab ->
        val buffer = slab.allocate(length.toLong())
        val result = sqlite3_blob_read.invoke(
            MemorySegment.ofAddress(blob),
            buffer,
            length,
            offset
        ) as Int
        if (result == 0) {
            MemorySegment.copy(buffer, JAVA_BYTE, 0, destination, destinationOffset, length)
        }
        result
    }

    override fun blobReopen(
        blob: Long,
        row: Long
    ): SQLCode = withCallbackFailurePropagation {
        sqlite3_blob_reopen.invoke(
            MemorySegment.ofAddress(blob),
            row
        ) as Int
    }

    override fun blobWrite(
        blob: Long,
        offset: Int,
        source: ByteArray,
        sourceOffset: Int,
        length: Int
    ): SQLCode = withSlab { slab ->
        val buffer = slab.allocate(length.toLong())
        MemorySegment.copy(source, sourceOffset, buffer, JAVA_BYTE, 0, length)
        sqlite3_blob_write.invoke(
            MemorySegment.ofAddress(blob),
            buffer,
            length,
            offset
        ) as Int
    }

    override fun busyTimeout(
        db: Long,
        millis: Int
    ): SQLCode = sqlite3_busy_timeout.invoke(
        MemorySegment.ofAddress(db),
        millis
    ) as Int

    override fun changes(
        db: Long
    ): Int = sqlite3_changes.invoke(MemorySegment.ofAddress(db)) as Int

    override fun clearBindings(
        statement: Long
    ): SQLCode = sqlite3_clear_bindings.invoke(MemorySegment.ofAddress(statement)) as Int

    override fun closeV2(
        db: Long
    ): SQLCode = withCallbackRegistryLock {
        val segment = MemorySegment.ofAddress(db)
        sqlite3_progress_handler.invoke(segment, 0, MemorySegment.NULL, MemorySegment.NULL)
        sqlite3_commit_hook.invoke(segment, MemorySegment.NULL, MemorySegment.NULL)
        sqlite3_rollback_hook.invoke(segment, MemorySegment.NULL, MemorySegment.NULL)
        (sqlite3_close_v2.invoke(segment) as Int).also { result ->
            if (result == SQL_OK) {
                activeListeners.remove(db)?.arena?.close()
                progressHandlerRegistrations.remove(db)?.close()
            }
        }
    }

    override fun columnBlob(
        statement: Long,
        index: Int
    ): ByteArray? = columnBlob(MemorySegment.ofAddress(statement), index)

    override fun columnBytes(statement: Long, index: Int): Int =
        sqlite3_column_bytes.invoke(MemorySegment.ofAddress(statement), index) as Int

    override fun columnCount(
        statement: Long
    ): Int = sqlite3_column_count.invoke(MemorySegment.ofAddress(statement)) as Int

    override fun columnDatabaseName(statement: Long, index: Int): String? =
        (sqlite3_column_database_name.invoke(MemorySegment.ofAddress(statement), index) as MemorySegment)
            .getNullableConfinedString()

    override fun columnDeclType(statement: Long, index: Int): String? =
        (sqlite3_column_decltype.invoke(MemorySegment.ofAddress(statement), index) as MemorySegment)
            .getNullableConfinedString()

    override fun columnDouble(
        statement: Long,
        index: Int
    ): Double = sqlite3_column_double.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as Double

    override fun columnInt(
        statement: Long,
        index: Int
    ): Int = sqlite3_column_int.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as Int

    override fun columnInt64(
        statement: Long,
        index: Int
    ): Long = sqlite3_column_int64.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as Long

    override fun columnName(
        statement: Long,
        index: Int
    ): String = (sqlite3_column_name.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as MemorySegment).run(MemorySegment::getConfinedString)

    override fun columnOriginName(statement: Long, index: Int): String? =
        (sqlite3_column_origin_name.invoke(MemorySegment.ofAddress(statement), index) as MemorySegment)
            .getNullableConfinedString()

    override fun columnTableName(statement: Long, index: Int): String? =
        (sqlite3_column_table_name.invoke(MemorySegment.ofAddress(statement), index) as MemorySegment)
            .getNullableConfinedString()

    override fun columnText(
        statement: Long,
        index: Int
    ): String? = columnText(MemorySegment.ofAddress(statement), index)

    override fun columnType(
        statement: Long,
        index: Int
    ): SQLDataType = sqlite3_column_type.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as Int

    override fun columnValue(
        statement: Long,
        index: Int
    ): Long = (sqlite3_column_value.invoke(
        MemorySegment.ofAddress(statement),
        index
    ) as MemorySegment).address()

    override fun commitHook(
        db: Long,
        enabled: Boolean,
        listener: SQLCommitListener?
    ): SQLCode {
        withCallbackRegistryLock {
            val segment = MemorySegment.ofAddress(db)
            if (enabled && listener != null) {
                val arena = Arena.ofShared()
                val dispatcher = CommitHookDispatcher(listener)
                val registration = CommitHookRegistration(
                    commitStub = createCommitHookStub(dispatcher, arena),
                    rollbackStub = createRollbackHookStub(dispatcher, arena),
                    arena = arena
                )
                sqlite3_commit_hook.invoke(segment, registration.commitStub, MemorySegment.NULL)
                sqlite3_rollback_hook.invoke(segment, registration.rollbackStub, MemorySegment.NULL)
                activeListeners.put(db, registration)?.arena?.close()
            } else {
                sqlite3_commit_hook.invoke(segment, MemorySegment.NULL, MemorySegment.NULL)
                sqlite3_rollback_hook.invoke(segment, MemorySegment.NULL, MemorySegment.NULL)
                activeListeners.remove(db)?.arena?.close()
            }
        }
        return SQL_OK
    }

    override fun sessionCreate(db: Long, databaseName: String, holder: LongArray): SQLCode {
        requireOutputHolder("sessionCreate", holder.size)
        return withSlab { slab ->
            val sessionHolder = slab.allocate(ADDRESS)
            val result = sqlite3session_create.invoke(
                MemorySegment.ofAddress(db),
                slab.allocateFrom(databaseName),
                sessionHolder
            ) as Int
            if (result == SQL_OK) {
                publishAddress(holder, sessionHolder.get(ADDRESS, 0L), sqlite3session_delete::invoke)
            }
            result
        }
    }

    override fun sessionEnableRowId(session: Long): SQLCode =
        selekt_session_enable_rowid.invoke(MemorySegment.ofAddress(session)) as Int

    override fun sessionAttach(session: Long, table: String?): SQLCode = withSlab { slab ->
        sqlite3session_attach.invoke(
            MemorySegment.ofAddress(session),
            table?.let(slab::allocateFrom) ?: MemorySegment.NULL
        ) as Int
    }

    override fun sessionChangeset(session: Long, holder: Array<ByteArray?>): SQLCode {
        requireOutputHolder("sessionChangeset", holder.size)
        return withSlab { slab ->
            val sizeHolder = slab.allocate(JAVA_INT)
            val changesetHolder = slab.allocate(ADDRESS)
            val result = sqlite3session_changeset.invoke(
                MemorySegment.ofAddress(session),
                sizeHolder,
                changesetHolder
            ) as Int
            if (result == SQL_OK) {
                val size = sizeHolder.get(JAVA_INT, 0L)
                changesetHolder.get(ADDRESS, 0L).useSQLiteAllocation(free = sqlite3_free::invoke) {
                    holder[0] = if (size == 0) {
                        ByteArray(0)
                    } else {
                        reinterpret(size.toLong()).toArray(JAVA_BYTE)
                    }
                }
            }
            result
        }
    }

    override fun sessionDelete(session: Long) {
        sqlite3session_delete.invoke(MemorySegment.ofAddress(session))
    }

    override fun changesetValidate(changeset: ByteArray): SQLCode = if (changeset.isEmpty()) {
        SQL_OK
    } else {
        withSlab { slab ->
            selekt_changeset_validate.invoke(changeset.size, slab.allocateFromBytes(changeset)) as Int
        }
    }

    override fun databaseConfig(
        db: Long,
        op: Int,
        value: Int
    ): Int = selekt_database_config.invoke(
        MemorySegment.ofAddress(db),
        op,
        value
    ) as Int

    override fun databaseHandle(
        statement: Long
    ): Long = (sqlite3_db_handle.invoke(
        MemorySegment.ofAddress(statement)
    ) as MemorySegment).address()

    override fun databaseReadOnly(
        db: Long,
        name: String
    ): Int = withSlab { slab ->
        sqlite3_db_readonly.invoke(
            MemorySegment.ofAddress(db),
            slab.allocateFrom(name)
        ) as Int
    }

    override fun databaseReleaseMemory(
        db: Long
    ): Int = sqlite3_db_release_memory.invoke(MemorySegment.ofAddress(db)) as Int

    override fun databaseStatus(
        db: Long,
        options: Int,
        reset: Boolean,
        holder: IntArray
    ): SQLCode {
        if (holder.size < 2) {
            throw IndexOutOfBoundsException("databaseStatus: holder must contain at least two elements.")
        }
        return withSlab { slab ->
            val current = slab.allocate(JAVA_INT)
            val highwater = slab.allocate(JAVA_INT)
            (sqlite3_db_status.invoke(
                MemorySegment.ofAddress(db),
                options,
                current,
                highwater,
                if (reset) {
                    1
                } else {
                    0
                }
            ) as Int).also {
                if (it == SQL_OK) {
                    holder[0] = current.get(JAVA_INT, 0)
                    holder[1] = highwater.get(JAVA_INT, 0)
                }
            }
        }
    }

    override fun errorCode(
        db: Long
    ): Int = sqlite3_errcode.invoke(MemorySegment.ofAddress(db)) as Int

    override fun errorMessage(
        db: Long
    ): String = (sqlite3_errmsg.invoke(MemorySegment.ofAddress(db)) as MemorySegment)
        .run(MemorySegment::getConfinedString)

    override fun exec(
        db: Long,
        query: String
    ): SQLCode = withCallbackFailurePropagation {
        withSlab { slab ->
            sqlite3_exec.invoke(
                MemorySegment.ofAddress(db),
                slab.allocateFrom(query),
                MemorySegment.NULL,
                MemorySegment.NULL,
                MemorySegment.NULL
            ) as Int
        }
    }

    override fun expandedSql(
        statement: Long
    ): String = (sqlite3_expanded_sql.invoke(MemorySegment.ofAddress(statement)) as MemorySegment)
        .useSQLiteAllocation(free = sqlite3_free::invoke) {
            getConfinedString()
        }

    override fun extendedErrorCode(
        db: Long
    ): Int = sqlite3_extended_errcode.invoke(MemorySegment.ofAddress(db)) as Int

    override fun extendedResultCodes(
        db: Long,
        onOff: Int
    ): Int = sqlite3_extended_result_codes.invoke(
        MemorySegment.ofAddress(db),
        onOff
    ) as Int

    override fun fillCursorWindow(
        statement: Long,
        startRow: Int,
        maxRows: Int,
        countAllRows: Boolean
    ): ByteBuffer? = fillCursorWindow(statement, startRow, maxRows, countAllRows, Int.MAX_VALUE)

    override fun fillCursorWindow(
        statement: Long,
        startRow: Int,
        maxRows: Int,
        countAllRows: Boolean,
        maxBytes: Int
    ): ByteBuffer? = withCallbackFailurePropagation {
        withSlab { slab ->
            val outSize = slab.allocate(JAVA_LONG)
            val buffer = selekt_fill_cursor_window.invoke(
                MemorySegment.ofAddress(statement),
                startRow,
                maxRows,
                if (countAllRows) {
                    1
                } else {
                    0
                },
                maxBytes,
                outSize
            ) as MemorySegment
            if (buffer.address() == 0L) {
                emptyCursorWindow(outSize.get(JAVA_LONG, 0L))
            } else {
                val size = outSize.get(JAVA_LONG, 0L)
                try {
                    cursorWindowOwnership.register(buffer.reinterpret(size).asByteBuffer())
                } catch (@Suppress("TooGenericExceptionCaught") throwable: Throwable) {
                    val result = selekt_free_cursor_window.invoke(buffer, size) as Int
                    if (result != SQL_OK) {
                        throwable.addSuppressed(IllegalStateException("Native cursor window ownership is inconsistent."))
                    }
                    throw throwable
                }
            }
        }
    }

    override fun finalize(
        statement: Long
    ): SQLCode = withCallbackFailurePropagation {
        sqlite3_finalize.invoke(MemorySegment.ofAddress(statement)) as Int
    }

    override fun freeCursorWindow(buffer: ByteBuffer) {
        val ownedBuffer = cursorWindowOwnership.consume(buffer)
        val baseBuffer = ownedBuffer.duplicate().apply { clear() }
        check(
            selekt_free_cursor_window.invoke(
                MemorySegment.ofBuffer(baseBuffer),
                ownedBuffer.capacity().toLong()
            ) as Int == SQL_OK
        ) {
            "Native cursor window ownership is inconsistent."
        }
    }

    override fun getAutocommit(
        db: Long
    ): Int = sqlite3_get_autocommit.invoke(MemorySegment.ofAddress(db)) as Int

    external override fun gitCommit(): String

    override fun hardHeapLimit64(): Long = sqlite3_hard_heap_limit64.invoke(-1L) as Long

    override fun interrupt(
        db: Long
    ) {
        sqlite3_interrupt.invoke(MemorySegment.ofAddress(db))
    }

    override fun isInterrupted(
        db: Long
    ): Int = sqlite3_is_interrupted.invoke(MemorySegment.ofAddress(db)) as Int

    override fun key(
        db: Long,
        key: ByteArray,
        length: Int
    ): SQLCode = withSlab { slab ->
        requireArrayLength("key", key.size, length)
        val segment = slab.allocateFromBytes(key)
        try {
            sqlite3_key.invoke(
                MemorySegment.ofAddress(db),
                segment,
                length
            ) as Int
        } finally {
            segment.fill(0)
        }
    }

    override fun keyConventionally(
        db: Long,
        key: ByteArray,
        length: Int
    ): SQLCode {
        requireRawKeyLength(key, length)
        return withSlab { slab ->
            val segment = slab.allocateFromBytes(key)
            try {
                selekt_raw_key.invoke(MemorySegment.ofAddress(db), segment, length) as Int
            } finally {
                segment.fill(0)
            }
        }
    }

    override fun keyConventionallyAt(
        db: Long,
        pointer: Long,
        length: Int
    ): SQLCode = registeredRawKey(db, pointer, length)

    override fun keywordCount(): Int = sqlite3_keyword_count.invoke() as Int

    override fun lastInsertRowId(
        db: Long
    ): Long = sqlite3_last_insert_rowid.invoke(MemorySegment.ofAddress(db)) as Long

    override fun libVersion(): String = (sqlite3_libversion.invoke() as MemorySegment)
        .run(MemorySegment::getConfinedString)

    override fun libVersionNumber(): Int = sqlite3_libversion_number.invoke() as Int

    override fun memoryUsed(): Long = sqlite3_memory_used.invoke() as Long

    override fun openV2(
        path: String,
        flags: Int,
        dbHolder: LongArray
    ): SQLCode {
        requireOutputHolder("openV2", dbHolder.size)
        return withSlab { slab ->
            val pathSegment = slab.allocateFrom(path)
            val dbPointer = slab.allocate(ADDRESS)
            val result = sqlite3_open_v2.invoke(
                pathSegment,
                dbPointer,
                flags,
                MemorySegment.NULL
            ) as Int
            val database = dbPointer.get(ADDRESS, 0)
            if (result == SQL_OK) {
                publishAddress(dbHolder, database, sqlite3_close_v2::invoke)
            } else if (database.address() != 0L) {
                sqlite3_close_v2.invoke(database)
            }
            result
        }
    }

    override fun prepareV2(
        db: Long,
        sql: String,
        length: Int,
        statementHolder: LongArray
    ): SQLCode = withCallbackFailurePropagation {
        requireOutputHolder("prepareV2", statementHolder.size)
        withSlab { slab ->
            val statement = slab.allocate(ADDRESS)
            val sqlSegment = slab.allocateFrom(sql)
            val result = sqlite3_prepare_v2.invoke(
                MemorySegment.ofAddress(db),
                sqlSegment,
                (sqlSegment.byteSize() - 1).toInt(),
                statement,
                MemorySegment.NULL
            ) as Int
            if (result == 0) {
                publishAddress(statementHolder, statement.get(ADDRESS, 0), sqlite3_finalize::invoke)
            }
            result
        }
    }

    override fun prepareV2(
        db: DatabaseHandle,
        sql: String,
        length: Int,
        statementHolder: LongArray
    ): SQLCode = withCallbackFailurePropagation {
        requireOutputHolder("prepareV2", statementHolder.size)
        withSlab { slab ->
            val statement = slab.allocate(ADDRESS)
            val sqlSegment = slab.allocateFrom(sql)
            val result = sqlite3_prepare_v2.invoke(
                databaseSegment(db),
                sqlSegment,
                (sqlSegment.byteSize() - 1).toInt(),
                statement,
                MemorySegment.NULL
            ) as Int
            if (result == 0) {
                publishAddress(statementHolder, statement.get(ADDRESS, 0), sqlite3_finalize::invoke)
            }
            result
        }
    }

    override fun progressHandler(
        db: Long,
        instructionCount: Int,
        handler: SQLProgressHandler?
    ) {
        withCallbackRegistryLock {
            val segment = MemorySegment.ofAddress(db)
            if (handler != null && instructionCount > 0) {
                val registration = progressHandlerRegistrations[db] ?: run {
                    val arena = Arena.ofShared()
                    val dispatcher = ProgressHandlerDispatcher(handler)
                    ProgressHandlerRegistration(
                        dispatcher = dispatcher,
                        stub = createProgressHandlerStub(dispatcher, arena),
                        arena = arena
                    ).also { progressHandlerRegistrations[db] = it }
                }
                registration.dispatcher.delegate = handler
                sqlite3_progress_handler.invoke(segment, instructionCount, registration.stub, MemorySegment.NULL)
            } else {
                sqlite3_progress_handler.invoke(segment, 0, MemorySegment.NULL, MemorySegment.NULL)
                progressHandlerRegistrations[db]?.dispatcher?.delegate = null
            }
        }
    }

    override fun rawKey(
        db: Long,
        key: ByteArray,
        length: Int
    ): SQLCode {
        requireRawKeyLength(key, length)
        return withSlab { slab ->
            val segment = slab.allocateFromBytes(key)
            try {
                selekt_raw_key.invoke(MemorySegment.ofAddress(db), segment, length) as Int
            } finally {
                segment.fill(0)
            }
        }
    }

    override fun rawKeyAt(
        db: Long,
        pointer: Long,
        length: Int
    ): SQLCode = registeredRawKey(db, pointer, length)

    override fun rekey(
        db: Long,
        key: ByteArray,
        length: Int
    ): SQLCode = withSlab { slab ->
        requireArrayLength("rekey", key.size, length)
        val segment = slab.allocateFromBytes(key)
        try {
            sqlite3_rekey.invoke(
                MemorySegment.ofAddress(db),
                segment,
                length
            ) as Int
        } finally {
            segment.fill(0)
        }
    }

    override fun rekeyAt(
        db: Long,
        pointer: Long,
        length: Int
    ): SQLCode {
        if (length != 0) {
            requireRawKeyLength(length)
        }
        return requireRegisteredSecret(
            selekt_secret_rekey.invoke(
                MemorySegment.ofAddress(db),
                MemorySegment.ofAddress(pointer),
                length
            ) as Int
        )
    }

    override fun releaseMemory(
        bytes: Int
    ): Int = sqlite3_release_memory.invoke(bytes) as Int

    override fun reset(
        statement: Long
    ): SQLCode = withCallbackFailurePropagation {
        sqlite3_reset.invoke(MemorySegment.ofAddress(statement)) as Int
    }

    override fun resetAndClearBindings(statement: Long): SQLCode = withCallbackFailurePropagation {
        sqlite3_reset_and_clear_bindings.invoke(MemorySegment.ofAddress(statement)) as Int
    }

    external override fun softHeapLimit64(): Long

    override fun sql(statement: Long): String = (sqlite3_sql.invoke(MemorySegment.ofAddress(statement)) as MemorySegment)
        .run(MemorySegment::getConfinedString)

    override fun statementBusy(
        statement: Long
    ): Int = sqlite3_stmt_busy.invoke(MemorySegment.ofAddress(statement)) as Int

    override fun statementReadOnly(
        statement: Long
    ): Int = sqlite3_stmt_readonly.invoke(MemorySegment.ofAddress(statement)) as Int

    override fun statementStatus(
        statement: Long,
        options: Int,
        reset: Boolean
    ): Int = sqlite3_stmt_status.invoke(
        MemorySegment.ofAddress(statement),
        options,
        if (reset) {
            1
        } else {
            0
        }
    ) as Int

    override fun step(
        statement: Long
    ): SQLCode = withCallbackFailurePropagation {
        sqlite3_step.invoke(MemorySegment.ofAddress(statement)) as Int
    }

    override fun threadsafe(): Int = sqlite3_threadsafe.invoke() as Int

    override fun totalChanges(
        db: Long
    ): Int = sqlite3_total_changes.invoke(MemorySegment.ofAddress(db)) as Int

    override fun traceV2(
        db: Long,
        flag: Int
    ) {
        sqlite3_trace_v2.invoke(
            MemorySegment.ofAddress(db),
            flag,
            MemorySegment.NULL,
            MemorySegment.NULL
        )
    }

    override fun transactionState(
        db: Long
    ): Int = sqlite3_txn_state.invoke(
        MemorySegment.ofAddress(db),
        MemorySegment.NULL
    ) as Int

    override fun valueDup(
        value: Long
    ): Long = (sqlite3_value_dup.invoke(MemorySegment.ofAddress(value)) as MemorySegment).address()

    override fun valueFree(value: Long) {
        sqlite3_value_free.invoke(MemorySegment.ofAddress(value))
    }

    override fun valueFromBind(
        value: Long
    ): Int = sqlite3_value_frombind.invoke(MemorySegment.ofAddress(value)) as Int

    override fun walAutoCheckpoint(
        db: Long,
        pages: Int
    ): SQLCode = sqlite3_wal_autocheckpoint.invoke(
        MemorySegment.ofAddress(db),
        pages
    ) as Int

    override fun walCheckpointV2(
        db: Long,
        name: String?,
        mode: Int
    ): SQLCode = withSlab { slab ->
        sqlite3_wal_checkpoint_v2.invoke(
            MemorySegment.ofAddress(db),
            if (name != null) {
                slab.allocateFrom(name)
            } else {
                MemorySegment.NULL
            },
            mode,
            MemorySegment.NULL,
            MemorySegment.NULL
        ) as Int
    }

    private fun createCommitHookStub(dispatcher: CommitHookDispatcher, arena: Arena): MemorySegment {
        val methodHandle = MethodHandles.lookup().findVirtual(
            CommitHookDispatcher::class.java,
            "onCommit",
            MethodType.methodType(Int::class.javaPrimitiveType)
        ).bindTo(dispatcher)
        val target = MethodHandles.dropArguments(methodHandle, 0, MemorySegment::class.java)
        return linker.upcallStub(
            failClosedIntUpcall(target),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            arena
        )
    }

    private fun createRollbackHookStub(dispatcher: CommitHookDispatcher, arena: Arena): MemorySegment {
        val methodHandle = MethodHandles.lookup().findVirtual(
            CommitHookDispatcher::class.java,
            "onRollback",
            MethodType.methodType(Void.TYPE)
        ).bindTo(dispatcher)
        val target = MethodHandles.dropArguments(methodHandle, 0, MemorySegment::class.java)
        return linker.upcallStub(
            failClosedVoidUpcall(target),
            FunctionDescriptor.ofVoid(ADDRESS),
            arena
        )
    }

    private fun createProgressHandlerStub(dispatcher: ProgressHandlerDispatcher, arena: Arena): MemorySegment {
        val methodHandle = MethodHandles.lookup().findVirtual(
            ProgressHandlerDispatcher::class.java,
            "onProgress",
            MethodType.methodType(Int::class.javaPrimitiveType)
        ).bindTo(dispatcher)
        val target = MethodHandles.dropArguments(methodHandle, 0, MemorySegment::class.java)
        return linker.upcallStub(
            failClosedIntUpcall(target),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            arena
        )
    }

    private fun failClosedIntUpcall(target: MethodHandle): MethodHandle {
        val fallback = MethodHandles.dropArguments(
            MethodHandles.constant(Int::class.javaPrimitiveType, 1),
            0,
            Throwable::class.java,
            MemorySegment::class.java
        )
        return MethodHandles.catchException(target, Throwable::class.java, fallback)
    }

    private fun failClosedVoidUpcall(target: MethodHandle): MethodHandle {
        val fallback = MethodHandles.dropArguments(
            MethodHandles.empty(MethodType.methodType(Void.TYPE)),
            0,
            Throwable::class.java,
            MemorySegment::class.java
        )
        return MethodHandles.catchException(target, Throwable::class.java, fallback)
    }

    private external fun nativeInit(softHeapLimit: Long)

    companion object {
        private const val DIRECT_ASCII_BIND_MAX_LENGTH = 64
        private const val BLOB_SLAB_THRESHOLD = 2_048
        private const val INITIAL_TEXT_READ_BUFFER_SIZE = 64
        private const val MAX_RETAINED_TEXT_READ_BUFFER_SIZE = 64 * 1_024
        // sqlite3_bind_text receives an explicit byte count, but retaining a trailing NUL also satisfies its text contract.
        private const val ASCII_BIND_BUFFER_SIZE = DIRECT_ASCII_BIND_MAX_LENGTH + 1
        private const val INITIAL_CALLBACK_DEPTH = 4
        // Matches SQLite's compiled limit and lets column copies avoid creating a reinterpreted segment for every value.
        private const val SQLITE_MAX_LENGTH = 1_000_000_000L
        private const val SQLITE_NULL = 5

        init {
            loadLibrary(checkNotNull(ExternalSQLite::class.java.classLoader), "jni", "selekt")
        }

        private val linker: Linker = Linker.nativeLinker()
        private val symbolLookup: SymbolLookup = SymbolLookup.loaderLookup()

        private val sqliteTransient = MemorySegment.ofAddress(-1L)
        private val sqliteFree = symbolLookup.find("sqlite3_free").orElseThrow()

        private val criticalNoHeapOption = Linker.Option.critical(false)

        private val sqliteValueAddress = ADDRESS.withTargetLayout(
            MemoryLayout.sequenceLayout(SQLITE_MAX_LENGTH, JAVA_BYTE)
        )

        private val EMPTY_BYTE_ARRAY = ByteArray(0)

        private const val KEY_LENGTH = 32

        private val SCOPED_SLAB: ScopedValue<SlabArena> = ScopedValue.newInstance()

        private val sqlite3_bind_blob: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_blob").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)
        )
        private val sqlite3_bind_double: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_double").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_DOUBLE),
            criticalNoHeapOption
        )
        private val sqlite3_bind_int: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_int").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_bind_int64: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_int64").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG),
            criticalNoHeapOption
        )
        private val sqlite3_bind_null: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_null").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_bind_parameter_count: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_parameter_count").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_bind_parameter_index: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_parameter_index").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)
        )
        private val sqlite3_bind_text: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_text").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)
        )
        private val sqlite3_bind_zeroblob: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_bind_zeroblob").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_blob_bytes: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_bytes").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_blob_close: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_close").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_blob_open: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_open").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT, ADDRESS)
        )
        private val sqlite3_blob_read: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_read").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT)
        )
        private val sqlite3_blob_reopen: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_reopen").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG)
        )
        private val sqlite3_blob_write: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_blob_write").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT)
        )
        private val sqlite3_busy_timeout: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_busy_timeout").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_changes: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_changes").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_clear_bindings: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_clear_bindings").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_close_v2: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_close_v2").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_column_blob: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_blob").orElseThrow(),
            FunctionDescriptor.of(sqliteValueAddress, ADDRESS, JAVA_INT)
        )
        private val sqlite3_column_bytes: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_bytes").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)
        )
        private val sqlite3_column_count: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_count").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_column_database_name: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_database_name").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_decltype: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_decltype").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_double: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_double").orElseThrow(),
            FunctionDescriptor.of(JAVA_DOUBLE, ADDRESS, JAVA_INT)
        )
        private val sqlite3_column_int: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_int").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)
        )
        private val sqlite3_column_int64: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_int64").orElseThrow(),
            FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT)
        )
        private val sqlite3_column_name: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_name").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_origin_name: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_origin_name").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_table_name: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_table_name").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_text: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_text").orElseThrow(),
            FunctionDescriptor.of(sqliteValueAddress, ADDRESS, JAVA_INT)
        )
        private val selekt_column_text_batch: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_column_text_batch").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)
        )
        private val sqlite3_column_type: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_type").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_column_value: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_column_value").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_commit_hook: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_commit_hook").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3session_create: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3session_create").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
        )
        private val sqlite3session_attach: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3session_attach").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)
        )
        private val selekt_session_enable_rowid: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_session_enable_rowid").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3session_changeset: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3session_changeset").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
        )
        private val sqlite3session_delete: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3session_delete").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS)
        )
        private val selekt_changeset_validate: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_changeset_validate").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS)
        )
        private val selekt_database_config: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_database_config").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_db_handle: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_db_handle").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_db_readonly: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_db_readonly").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_db_release_memory: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_db_release_memory").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_db_status: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_db_status").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val sqlite3_errcode: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_errcode").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_errmsg: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_errmsg").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_exec: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_exec").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)
        )
        private val sqlite3_expanded_sql: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_expanded_sql").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS)
        )
        private val sqlite3_extended_errcode: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_extended_errcode").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_extended_result_codes: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_extended_result_codes").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_finalize: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_finalize").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_malloc64: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_malloc64").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, JAVA_LONG)
        )
        private val sqlite3_free: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_free").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_get_autocommit: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_get_autocommit").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_hard_heap_limit64: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_hard_heap_limit64").orElseThrow(),
            FunctionDescriptor.of(JAVA_LONG, JAVA_LONG),
            criticalNoHeapOption
        )
        private val sqlite3_interrupt: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_interrupt").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_is_interrupted: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_is_interrupted").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_key: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_key").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val selekt_secret_alloc: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_secret_alloc").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, JAVA_INT)
        )
        private val selekt_secret_free: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_secret_free").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)
        )
        private val selekt_secret_store: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_secret_store").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT)
        )
        private val selekt_secret_key: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_secret_key").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val selekt_raw_key: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_raw_key").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val selekt_secret_rekey: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_secret_rekey").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val sqlite3_keyword_count: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_keyword_count").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_last_insert_rowid: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_last_insert_rowid").orElseThrow(),
            FunctionDescriptor.of(JAVA_LONG, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_libversion: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_libversion").orElseThrow(),
            FunctionDescriptor.of(ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_libversion_number: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_libversion_number").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_memory_used: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_memory_used").orElseThrow(),
            FunctionDescriptor.of(JAVA_LONG),
            criticalNoHeapOption
        )
        private val sqlite3_open_v2: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_open_v2").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS)
        )
        private val sqlite3_prepare_v2: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_prepare_v2").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
        )
        private val sqlite3_progress_handler: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_progress_handler").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
        )
        private val sqlite3_rekey: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_rekey").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)
        )
        private val sqlite3_release_memory: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_release_memory").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, JAVA_INT)
        )
        private val sqlite3_reset: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_reset").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_reset_and_clear_bindings: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_reset_and_clear_bindings").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val sqlite3_rollback_hook: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_rollback_hook").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_sql: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_sql").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_step: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_step").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS)
        )
        private val selekt_fill_cursor_window: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_fill_cursor_window").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)
        )
        private val selekt_free_cursor_window: MethodHandle = linker.downcallHandle(
            symbolLookup.find("selekt_free_cursor_window").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG),
            criticalNoHeapOption
        )
        private val sqlite3_stmt_busy: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_stmt_busy").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_stmt_readonly: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_stmt_readonly").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_stmt_status: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_stmt_status").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_threadsafe: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_threadsafe").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_total_changes: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_total_changes").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_trace_v2: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_trace_v2").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_txn_state: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_txn_state").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_value_dup: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_value_dup").orElseThrow(),
            FunctionDescriptor.of(ADDRESS, ADDRESS)
        )
        private val sqlite3_value_free: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_value_free").orElseThrow(),
            FunctionDescriptor.ofVoid(ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_value_frombind: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_value_frombind").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS),
            criticalNoHeapOption
        )
        private val sqlite3_wal_autocheckpoint: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_wal_autocheckpoint").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT),
            criticalNoHeapOption
        )
        private val sqlite3_wal_checkpoint_v2: MethodHandle = linker.downcallHandle(
            symbolLookup.find("sqlite3_wal_checkpoint_v2").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS)
        )
    }
}
