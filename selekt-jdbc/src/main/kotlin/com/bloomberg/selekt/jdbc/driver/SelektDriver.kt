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

import com.bloomberg.selekt.DatabaseConfiguration
import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.SQLiteJournalMode
import com.bloomberg.selekt.SelektVersion
import com.bloomberg.selekt.externalSQLiteSingleton
import com.bloomberg.selekt.jdbc.connection.JdbcConnection
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.util.ConnectionURL
import com.bloomberg.selekt.jdbc.util.getStrictBooleanProperty
import java.sql.Connection
import java.sql.Driver
import java.sql.DriverManager
import java.sql.DriverPropertyInfo
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLWarning
import java.util.Properties
import java.util.SortedSet
import java.util.logging.Logger as JulLogger
import kotlin.concurrent.thread
import org.slf4j.Logger
import org.slf4j.LoggerFactory

internal const val DEFAULT_JDBC_CURSOR_WINDOW_SIZE = 1024
internal const val DEFAULT_JDBC_CURSOR_WINDOW_BYTE_SIZE = DatabaseConfiguration.JVM_DEFAULT_CURSOR_WINDOW_BYTE_SIZE
internal const val DEFAULT_JDBC_POOL_SIZE = 4

private const val PROPERTY_POOL_SIZE = "poolSize"
private const val PROPERTY_BUSY_TIMEOUT = "busyTimeout"
private const val PROPERTY_BORROW_WAIT_TIMEOUT = "borrowWaitTimeoutMillis"
private const val PROPERTY_PAGE_CACHE_SIZE_KIB = "pageCacheSizeKiB"
private const val PROPERTY_MMAP_SIZE_BYTES = "mmapSizeBytes"
private const val PROPERTY_CURSOR_WINDOW_SIZE = "cursorWindowSize"
private const val PROPERTY_CURSOR_WINDOW_BYTE_SIZE = "cursorWindowByteSize"
private const val PROPERTY_JOURNAL_MODE = "journalMode"
private const val PROPERTY_FOREIGN_KEYS = "foreignKeys"

internal val SUPPORTED_JDBC_PROPERTIES: Set<String> = setOf(
    PROPERTY_POOL_SIZE, PROPERTY_BORROW_WAIT_TIMEOUT, PROPERTY_BUSY_TIMEOUT, PROPERTY_PAGE_CACHE_SIZE_KIB,
    PROPERTY_MMAP_SIZE_BYTES, PROPERTY_CURSOR_WINDOW_SIZE, PROPERTY_CURSOR_WINDOW_BYTE_SIZE,
    PROPERTY_JOURNAL_MODE, PROPERTY_FOREIGN_KEYS
)

private val SQLITE_URI_PROPERTIES = setOf("mode", "cache", "immutable", "nolock", "psow", "vfs", "modeof", "8_3_names")

