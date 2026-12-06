/*
 * Copyright 2020 Bloomberg Finance L.P.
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

import com.bloomberg.selekt.commons.forEachCatching
import com.bloomberg.selekt.pools.IPooledObject
import com.bloomberg.selekt.pools.IObjectFactory
import com.bloomberg.selekt.pools.PoolConfiguration
import com.bloomberg.selekt.pools.createObjectPool
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.ThreadSafe
import kotlin.concurrent.withLock

private const val KEEP_ALIVE_MULTIPLIER = 1.5
private const val SQLITE_FILE_URI_PREFIX = "file:"
private const val URI_ESCAPE_LENGTH = 3
private const val URI_HEX_RADIX = 16
private val READ_WRITE_URI_MODES = setOf("rw", "rwc")

private val sharedExecutor = ScheduledThreadPoolExecutor(1) {
    Thread(it).apply {
        isDaemon = true
        name = "Selekt.Evictor"
        priority = Thread.NORM_PRIORITY
    }
}.apply {
    removeOnCancelPolicy = true
    setKeepAliveTime(
        (KEEP_ALIVE_MULTIPLIER * SQLiteJournalMode.WAL.databaseConfiguration.timeBetweenEvictionRunsMillis).toLong(),
        TimeUnit.MILLISECONDS
    )
    allowCoreThreadTimeOut(true)
}

@JvmSynthetic
internal fun openConnectionPool(
    path: String,
    sqlite: SQLite,
    configuration: DatabaseConfiguration,
    random: IRandom,
    key: DatabaseKey?
): Pair<SQLExecutorPool, SQLConnectionFactory> {
    val factory = SQLConnectionFactory(path, sqlite, configuration, random, key)
    val pool = createObjectPool(
        factory,
        sharedExecutor,
        configuration.toPoolConfiguration(path),
        retainPrimary = path.isInMemoryDatabase(),
        primaryBorrowWaitTimeoutMillis = configuration.borrowWaitTimeoutMillis
    )
    return pool to factory
}

/**
 * @since 0.12.1
 */
internal interface CloseableSQLExecutor : SQLExecutor, Closeable, IPooledObject<String> {
    fun interrupt()

    val isInterrupted: Boolean

    fun setProgressHandler(instructionCount: Int, handler: SQLProgressHandler?)

    fun setProgressHandlerIfIdle(instructionCount: Int, handler: SQLProgressHandler?)
}

internal data class ProgressHandlerSetting(val instructionCount: Int, val handler: SQLProgressHandler)

internal fun DatabaseConfiguration.toPoolConfiguration(path: String): PoolConfiguration {
    return PoolConfiguration(
        evictionDelayMillis = evictionDelayMillis,
        evictionIntervalMillis = timeBetweenEvictionRunsMillis,
        maxTotal = if (path.isInMemoryDatabase()) { 1 } else { maxConnectionPoolSize }
    )
}

internal fun String.isInMemoryDatabase(): Boolean = if (this == ":memory:") {
    true
} else if (startsWith(SQLITE_FILE_URI_PREFIX)) {
    val uri = substringBefore('#')
    val uriPath = uri.substringBefore('?').removePrefix(SQLITE_FILE_URI_PREFIX).decodeSQLiteUriComponent()
    val memoryMode = sqliteUriParameter(this, "mode") == "memory"
    uriPath == ":memory:" || memoryMode
} else {
    false
}

private fun sqliteUriParameter(path: String, name: String): String? = path.substringBefore('#').substringAfter('?', "")
    .splitToSequence('&')
    .mapNotNull { parameter ->
        val separator = parameter.indexOf('=')
        if (separator > 0) {
            parameter.substring(0, separator).decodeSQLiteUriComponent() to
                parameter.substring(separator + 1).decodeSQLiteUriComponent()
        } else {
            null
        }
    }.lastOrNull { it.first == name }?.second

