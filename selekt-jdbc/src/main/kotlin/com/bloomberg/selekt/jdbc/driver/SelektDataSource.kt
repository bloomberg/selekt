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

package com.bloomberg.selekt.jdbc.driver

import com.bloomberg.selekt.CommonThreadLocalRandom
import com.bloomberg.selekt.commons.zero
import com.bloomberg.selekt.DatabaseConfiguration
import com.bloomberg.selekt.DatabaseKey
import com.bloomberg.selekt.SQLCipherCompatibility
import com.bloomberg.selekt.SQLCode
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.SQLite
import com.bloomberg.selekt.SQLiteJournalMode
import com.bloomberg.selekt.externalSQLiteSingleton
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.util.ConnectionURL
import com.bloomberg.selekt.jdbc.util.getStrictBooleanProperty
import java.io.PrintWriter
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.logging.Logger as JulLogger
import javax.sql.DataSource
import kotlin.concurrent.read
import kotlin.concurrent.write
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * @since 0.28.0
 */
sealed interface EncryptionKeySource {
    data class Literal(val key: CharArray) : EncryptionKeySource {
        fun zero() { key.fill('\u0000') }

        override fun equals(other: Any?): Boolean = other is Literal && key.contentEquals(other.key)

        override fun hashCode(): Int = key.contentHashCode()
    }
}

internal class DataSourceLifecycle {
    private val lock = ReentrantReadWriteLock(true)

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() = closed

    fun <T> withOpenDataSource(block: () -> T): T = lock.read {
        if (closed) {
            throw SQLException("DataSource is closed")
        }
        block()
    }

    fun <T> withOpenDataSourceForUpdate(block: () -> T): T = lock.write {
        if (closed) {
            throw SQLException("DataSource is closed")
        }
        block()
    }

    fun close(block: () -> Unit): Boolean = lock.write {
        if (closed) {
            false
        } else {
            closed = true
            block()
            true
        }
    }
}

/**
 * Owns in-memory databases until [close] or replacement of their encryption configuration.
 * Closing the final JDBC connection does not discard an in-memory database owned by this data source.
 * Each connection request captures the database path and connection settings together. Individual setters publish
 * separate updates; a sequence of setter calls is not a batch update. Existing connections retain their settings.
 * Configure related settings before sharing the data source when they must take effect together.
 */