/**
 * Supports the URL format: jdbc:sqlite:path/to/database.sqlite[?properties]. SQLite `file:` URIs retain their
 * full query for primary opens and cache identity. Secondary connections replace `mode=rw`/`mode=rwc` with `mode=ro`
 * while preserving other URI content. `mode=ro` opens a read-only database without changing its journal mode.
 * Duplicate decoded `mode` parameters in `file:` URIs are unsupported.
 * Classpath resource URLs are unsupported. Unknown URL properties produce connection warnings.
 *
 * Supported connection properties:
 * - poolSize: Maximum connection pool size (integer, default: 4)
 * - borrowWaitTimeoutMillis: Primary connection wait in milliseconds (long, -1 to Long.MAX_VALUE;
 *   defaults to busyTimeout; -1 waits indefinitely, 0 fails immediately if the primary is unavailable)
 * - busyTimeout: SQLite busy timeout in milliseconds (integer, default: 2500)
 * - pageCacheSizeKiB: Approximate page-cache size per physical connection in KiB, applied as a negative SQLite
 *   `PRAGMA cache_size` value so SQLite interprets it as KiB rather than pages (positive integer, optional)
 * - mmapSizeBytes: Maximum bytes to memory map per physical connection (non-negative long, optional; 0 disables mmap).
 *   Any non-negative long is accepted; SQLite caps it to its native/platform limit, including on 32-bit builds.
 *   Encrypted database pages are not memory mapped.
 * - cursorWindowSize: Maximum rows retained in a scrollable cursor window (positive integer, default: 1024)
 * - cursorWindowByteSize: Maximum estimated bytes retained in a scrollable cursor window (integer, default: 2097152)
 * - journalMode: SQLite journal mode (DELETE, WAL, MEMORY, etc., default: WAL)
 * - foreignKeys: Enable foreign key constraints (true/false, default: true)
 *
 * Typed ResultSet.getObject accepts primitive and boxed numeric targets and JDBC/java.time local temporal
 * targets. Local temporal text is parsed directly to preserve fractional seconds and avoid default-time-zone
 * normalization. Conversion failures are reported as SQLException.
 *
 * SQL transaction commands execute through the managed session, so subsequent statements participate
 * in the transaction until SQL COMMIT or ROLLBACK. SQL BEGIN rejects nesting; SQL savepoints require an
 * active transaction. Query-only and batch calls reject transaction control. SQL commands leave the JDBC
 * auto-commit setting unchanged.
 *
 * Operations on one JDBC connection and its owned statements and result sets are serialized.
 * This does not establish concurrency safety across independent connections or direct core API access:
 * SQLite builds with THREADSAFE=0 require application-wide coordination of SQLite calls.
 *
 * getInt on text follows SQLite integer-prefix conversion, including whitespace, signs and overflow clamping.
 *
 * Transactions belong to the JDBC connection and support sequential handoff between threads.
 * Competing logical connections on the transaction's active thread are rejected to avoid a writer-pool deadlock.
 *
 * Unrecognised URL and Properties names produce SQLWarning entries and log warnings without their values.
 * Xerial-style property aliases are not applied; use the supported camel-case names listed above.
 * The foreignKeys default remains true.
 *
 * A private in-memory database is released when its final JDBC connection closes. Use an explicitly
 * owned [SelektDataSource] to retain an in-memory database between connections.
 *
 * @since 0.28.0
 */
@Suppress("TooGenericExceptionCaught")
class SelektDriver : Driver {
    companion object {
        private val logger: Logger = LoggerFactory.getLogger(SelektDriver::class.java)

        const val DRIVER_NAME = "Selekt JDBC Driver"

        @JvmStatic
        val DRIVER_VERSION: String get() = SelektVersion.version

        @JvmStatic
        val MAJOR_VERSION: Int get() = SelektVersion.majorVersion

        @JvmStatic
        val MINOR_VERSION: Int get() = SelektVersion.minorVersion

        @JvmStatic
        val PATCH_VERSION: Int get() = SelektVersion.patchVersion

        private const val PROPERTY_KEY = "key"

        private const val ENCRYPTION_KEY_UNSUPPORTED_MESSAGE =
            "Encryption keys are not supported by SelektDriver because JDBC URLs and Properties use " +
                "immutable Strings that cannot be scrubbed; use SelektDataSource.setEncryption with a CharArray"

        private val BOOLEAN_CHOICES = arrayOf("true", "false")

        private val databaseCache = SharedDatabaseCache()

        init {
            runCatching {
                DriverManager.registerDriver(SelektDriver())
                Runtime.getRuntime().addShutdownHook(thread(
                    start = false,
                    name = "selekt-driver-shutdown"
                ) {
                    databaseCache.close()
                })
                logger.info("{} {} registered successfully", DRIVER_NAME, DRIVER_VERSION)
            }.onFailure { e ->
                logger.error("Failed to register {}: {}", DRIVER_NAME, e.message)
                throw SQLException("Failed to register Selekt JDBC driver", e)
            }
        }
    }

    override fun connect(url: String, info: Properties): Connection? = if (!acceptsURL(url)) {
        null
    } else {
        rejectEncryptionKey(url, info)
        runCatching {
            val connectionURL = ConnectionURL.parse(url)
            val mergedProperties = mergeProperties(connectionURL.properties, info)
            canonicalizeConnectionProperties(mergedProperties)
            val sharedDatabase = getOrCreateDatabase(connectionURL, mergedProperties)
            runCatching {
                JdbcConnection(sharedDatabase, connectionURL, mergedProperties).also {
                    warnAboutUnknownProperties(
                        it,
                        connectionURL,
                        info
                    )
                }
            }.getOrElse {
                runCatching(sharedDatabase::releaseConnection)
                throw it
            }
        }.getOrElse { e ->
            if (e is SQLFeatureNotSupportedException) {
                throw e
            }
            throw SQLExceptionMapper.mapException(
                "Failed to create JDBC connection: ${e.message}",
                -1,
                -1,
                e
            )
        }
    }