private fun String.readOnlyUri(): String {
    if (!startsWith(SQLITE_FILE_URI_PREFIX) || sqliteUriParameter(this, "mode") !in READ_WRITE_URI_MODES) {
        return this
    }
    val uri = substringBefore('#')
    val queryStart = uri.indexOf('?')
    val query = uri.substring(queryStart + 1).split('&').joinToString("&") { parameter ->
        val separator = parameter.indexOf('=')
        if (separator > 0 && parameter.substring(0, separator).decodeSQLiteUriComponent() == "mode") {
            parameter.substring(0, separator + 1) + "ro"
        } else {
            parameter
        }
    }
    return uri.substring(0, queryStart + 1) + query + substring(uri.length)
}

private fun String.decodeSQLiteUriComponent(): String {
    // SQLite decodes escaped octets once, preserves literal '+', and truncates each component at %00.
    val encoded = this
    return buildString(length) {
        var index = 0
        while (index < encoded.length) {
            val high = encoded.getOrNull(index + 1)
                ?.takeIf { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                ?.digitToIntOrNull(URI_HEX_RADIX)
            val low = encoded.getOrNull(index + 2)
                ?.takeIf { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                ?.digitToIntOrNull(URI_HEX_RADIX)
            val character = if (encoded[index] == '%' && high != null && low != null) {
                index += URI_ESCAPE_LENGTH
                (high * URI_HEX_RADIX + low).toChar()
            } else {
                encoded[index++]
            }
            if (character == '\u0000') {
                break
            }
            append(character)
        }
    }
}

@ThreadSafe
internal class SQLConnectionFactory(
    private val path: String,
    private val sqlite: SQLite,
    private val configuration: DatabaseConfiguration,
    private val random: IRandom,
    private val key: DatabaseKey?
) : IObjectFactory<CloseableSQLExecutor> {
    @Suppress("unused")
    @Volatile
    private var keyReleased = 0
    private val busyLock = ReentrantLock()
    private val connections: MutableSet<CloseableSQLExecutor> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var progressHandlerSetting: ProgressHandlerSetting? = null

    override fun close() {
        if (keyReleasedUpdater.compareAndSet(this, 0, 1)) {
            key?.release()
        }
    }

    override fun destroyObject(obj: CloseableSQLExecutor) = busyLock.withLock {
        connections.remove(obj)
        obj.close()
    }

    fun interrupt() {
        connections.forEachCatching(CloseableSQLExecutor::interrupt)
    }

    val isInterrupted: Boolean
        get() = connections.any(CloseableSQLExecutor::isInterrupted)

    fun setProgressHandler(instructionCount: Int, handler: SQLProgressHandler?) {
        progressHandlerSetting = handler?.let { ProgressHandlerSetting(instructionCount, it) }
        connections.forEach { it.setProgressHandlerIfIdle(instructionCount, handler) }
    }

    override fun makeObject() = makeObject(SQL_OPEN_READONLY)

    override fun makePrimaryObject() = makeObject(
        if (path.startsWith(SQLITE_FILE_URI_PREFIX) && sqliteUriParameter(path, "mode") == "ro") {
            SQL_OPEN_READONLY
        } else {
            SQL_OPEN_READWRITE or SQL_OPEN_CREATE
        },
        primary = true
    )

    private fun makeObject(flags: Int, primary: Boolean = false) = busyLock.withLock {
        SQLConnection(
            // SQLite rejects a write-mode URI with read-only open flags; keep reader permissions read-only.
            if (primary) { path } else { path.readOnlyUri() },
            sqlite,
            configuration,
            flags,
            random,
            key,
            isPrimary = primary,
            progressHandlerSetting = ::progressHandlerSetting
        ).also { connection ->
            connections.add(connection)
            val latestProgressHandlerSetting = progressHandlerSetting
            connection.synchroniseProgressHandlerIfIdle(
                latestProgressHandlerSetting?.instructionCount ?: 0,
                latestProgressHandlerSetting?.handler
            )
        }
    }

    private companion object {
        val keyReleasedUpdater: AtomicIntegerFieldUpdater<SQLConnectionFactory> = AtomicIntegerFieldUpdater.newUpdater(
            SQLConnectionFactory::class.java,
            "keyReleased"
        )
    }
}
