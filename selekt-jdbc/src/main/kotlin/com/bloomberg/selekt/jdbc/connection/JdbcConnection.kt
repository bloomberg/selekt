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

package com.bloomberg.selekt.jdbc.connection

import com.bloomberg.selekt.SQLDatabase
import com.bloomberg.selekt.SQLDatabaseSession
import com.bloomberg.selekt.CancellationSignal
import com.bloomberg.selekt.OperationCancelledException
import com.bloomberg.selekt.StreamingBlobBatch
import com.bloomberg.selekt.StreamingBlobRow
import com.bloomberg.selekt.jdbc.SelektConnection
import com.bloomberg.selekt.jdbc.driver.SharedDatabase
import com.bloomberg.selekt.jdbc.exception.SQLExceptionMapper
import com.bloomberg.selekt.jdbc.lob.JdbcClob
import com.bloomberg.selekt.jdbc.metadata.JdbcDatabaseMetaData
import com.bloomberg.selekt.jdbc.statement.JdbcPreparedStatement
import com.bloomberg.selekt.jdbc.statement.JdbcStatement
import com.bloomberg.selekt.jdbc.statement.PreparedStatementCacheEntry
import com.bloomberg.selekt.jdbc.statement.isWalCheckpoint
import com.bloomberg.selekt.jdbc.util.ConnectionURL
import com.bloomberg.selekt.jdbc.util.getStrictBooleanProperty
import java.lang.invoke.MethodHandles
import java.sql.Blob
import java.sql.CallableStatement
import java.sql.Clob
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.NClob
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.sql.SQLWarning
import java.sql.SQLXML
import java.sql.Savepoint
import java.sql.Statement
import java.sql.Struct
import java.util.Properties
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import kotlin.concurrent.withLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory

private const val MAX_POOLED_STATEMENTS = 32
private const val MAX_RETAINED_WARNINGS = 16

/**
 * Operations on a connection and its statements and result sets share a reentrant lock.
 * This guards JDBC session state; native-library concurrency still depends on the SQLite build configuration.
 *
 * @since 0.28.0
 */