    override fun acceptsURL(url: String?): Boolean = url != null && ConnectionURL.isValidUrl(url)

    override fun getPropertyInfo(url: String, info: Properties): Array<DriverPropertyInfo> = if (!acceptsURL(url)) {
        throw SQLException("Invalid JDBC URL format")
    } else {
        rejectEncryptionKey(url, info)
        arrayOf(
            DriverPropertyInfo(
                PROPERTY_POOL_SIZE,
                info.getProperty(PROPERTY_POOL_SIZE, DEFAULT_JDBC_POOL_SIZE.toString())
            ).apply {
                description = "Maximum connection pool size"
                required = false
            },
            DriverPropertyInfo(
                PROPERTY_BUSY_TIMEOUT,
                info.getProperty(
                    PROPERTY_BUSY_TIMEOUT,
                    DatabaseConfiguration.COMMON_BUSY_TIMEOUT_MILLIS.toString()
                )
            ).apply {
                description = "SQLite busy timeout in milliseconds"
                required = false
            },
            borrowWaitPropertyInfo(mergeProperties(ConnectionURL.parse(url).properties, info)),
            DriverPropertyInfo(
                PROPERTY_PAGE_CACHE_SIZE_KIB,
                info.getProperty(PROPERTY_PAGE_CACHE_SIZE_KIB)
            ).apply {
                description = "Approximate page-cache size per physical connection in KiB"
                required = false
            },
            DriverPropertyInfo(PROPERTY_MMAP_SIZE_BYTES, info.getProperty(PROPERTY_MMAP_SIZE_BYTES)).apply {
                description = "Maximum memory map size per physical connection in bytes; 0 disables mmap"
                required = false
            },
            DriverPropertyInfo(
                PROPERTY_CURSOR_WINDOW_SIZE,
                info.getProperty(PROPERTY_CURSOR_WINDOW_SIZE, DEFAULT_JDBC_CURSOR_WINDOW_SIZE.toString())
            ).apply {
                description = "Maximum rows retained in a scrollable cursor window"
                required = false
            },
            DriverPropertyInfo(
                PROPERTY_CURSOR_WINDOW_BYTE_SIZE,
                info.getProperty(PROPERTY_CURSOR_WINDOW_BYTE_SIZE, DEFAULT_JDBC_CURSOR_WINDOW_BYTE_SIZE.toString())
            ).apply {
                description = "Maximum estimated bytes retained in a scrollable cursor window"
                required = false
            },
            DriverPropertyInfo(PROPERTY_JOURNAL_MODE, info.getProperty(PROPERTY_JOURNAL_MODE, "WAL")).apply {
                description = "SQLite journal mode"
                required = false
                choices = arrayOf("DELETE", "WAL", "MEMORY", "PERSIST", "TRUNCATE", "OFF")
            },
            DriverPropertyInfo(PROPERTY_FOREIGN_KEYS, info.getProperty(PROPERTY_FOREIGN_KEYS, "true")).apply {
                description = "Enable foreign key constraints"
                required = false
                choices = BOOLEAN_CHOICES
            }
        )
    }

    private fun borrowWaitPropertyInfo(info: Properties): DriverPropertyInfo = DriverPropertyInfo(
        PROPERTY_BORROW_WAIT_TIMEOUT,
        info.getProperty(PROPERTY_BORROW_WAIT_TIMEOUT, info.getProperty(
            PROPERTY_BUSY_TIMEOUT, DatabaseConfiguration.COMMON_BUSY_TIMEOUT_MILLIS.toString()
        ))
    ).apply {
        description = "Primary connection wait in milliseconds, from -1 to ${Long.MAX_VALUE}; " +
            "-1 waits indefinitely, 0 fails immediately if unavailable; defaults to busyTimeout"
        required = false
    }

    override fun getMajorVersion(): Int = MAJOR_VERSION

    override fun getMinorVersion(): Int = MINOR_VERSION