@Suppress("TooGenericExceptionCaught")
class SelektDataSource internal constructor(
    private val databaseCache: SharedDatabaseCache
) : DataSource, AutoCloseable {
    constructor() : this(SharedDatabaseCache())

    companion object {
        private const val PROPERTY_BORROW_WAIT_TIMEOUT = "borrowWaitTimeoutMillis"
        private const val PROPERTY_BUSY_TIMEOUT = "busyTimeout"
        private const val PROPERTY_PAGE_CACHE_SIZE_KIB = "pageCacheSizeKiB"
        private const val PROPERTY_MMAP_SIZE_BYTES = "mmapSizeBytes"
        private const val PROPERTY_CURSOR_WINDOW_SIZE = "cursorWindowSize"
        private const val PROPERTY_CURSOR_WINDOW_BYTE_SIZE = "cursorWindowByteSize"
        private const val PROPERTY_FOREIGN_KEYS = "foreignKeys"
        private const val PROPERTY_JOURNAL_MODE = "journalMode"
        private const val PROPERTY_POOL_SIZE = "poolSize"
        private const val PROPERTY_SQLCIPHER_COMPATIBILITY = "sqlCipherCompatibility"
    }

    private val logger: Logger = LoggerFactory.getLogger(SelektDataSource::class.java)
    private val lifecycle = DataSourceLifecycle()
    private val configurationLock = Any()

    @Volatile
    private var url: String = ""

    /** SQLite database path or `file:` URI. URIs must contain at most one decoded `mode` parameter. */
    @Volatile
    var databasePath: String = ""
        set(value) {
            synchronized(configurationLock) {
                field = value
                url = "jdbc:sqlite:$value"
            }
        }

    @Volatile
    var maxPoolSize: Int = DEFAULT_JDBC_POOL_SIZE
        set(value) {
            require(value > 0) { "Pool size must be positive" }
            synchronized(configurationLock) { field = value }
        }

    private var configuredBorrowWaitTimeoutMillis: Long? = null

    /**
     * Maximum primary connection wait in milliseconds, from `-1` to [Long.MAX_VALUE].
     * Defaults to [busyTimeout] until explicitly set; `-1` waits indefinitely and `0` fails immediately
     * if the primary connection is unavailable.
     */
    var borrowWaitTimeoutMillis: Long
        get() = synchronized(configurationLock) { configuredBorrowWaitTimeoutMillis ?: busyTimeout.toLong() }
        set(value) {
            require(value >= -1L) { "Connection borrow timeout must be non-negative or -1" }
            synchronized(configurationLock) { configuredBorrowWaitTimeoutMillis = value }
        }

    @Volatile
    var busyTimeout: Int = DatabaseConfiguration.COMMON_BUSY_TIMEOUT_MILLIS
        set(value) {
            require(value >= 0) { "Busy timeout must be non-negative" }
            synchronized(configurationLock) { field = value }
        }

    /**
     * Approximate page-cache size per physical connection in KiB, or `null` for SQLite's default.
     * Selekt passes this to SQLite as a negative `PRAGMA cache_size` value, denoting KiB rather than pages.
     */
    @Volatile
    var pageCacheSizeKiB: Int? = null
        set(value) {
            require(value == null || value > 0) { "Page cache size must be positive when specified" }
            synchronized(configurationLock) { field = value }
        }

    /**
     * Maximum bytes to memory map per physical connection, or `null` for SQLite's default; `0` disables mmap.
     * Any non-negative [Long] is accepted as a requested upper bound; SQLite caps it to the native build or platform
     * limit, including on 32-bit builds. Encrypted database pages are not memory mapped.
     * Each connection request snapshots this setting once for both its cache identity and physical configuration.
     * Changes affect subsequent requests; existing connections retain their settings. An in-flight request may use
     * the preceding value, and changing back to a previous value can reuse its cached database and connection pool.
     */
    @Volatile
    var mmapSizeBytes: Long? = null
        set(value) {
            require(value == null || value >= 0L) { "Memory map size must be non-negative when specified" }
            synchronized(configurationLock) { field = value }
        }

    @Volatile
    var cursorWindowSize: Int = DEFAULT_JDBC_CURSOR_WINDOW_SIZE
        set(value) {
            require(value > 0) { "Cursor window size must be positive" }
            synchronized(configurationLock) { field = value }
        }

    @Volatile
    var cursorWindowByteSize: Int = DEFAULT_JDBC_CURSOR_WINDOW_BYTE_SIZE
        set(value) {
            require(value >= DatabaseConfiguration.MINIMUM_CURSOR_WINDOW_BYTE_SIZE) {
                "Cursor window byte size must be at least ${DatabaseConfiguration.MINIMUM_CURSOR_WINDOW_BYTE_SIZE}"
            }
            synchronized(configurationLock) { field = value }
        }

    @Volatile
    var journalMode: String = "WAL"
        set(value) {
            val isValidMode = try {
                SQLiteJournalMode.valueOf(value.uppercase())
                true
            } catch (e: IllegalArgumentException) {
                logger.debug("Invalid journal mode value '{}': {}", value, e.message)
                false
            }
            require(isValidMode) { "Invalid journal mode: $value" }
            synchronized(configurationLock) { field = value }
        }

    @Volatile
    var foreignKeys: Boolean = true
        set(value) {
            synchronized(configurationLock) { field = value }
        }

    /** SQLCipher format used by encrypted connections. Defaults to [SQLCipherCompatibility.V4]. */
    @Volatile
    var sqlCipherCompatibility: SQLCipherCompatibility = SQLCipherCompatibility.V4

    private val keyLock = Any()

    @Volatile
    private var keySource: EncryptionKeySource? = null

    val encryptionEnabled: Boolean
        get() = keySource != null


    @Volatile
    private var loginTimeoutSeconds = 0

    @Volatile
    private var logWriter: PrintWriter? = null

    internal val cachedDatabaseCount: Int
        get() = databaseCache.size

    override fun getConnection(): Connection = getConnection(null, null)

    override fun getConnection(username: String?, password: String?): Connection = lifecycle.withOpenDataSource {
        if (username != null || password != null) {
            throw SQLException(
                "SelektDataSource ignores explicit username/password credentials; " +
                    "configure encryption via setEncryption(...) at DataSource construction time.",
                "28000"
            )
        }
        // The lifecycle read lock spans both snapshots and database acquisition. setEncryption() and close()
        // require its write lock, so the captured key remains current when the connection settings are captured.
        val (encryptionKeyBytes, keyHash) = snapshotEncryptionKey()
        try {
            runCatching {
                val (connectionURL, mergedProperties) = snapshotConnectionSettings()
                val database = getOrCreateDatabase(connectionURL, mergedProperties, encryptionKeyBytes, keyHash)
                runCatching {
                    JdbcConnection(database, connectionURL, mergedProperties).also {
                        warnAboutUnknownUrlProperties(it, connectionURL, listOf(
                            PROPERTY_POOL_SIZE, PROPERTY_BORROW_WAIT_TIMEOUT, PROPERTY_BUSY_TIMEOUT,
                            PROPERTY_PAGE_CACHE_SIZE_KIB, PROPERTY_MMAP_SIZE_BYTES, PROPERTY_CURSOR_WINDOW_SIZE,
                            PROPERTY_CURSOR_WINDOW_BYTE_SIZE, PROPERTY_JOURNAL_MODE, PROPERTY_FOREIGN_KEYS
                        ))
                    }
                }.getOrElse {
                    runCatching(database::releaseConnection)
                    throw it
                }
            }.getOrElse { e ->
                throw if (e is SQLException) {
                    SQLExceptionMapper.mapException(e)
                } else {
                    SQLExceptionMapper.mapException("Failed to create connection: ${e.message}", -1, -1, e)
                }
            }
        } finally {
            encryptionKeyBytes?.zero()
        }
    }

    /**
     * Stores an internal copy of a literal key. The caller retains ownership of the supplied [CharArray]
     * and should zero it after this method returns.
     */
    fun setEncryption(keySource: EncryptionKeySource?) {
        lifecycle.withOpenDataSourceForUpdate {
            if (replaceEncryptionKeySource(keySource)) {
                databaseCache.clear()
            }
        }
    }

    private fun replaceEncryptionKeySource(source: EncryptionKeySource?): Boolean {
        val next = if (source is EncryptionKeySource.Literal) {
            KeyEncoding.validateLength(source.key)
            EncryptionKeySource.Literal(source.key.copyOf())
        } else {
            source
        }
        return synchronized(keyLock) {
            if (keySource == next) {
                (next as? EncryptionKeySource.Literal)?.zero()
                false
            } else {
                (keySource as? EncryptionKeySource.Literal)?.zero()
                keySource = next
                true
            }
        }
    }

    private fun snapshotEncryptionKey(): Pair<ByteArray?, String?> = synchronized(keyLock) {
        when (val source = keySource) {
            is EncryptionKeySource.Literal -> KeyEncoding.encode(source.key).let { it to hashKeyBytes(it) }
            null -> null to null
        }
    }

    override fun close() {
        val closedNow = lifecycle.close {
            replaceEncryptionKeySource(null)
            databaseCache.close()
        }
        if (closedNow) {
            logger.info("SelektDataSource closed")
        }
    }

    fun isClosed(): Boolean = lifecycle.isClosed

    override fun getLogWriter(): PrintWriter? = logWriter

    override fun setLogWriter(out: PrintWriter?) {
        logWriter = out
    }

    override fun setLoginTimeout(seconds: Int) {
        if (seconds < 0) {
            throw SQLException("Login timeout must be non-negative")
        }
        loginTimeoutSeconds = seconds
    }

    override fun getLoginTimeout(): Int = loginTimeoutSeconds

    override fun getParentLogger(): JulLogger = JulLogger.getLogger(SelektDataSource::class.java.name)

    override fun <T> unwrap(iface: Class<T>): T {
        if (iface.isInstance(this)) {
            @Suppress("UNCHECKED_CAST")
            return this as T
        }
        throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isInstance(this)

    private fun buildConnectionURL(): ConnectionURL {
        if (url.isEmpty()) {
            throw SQLException("No database path or URL specified")
        }
        return ConnectionURL.parse(url)
    }

    private fun snapshotConnectionSettings(): Pair<ConnectionURL, Properties> = synchronized(configurationLock) {
        buildConnectionURL() to buildConnectionProperties()
    }

    private fun buildConnectionProperties(): Properties = Properties().apply {
        setProperty(PROPERTY_POOL_SIZE, maxPoolSize.toString())
        setProperty(PROPERTY_BORROW_WAIT_TIMEOUT, borrowWaitTimeoutMillis.toString())
        setProperty(PROPERTY_BUSY_TIMEOUT, busyTimeout.toString())
        pageCacheSizeKiB?.let { setProperty(PROPERTY_PAGE_CACHE_SIZE_KIB, it.toString()) }
        mmapSizeBytes?.let { setProperty(PROPERTY_MMAP_SIZE_BYTES, it.toString()) }
        setProperty(PROPERTY_CURSOR_WINDOW_SIZE, cursorWindowSize.toString())
        setProperty(PROPERTY_CURSOR_WINDOW_BYTE_SIZE, cursorWindowByteSize.toString())
        setProperty(PROPERTY_JOURNAL_MODE, journalMode)
        setProperty(PROPERTY_FOREIGN_KEYS, foreignKeys.toString())
        setProperty(PROPERTY_SQLCIPHER_COMPATIBILITY, sqlCipherCompatibility.name)
    }

    private fun getOrCreateDatabase(
        connectionURL: ConnectionURL,
        properties: Properties,
        encryptionKeyBytes: ByteArray?,
        keyHash: String?
    ): SharedDatabase {
        val cacheKey = buildCacheKey(connectionURL, properties, keyHash)
        val idlePolicy = if (connectionURL.isInMemoryDatabase) {
            DatabaseIdlePolicy.RETAIN_UNTIL_CLEARED
        } else {
            DatabaseIdlePolicy.EVICT_AFTER_TIMEOUT
        }
        return databaseCache.acquire(cacheKey, idlePolicy) {
            createDatabase(connectionURL, properties, encryptionKeyBytes)
        }
    }

    private fun createDatabase(
        connectionURL: ConnectionURL,
        properties: Properties,
        encryptionKeyBytes: ByteArray?
    ): SQLDatabase {
        val configuration = buildDatabaseConfiguration(properties).let {
            if (connectionURL.isReadOnly) { it.copy(journalMode = null) } else { it }
        }
        val sqlite = object : SQLite(externalSQLiteSingleton()) {
            override fun throwSQLException(
                code: SQLCode,
                extendedCode: SQLCode,
                message: String,
                context: String?
            ): Nothing {
                throw SQLExceptionMapper.mapException(message, code, extendedCode)
            }
        }
        return encryptionKeyBytes?.let { DatabaseKey.take(sqlite, it) }.use {
            SQLDatabase(
                path = connectionURL.databasePath,
                sqlite = sqlite,
                configuration = configuration,
                key = it,
                random = CommonThreadLocalRandom
            ).initialiseForJdbc(checkNotNull(configuration.foreignKeys))
        }
    }

    private fun buildDatabaseConfiguration(properties: Properties): DatabaseConfiguration {
        val poolSizeValue = properties.getProperty(PROPERTY_POOL_SIZE).toInt()
        val borrowWaitTimeoutValue = properties.getProperty(PROPERTY_BORROW_WAIT_TIMEOUT).toLong()
        val busyTimeoutValue = properties.getProperty(PROPERTY_BUSY_TIMEOUT).toInt()
        val pageCacheSizeKiBValue = properties.getPositiveIntProperty(PROPERTY_PAGE_CACHE_SIZE_KIB)
        val cursorWindowSizeValue = properties.getProperty(PROPERTY_CURSOR_WINDOW_SIZE).toInt()
        val cursorWindowByteSizeValue = properties.getProperty(PROPERTY_CURSOR_WINDOW_BYTE_SIZE).toInt()
        val journalModeValue = SQLiteJournalMode.valueOf(
            properties.getProperty(PROPERTY_JOURNAL_MODE).uppercase()
        )
        val sqlCipherCompatibilityValue = SQLCipherCompatibility.valueOf(
            properties.getProperty(PROPERTY_SQLCIPHER_COMPATIBILITY).uppercase()
        )
        val baseConfig = journalModeValue.databaseConfiguration
        return baseConfig.copy(
            maxConnectionPoolSize = poolSizeValue,
            journalMode = journalModeValue,
            borrowWaitTimeoutMillis = borrowWaitTimeoutValue,
            busyTimeoutMillis = busyTimeoutValue,
            pageCacheSizeKiB = pageCacheSizeKiBValue,
            mmapSizeBytes = properties.getNonNegativeLongProperty(PROPERTY_MMAP_SIZE_BYTES),
            foreignKeys = properties.getStrictBooleanProperty(PROPERTY_FOREIGN_KEYS, true),
            useNativeTransactionListeners = true,
            cursorWindowSize = cursorWindowSizeValue,
            cursorWindowByteSize = cursorWindowByteSizeValue,
            sqlCipherCompatibility = sqlCipherCompatibilityValue
        )
    }

    private fun buildCacheKey(
        connectionURL: ConnectionURL,
        properties: Properties,
        keyHash: String?
    ): String = buildString {
        append(connectionURL.databasePath)
        append("?borrowWaitTimeoutMillis=").append(properties.getProperty(PROPERTY_BORROW_WAIT_TIMEOUT))
        append("&busyTimeout=").append(properties.getProperty(PROPERTY_BUSY_TIMEOUT))
        properties.getProperty(PROPERTY_PAGE_CACHE_SIZE_KIB)?.let {
            append("&pageCacheSizeKiB=").append(it)
        }
        properties.getProperty(PROPERTY_MMAP_SIZE_BYTES)?.let {
            append("&mmapSizeBytes=").append(it)
        }
        append("&cursorWindowSize=").append(properties.getProperty(PROPERTY_CURSOR_WINDOW_SIZE))
        append("&cursorWindowByteSize=").append(properties.getProperty(PROPERTY_CURSOR_WINDOW_BYTE_SIZE))
        append("&foreignKeys=").append(properties.getProperty(PROPERTY_FOREIGN_KEYS))
        append("&journalMode=").append(properties.getProperty(PROPERTY_JOURNAL_MODE))
        append("&poolSize=").append(properties.getProperty(PROPERTY_POOL_SIZE))
        append("&sqlCipherCompatibility=").append(properties.getProperty(PROPERTY_SQLCIPHER_COMPATIBILITY))
        keyHash?.let { append("&keyHash=").append(it) }
    }
}