@Suppress("MethodOverloading", "TooGenericExceptionCaught", "Detekt.StringLiteralDuplication")
internal class JdbcConnection(
    private val sharedDatabase: SharedDatabase,
    private val connectionURL: ConnectionURL,
    private val properties: Properties
) : Connection, SelektConnection {
    companion object {
        private val logger: Logger = LoggerFactory.getLogger(JdbcConnection::class.java)

        private val CLOSED = MethodHandles.lookup().findVarHandle(
            JdbcConnection::class.java,
            "closed",
            Boolean::class.javaPrimitiveType
        )
    }

    internal val operationLock = ReentrantLock()

    private val sessionOwner = Any()
    private val database: SQLDatabase get() = sharedDatabase.database
    private val databaseSession: SQLDatabaseSession = database.openSession(
        beforePrimaryConnectionAccess = { sharedDatabase.checkPrimaryConnectionAccess(sessionOwner) },
        onTransactionStateChanged = { inTransaction ->
            sharedDatabase.synchronizeTransaction(sessionOwner, inTransaction)
        }
    )

    @Volatile
    private var closed = false
    private var autoCommit = true
    private var readOnly = false
    private var transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
    private var networkTimeout = 0
    private val holdability = ResultSet.CLOSE_CURSORS_AT_COMMIT
    private var warning: SQLWarning? = null
    private var retainedWarningCount = 0
    @GuardedBy("poolLock")
    private var preparedStatementPool: PreparedStatementPool? = null
    private val poolLock = ReentrantLock()

    private val _metaData by lazy { JdbcDatabaseMetaData(this, database, connectionURL) }

    init {
        try {
            validateConnectionProperties()
        } catch (e: Exception) {
            databaseSession.close()
            throw e
        }
    }

    override fun createStatement(): Statement = createStatement(
        ResultSet.TYPE_FORWARD_ONLY,
        ResultSet.CONCUR_READ_ONLY,
        holdability
    )

    override fun createStatement(resultSetType: Int, resultSetConcurrency: Int): Statement = createStatement(
        resultSetType,
        resultSetConcurrency,
        holdability
    )

    override fun createStatement(
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int
    ): Statement = operationLock.withLock {
        checkClosed()
        checkResultSetType(resultSetType)
        checkResultSetConcurrency(resultSetConcurrency)
        return@withLock JdbcStatement(this, database, resultSetType, resultSetConcurrency, resultSetHoldability)
    }

    override fun prepareStatement(sql: String): PreparedStatement = prepareStatement(
        sql,
        ResultSet.TYPE_FORWARD_ONLY,
        ResultSet.CONCUR_READ_ONLY,
        holdability
    )

    override fun prepareStatement(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int
    ): PreparedStatement = prepareStatement(sql, resultSetType, resultSetConcurrency, holdability)

    override fun prepareStatement(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int
    ): PreparedStatement = operationLock.withLock {
        checkClosed()
        checkResultSetType(resultSetType)
        checkResultSetConcurrency(resultSetConcurrency)
        val cachedEntry = poolLock.withLock {
            if (closed) {
                null
            } else {
                preparedStatementPool?.take(
                    sql,
                    resultSetType,
                    resultSetConcurrency,
                    resultSetHoldability
                )
            }
        }
        return@withLock JdbcPreparedStatement(
            this,
            database,
            sql,
            resultSetType,
            resultSetConcurrency,
            resultSetHoldability,
            cachedEntry
        )
    }

    override fun prepareStatement(
        sql: String,
        autoGeneratedKeys: Int
    ): PreparedStatement = operationLock.withLock {
        checkClosed()
        when (autoGeneratedKeys) {
            Statement.NO_GENERATED_KEYS -> Unit
            Statement.RETURN_GENERATED_KEYS -> addWarning(
                SQLWarning(
                    "SQLite does not support retrieval of auto-generated keys via PreparedStatement; " +
                        "use SELECT last_insert_rowid() instead."
                )
            )
            else -> throw SQLException(
                "Invalid autoGeneratedKeys value: $autoGeneratedKeys " +
                    "(expected NO_GENERATED_KEYS or RETURN_GENERATED_KEYS)"
            )
        }
        return@withLock prepareStatement(sql)
    }

    override fun prepareStatement(
        sql: String,
        columnIndexes: IntArray
    ): PreparedStatement = operationLock.withLock {
        checkClosed()
        if (columnIndexes.isNotEmpty()) {
            addWarning(
                SQLWarning("SQLite does not support retrieval of auto-generated keys by column index; ignoring.")
            )
        }
        return@withLock prepareStatement(sql)
    }

    override fun prepareStatement(
        sql: String,
        columnNames: Array<out String>
    ): PreparedStatement = operationLock.withLock {
        checkClosed()
        if (columnNames.isNotEmpty()) {
            addWarning(
                SQLWarning("SQLite does not support retrieval of auto-generated keys by column name; ignoring.")
            )
        }
        return@withLock prepareStatement(sql)
    }

    override fun prepareCall(sql: String): CallableStatement = operationLock.withLock {
        checkClosed()
        throw SQLException("SQLite does not support stored procedures")
    }

    override fun prepareCall(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int
    ): CallableStatement = operationLock.withLock {
        checkClosed()
        throw SQLException("SQLite does not support stored procedures")
    }

    override fun prepareCall(
        sql: String,
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int
    ): CallableStatement = operationLock.withLock {
        checkClosed()
        throw SQLException("SQLite does not support stored procedures")
    }

    override fun nativeSQL(sql: String): String = operationLock.withLock {
        checkClosed()
        return@withLock sql
    }

    override fun setAutoCommit(autoCommit: Boolean): Unit = operationLock.withLock {
        checkClosed()
        if (this.autoCommit == autoCommit) {
            return@withLock
        }
        runCatching {
            withSession {
                if (autoCommit && inTransaction) {
                    setTransactionSuccessful()
                    endTransaction()
                }
                this@JdbcConnection.autoCommit = autoCommit
            }
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    override fun getAutoCommit(): Boolean = operationLock.withLock { autoCommit }

    override fun commit(): Unit = operationLock.withLock {
        checkClosed()
        if (autoCommit) {
            throw SQLException("Cannot call commit() while in auto-commit mode")
        }
        runCatching {
            withSession {
                if (inTransaction) {
                    setTransactionSuccessful()
                    endTransaction()
                }
            }
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    override fun rollback(): Unit = operationLock.withLock {
        checkClosed()
        if (autoCommit) {
            throw SQLException("Cannot call rollback() while in auto-commit mode")
        }
        runCatching {
            withSession {
                if (inTransaction) {
                    endTransaction()
                }
            }
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    override fun rollback(savepoint: Savepoint?): Unit = operationLock.withLock {
        checkClosed()
        if (autoCommit) {
            throw SQLException("Cannot call rollback() while in auto-commit mode")
        } else if (savepoint == null) {
            rollback()
            return@withLock
        }
        if (savepoint is JdbcSavepoint && savepoint.invalidated) {
            throw SQLException("Savepoint ${savepoint.savepointName} has already been released or invalidated")
        }
        runCatching {
            withSession {
                rollbackToSavepoint(savepoint.savepointName)
                releaseSavepoint(savepoint.savepointName)
            }
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
        if (savepoint is JdbcSavepoint) {
            savepoint.invalidated = true
        }
    }

    override fun setSavepoint(): Savepoint = setSavepoint(null)

    override fun setSavepoint(name: String?): Savepoint = operationLock.withLock {
        checkClosed()
        if (autoCommit) {
            throw SQLException("Cannot create savepoint while in auto-commit mode")
        }
        return@withLock runCatching {
            ensureTransaction()
            JdbcSavepoint(withSession { setSavepoint(name) })
        }.getOrElse { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    override fun releaseSavepoint(savepoint: Savepoint): Unit = operationLock.withLock {
        checkClosed()
        if (savepoint is JdbcSavepoint && savepoint.invalidated) {
            throw SQLException("Savepoint ${savepoint.savepointName} has already been released or invalidated")
        }
        runCatching {
            withSession { releaseSavepoint(savepoint.savepointName) }
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
        if (savepoint is JdbcSavepoint) {
            savepoint.invalidated = true
        }
    }

    private class JdbcSavepoint(private val name: String) : Savepoint {
        @Volatile var invalidated: Boolean = false

        override fun getSavepointId(): Int = 0

        override fun getSavepointName(): String = name
    }

    override fun close(): Unit = operationLock.withLock {
        if (CLOSED.compareAndSet(this, false, true)) {
            try {
                closePreparedStatementPool()
            } finally {
                runCatching(databaseSession::close).onFailure { e ->
                    logger.debug("Error rolling back database session on connection close: {}", e.message)
                }
                sharedDatabase.releaseTransaction(sessionOwner)
                sharedDatabase.runCatching {
                    releaseConnection()
                }.onFailure { e ->
                    logger.debug("Error releasing database on connection close: {}", e.message)
                }
            }
        }
    }

    private fun closePreparedStatementPool() {
        poolLock.withLock {
            preparedStatementPool = null
        }
    }

    internal fun returnPreparedStatement(entry: PreparedStatementCacheEntry): Unit = operationLock.withLock {
        if (!closed) {
            poolLock.withLock {
                if (!closed) {
                    val pool = preparedStatementPool ?: PreparedStatementPool(MAX_POOLED_STATEMENTS).also {
                        preparedStatementPool = it
                    }
                    pool.put(entry)
                }
            }
        }
    }

    override fun isClosed(): Boolean = closed

    override fun getMetaData(): DatabaseMetaData = _metaData

    override fun setReadOnly(readOnly: Boolean): Unit = operationLock.withLock {
        checkClosed()
        if (this.readOnly != readOnly && withSession { inTransaction }) {
            throw SQLException("Cannot change read-only mode during a transaction", "25001")
        }
        this.readOnly = readOnly
    }

    override fun isReadOnly(): Boolean = operationLock.withLock { readOnly }

    override fun setCatalog(catalog: String?): Unit = operationLock.withLock {
        checkClosed()
    }

    override fun getCatalog(): String? = null

    override fun setTransactionIsolation(level: Int): Unit = operationLock.withLock {
        checkClosed()
        when (level) {
            Connection.TRANSACTION_SERIALIZABLE -> transactionIsolation = level
            else -> addWarning(
                SQLWarning("SQLite only supports TRANSACTION_SERIALIZABLE isolation level, ignoring level: $level")
            )
        }
    }

    override fun getTransactionIsolation(): Int = operationLock.withLock { transactionIsolation }

    override fun getWarnings(): SQLWarning? = operationLock.withLock { warning }

    override fun clearWarnings(): Unit = operationLock.withLock {
        warning = null
        retainedWarningCount = 0
    }

    override fun getTypeMap(): MutableMap<String, Class<*>> = mutableMapOf()

    override fun setTypeMap(map: MutableMap<String, Class<*>>?): Unit = operationLock.withLock {
        checkClosed()
    }

    override fun setHoldability(holdability: Int): Unit = operationLock.withLock {
        checkClosed()
        when (holdability) {
            ResultSet.CLOSE_CURSORS_AT_COMMIT -> Unit
            ResultSet.HOLD_CURSORS_OVER_COMMIT -> addWarning(
                SQLWarning("SQLite does not support holdable cursors, ignoring HOLD_CURSORS_OVER_COMMIT")
            )
            else -> throw SQLException("Unsupported holdability: $holdability")
        }
    }

    override fun getHoldability(): Int = holdability

    override fun setClientInfo(name: String, value: String?): Unit = operationLock.withLock {
        checkClosed()
        addWarning(SQLWarning("SQLite does not support client info properties, ignoring: $name=$value"))
    }

    override fun setClientInfo(properties: Properties?): Unit = operationLock.withLock {
        checkClosed()
        addWarning(SQLWarning("SQLite does not support client info properties, ignoring properties"))
    }

    override fun getClientInfo(name: String): String? = operationLock.withLock {
        checkClosed()
        return@withLock null
    }

    override fun getClientInfo(): Properties = operationLock.withLock {
        checkClosed()
        return@withLock Properties()
    }

    override fun createArrayOf(
        typeName: String,
        elements: Array<out Any?>
    ): java.sql.Array = throw SQLFeatureNotSupportedException("SQLite does not support arrays")

    override fun createStruct(
        typeName: String,
        attributes: Array<out Any?>
    ): Struct = throw SQLFeatureNotSupportedException("SQLite does not support structs")

    override fun createClob(): Clob = operationLock.withLock {
        checkClosed()
        return@withLock JdbcClob()
    }

    override fun createBlob(): Blob = throw SQLFeatureNotSupportedException("Use byte arrays instead of BLOBs with SQLite")

    override fun createNClob(): NClob = throw SQLFeatureNotSupportedException("SQLite does not support NCLOBs")

    override fun createSQLXML(): SQLXML = throw SQLFeatureNotSupportedException("SQLite does not support SQLXML")

    override fun isValid(timeout: Int): Boolean = operationLock.withLock {
        if (timeout < 0) {
            throw SQLException("Timeout must be non-negative")
        }
        if (isClosed) {
            return@withLock false
        }
        return@withLock runCatching {
            withSession { exec("SELECT 1") }
            true
        }.getOrElse { e ->
            logger.warn("Connection validation failed: {}", e.message)
            false
        }
    }

    override fun setNetworkTimeout(executor: Executor?, milliseconds: Int): Unit = operationLock.withLock {
        checkClosed()
        if (milliseconds < 0) {
            throw SQLException("Network timeout must be non-negative")
        }
        addWarning(SQLWarning("SQLite does not support network timeouts, ignoring timeout: $milliseconds"))
    }

    override fun getNetworkTimeout(): Int = operationLock.withLock { networkTimeout }

    override fun getSchema(): String? = null

    override fun setSchema(schema: String?): Unit = operationLock.withLock {
        checkClosed()
    }

    override fun abort(executor: Executor?): Unit = operationLock.withLock {
        close()
    }

    override fun <T> unwrap(iface: Class<T>): T = when {
        iface.isAssignableFrom(this::class.java) ->
            @Suppress("UNCHECKED_CAST")
            this as T
        else -> throw SQLException("Cannot unwrap to ${iface.name}")
    }

    override fun isWrapperFor(iface: Class<*>): Boolean = iface.isAssignableFrom(this::class.java)

    override fun insertBlobs(batch: StreamingBlobBatch, rows: Iterable<StreamingBlobRow>): Int =
        insertBlobsInternal(batch, rows, null)

    override fun insertBlobs(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal
    ): Int = insertBlobsInternal(batch, rows, cancellationSignal)

    private fun insertBlobsInternal(
        batch: StreamingBlobBatch,
        rows: Iterable<StreamingBlobRow>,
        cancellationSignal: CancellationSignal?
    ): Int = operationLock.withLock {
        checkClosed()
        checkWritable()
        return@withLock try {
            ensureTransaction()
            withSession {
                if (cancellationSignal == null) {
                    this.insertBlobs(batch, rows)
                } else {
                    this.insertBlobs(batch, rows, cancellationSignal)
                }
            }
        } catch (e: Exception) {
            throw when (e) {
                is OperationCancelledException -> SQLExceptionMapper.mapCancellation(e, "BLOB batch was cancelled")
                is SQLException -> SQLExceptionMapper.mapException(e)
                else -> SQLExceptionMapper.mapException(SQLException(e.message, e))
            }
        }
    }

    private fun checkClosed() {
        if (isClosed) {
            throw SQLException("Connection is closed")
        }
    }

    private fun validateConnectionProperties() {
        runCatching {
            properties.getStrictBooleanProperty("foreignKeys", true)
        }.onFailure { e ->
            throw SQLExceptionMapper.mapException(e as? SQLException ?: SQLException(e.message, e))
        }
    }

    internal fun ensureTransaction(sql: String) {
        if (!autoCommit) {
            ensureTransaction(isWalCheckpoint = sql.isWalCheckpoint())
        }
    }

    internal fun ensureTransaction(isWalCheckpoint: Boolean = false) {
        // A checkpoint needs the primary connection, but cannot run inside a transaction.
        // Leave an existing transaction intact so SQLite can reject the checkpoint without committing it.
        if (!autoCommit && !isWalCheckpoint) {
            withSession {
                if (!inTransaction) {
                    if (readOnly) {
                        databaseSession.beginReadOnlyTransaction()
                    } else {
                        beginImmediateTransaction()
                    }
                }
            }
        }
    }

    internal fun <T> withSession(block: SQLDatabase.() -> T): T = operationLock.withLock {
        checkClosed()
        sharedDatabase.checkTransactionThread(sessionOwner)
        return@withLock databaseSession.execute(block)
    }

    internal fun checkWritable() {
        if (readOnly) {
            throw SQLException("attempt to write a readonly database (SQLITE_READONLY)")
        }
        sharedDatabase.checkPrimaryConnectionAccess(sessionOwner)
    }

    internal fun addWarning(newWarning: SQLWarning): Unit = operationLock.withLock {
        when {
            warning == null -> {
                warning = newWarning
                retainedWarningCount = 1
            }
            retainedWarningCount < MAX_RETAINED_WARNINGS -> {
                warning?.setNextWarning(newWarning)
                ++retainedWarningCount
            }
        }
    }

    private fun checkResultSetType(resultSetType: Int) {
        if (resultSetType != ResultSet.TYPE_FORWARD_ONLY && resultSetType != ResultSet.TYPE_SCROLL_SENSITIVE) {
            throw SQLException(
                "SQLite supports TYPE_FORWARD_ONLY and TYPE_SCROLL_SENSITIVE result sets, not $resultSetType"
            )
        }
    }

    private fun checkResultSetConcurrency(resultSetConcurrency: Int) {
        if (resultSetConcurrency != ResultSet.CONCUR_READ_ONLY) {
            throw SQLException("SQLite only supports CONCUR_READ_ONLY concurrency")
        }
    }
}