    override fun jdbcCompliant(): Boolean = false

    override fun getParentLogger(): JulLogger = JulLogger.getLogger(SelektDriver::class.java.name)

    private fun getOrCreateDatabase(
        connectionURL: ConnectionURL,
        properties: Properties
    ): SharedDatabase {
        val cacheKey = buildCacheKey(connectionURL, properties)
        val idlePolicy = if (connectionURL.isInMemoryDatabase) {
            DatabaseIdlePolicy.RELEASE_IMMEDIATELY
        } else {
            DatabaseIdlePolicy.EVICT_AFTER_TIMEOUT
        }
        return databaseCache.acquire(cacheKey, idlePolicy) { createDatabase(connectionURL, properties) }
    }

    private fun createDatabase(
        connectionURL: ConnectionURL,
        properties: Properties
    ): SQLDatabase {
        val configuration = buildDatabaseConfiguration(properties).let {
            if (connectionURL.isReadOnly) { it.copy(journalMode = null) } else { it }
        }
        val sqlite = object : com.bloomberg.selekt.SQLite(
            externalSQLiteSingleton()
        ) {
            override fun throwSQLException(
                code: com.bloomberg.selekt.SQLCode,
                extendedCode: com.bloomberg.selekt.SQLCode,
                message: String,
                context: String?
            ): Nothing {
                throw SQLExceptionMapper.mapException(message, code, extendedCode)
            }
        }
        return SQLDatabase(
            path = connectionURL.databasePath,
            sqlite = sqlite,
            configuration = configuration,
            key = null,
            random = com.bloomberg.selekt.CommonThreadLocalRandom
        ).initialiseForJdbc(checkNotNull(configuration.foreignKeys))
    }

    private fun buildDatabaseConfiguration(properties: Properties): DatabaseConfiguration = properties.run {
        val poolSize = getProperty(PROPERTY_POOL_SIZE)?.toIntOrNull() ?: DEFAULT_JDBC_POOL_SIZE
        val busyTimeout = getProperty(PROPERTY_BUSY_TIMEOUT)?.toIntOrNull()
            ?: DatabaseConfiguration.COMMON_BUSY_TIMEOUT_MILLIS
        val pageCacheSizeKiB = getPositiveIntProperty(PROPERTY_PAGE_CACHE_SIZE_KIB)
        val cursorWindowSize = getProperty(PROPERTY_CURSOR_WINDOW_SIZE)?.toIntOrNull()
            ?: DEFAULT_JDBC_CURSOR_WINDOW_SIZE
        val cursorWindowByteSize = getProperty(PROPERTY_CURSOR_WINDOW_BYTE_SIZE)?.toIntOrNull()
            ?: DEFAULT_JDBC_CURSOR_WINDOW_BYTE_SIZE
        val journalMode = getProperty(PROPERTY_JOURNAL_MODE)?.let {
            SQLiteJournalMode.valueOf(it.uppercase())
        } ?: SQLiteJournalMode.WAL
        val baseConfig = journalMode.databaseConfiguration
        baseConfig.copy(
            maxConnectionPoolSize = poolSize,
            journalMode = journalMode,
            busyTimeoutMillis = busyTimeout,
            borrowWaitTimeoutMillis = getBorrowWaitTimeoutProperty(busyTimeout.toLong()),
            pageCacheSizeKiB = pageCacheSizeKiB,
            mmapSizeBytes = getNonNegativeLongProperty(PROPERTY_MMAP_SIZE_BYTES),
            foreignKeys = getStrictBooleanProperty(PROPERTY_FOREIGN_KEYS, true),
            useNativeTransactionListeners = true,
            cursorWindowSize = cursorWindowSize,
            cursorWindowByteSize = cursorWindowByteSize
        )
    }

    private fun rejectEncryptionKey(url: String, properties: Properties) {
        if (ConnectionURL.containsEncryptionKey(url) || containsEncryptionKey(properties)) {
            logger.warn(ENCRYPTION_KEY_UNSUPPORTED_MESSAGE)
            throw SQLFeatureNotSupportedException(ENCRYPTION_KEY_UNSUPPORTED_MESSAGE, "0A000")
        }
    }

    private fun containsEncryptionKey(properties: Properties): Boolean = properties.keys.any {
        it is String && it.equals(PROPERTY_KEY, ignoreCase = true)
    } || properties.stringPropertyNames().any { it.equals(PROPERTY_KEY, ignoreCase = true) }

    private fun mergeProperties(
        urlProperties: Properties,
        additionalProperties: Properties
    ): Properties = Properties().apply {
        putAll(urlProperties)
        putAll(additionalProperties)
    }

    private fun canonicalizeConnectionProperties(properties: Properties) {
        val foreignKeys = properties.getStrictBooleanProperty(PROPERTY_FOREIGN_KEYS, true)
        properties.setProperty(PROPERTY_FOREIGN_KEYS, foreignKeys.toString())
    }

    private fun buildCacheKey(
        connectionURL: ConnectionURL,
        properties: Properties
    ): String {
        val propertiesString = listOf(
            PROPERTY_BUSY_TIMEOUT,
            PROPERTY_BORROW_WAIT_TIMEOUT,
            PROPERTY_PAGE_CACHE_SIZE_KIB,
            PROPERTY_MMAP_SIZE_BYTES,
            PROPERTY_CURSOR_WINDOW_SIZE,
            PROPERTY_CURSOR_WINDOW_BYTE_SIZE,
            PROPERTY_FOREIGN_KEYS,
            PROPERTY_JOURNAL_MODE,
            PROPERTY_POOL_SIZE
        ).mapNotNull { key ->
            properties.getProperty(key)?.let { "$key=$it" }
        }.joinToString("&")
        return buildString {
            append(connectionURL.databasePath)
            append('?')
            append(propertiesString)
        }
    }
}

internal fun Properties.getPositiveIntProperty(name: String): Int? = getProperty(name)?.let { value ->
    val parsedValue = requireNotNull(value.toIntOrNull()) { "$name must be an integer" }
    require(parsedValue > 0) { "$name must be positive" }
    parsedValue
}

internal fun Properties.getNonNegativeLongProperty(name: String): Long? = getProperty(name)?.let { value ->
    val parsedValue = requireNotNull(value.toLongOrNull()) { "$name must be a 64-bit integer" }
    require(parsedValue >= 0L) { "$name must be non-negative" }
    parsedValue
}

internal fun Properties.getBorrowWaitTimeoutProperty(defaultValue: Long): Long =
    getProperty("borrowWaitTimeoutMillis")?.let { value ->
        val parsed = requireNotNull(value.toLongOrNull()) { "borrowWaitTimeoutMillis must be a 64-bit integer" }
        require(parsed >= -1L) { "borrowWaitTimeoutMillis must be non-negative or -1" }
        parsed
    } ?: defaultValue

internal fun warnAboutUnknownProperties(
    connection: JdbcConnection,
    url: ConnectionURL,
    additionalProperties: Properties? = null
) {
    var unknown: SortedSet<String>? = null
    val isFileUri = url.databasePath.startsWith("file:")
    for (name in url.properties.keys) {
        unknown = collectUnknownProperty(unknown, name, isFileUri)
    }
    if (additionalProperties != null) {
        // Include inherited String properties without assuming that callers only use String keys/values.
        for (name in additionalProperties.stringPropertyNames()) {
            unknown = collectUnknownProperty(unknown, name)
        }
        for (name in additionalProperties.keys) {
            unknown = collectUnknownProperty(unknown, name)
        }
    }
    for (name in unknown ?: return) {
        val advice = when (name) {
            "journal_mode" -> "use 'journalMode' instead"
            "busy_timeout" -> "use 'busyTimeout' instead"
            "foreign_keys" -> "use 'foreignKeys' instead"
            else -> "it may be ignored"
        }
        val message = "Unrecognised JDBC property '$name'; $advice"
        connection.addWarning(SQLWarning(message))
        LoggerFactory.getLogger(SelektDriver::class.java).warn("{}", message)
    }
}

private fun collectUnknownProperty(
    names: SortedSet<String>?,
    name: Any,
    allowUriProperties: Boolean = false
): SortedSet<String>? {
    if (name !is String) {
        return names
    }
    return if (name in SUPPORTED_JDBC_PROPERTIES || allowUriProperties && name in SQLITE_URI_PROPERTIES) {
        names
    } else {
        val result = names ?: sortedSetOf()
        result.add(name)
        result
    }
}
