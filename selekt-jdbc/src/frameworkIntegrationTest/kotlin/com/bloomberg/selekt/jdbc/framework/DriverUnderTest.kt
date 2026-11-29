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

package com.bloomberg.selekt.jdbc.framework

import com.bloomberg.selekt.jdbc.SelektConnection
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import com.bloomberg.selekt.jdbc.driver.SelektDriver
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Path
import java.sql.Connection
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.sqlite.SQLiteConnection
import org.sqlite.SQLiteDataSource

// Both drivers accept jdbc:sqlite:. Select explicitly so service-loader order cannot hide a failure.
internal enum class DriverUnderTest(
    val driverClassName: String,
    private val connectionType: Class<*>,
    private val driverName: String
) {
    SELEKT(SelektDriver::class.java.name, SelektConnection::class.java, "Selekt SQLite JDBC"),
    XERIAL(org.sqlite.JDBC::class.java.name, SQLiteConnection::class.java, "SQLite JDBC");

    fun pool(file: Path): HikariDataSource = HikariDataSource(configuration().apply {
        jdbcUrl = "jdbc:sqlite:${file.toAbsolutePath()}"
        driverClassName = this@DriverUnderTest.driverClassName
    })

    fun configuration(): HikariConfig = HikariConfig().apply {
        maximumPoolSize = 2
        minimumIdle = 0
        connectionTimeout = 5_000
        validationTimeout = 1_000
        initializationFailTimeout = 5_000
        connectionInitSql = "PRAGMA foreign_keys = ON"
    }

    fun assertDriver(connection: Connection) {
        assertEquals(driverName, connection.metaData.driverName)
        assertEquals("SQLite", connection.metaData.databaseProductName)
        assertTrue(connectionType.isInstance(connection.unwrap(connectionType)))
    }

    fun physicalConnection(connection: Connection): Connection = connection.unwrap(connectionType) as Connection

    fun dataSource(file: Path): DataSourceHandle {
        if (this == SELEKT) {
            val source = SelektDataSource().apply { databasePath = file.toAbsolutePath().toString() }
            return DataSourceHandle(source, source::close)
        }
        val source = SQLiteDataSource().apply { url = "jdbc:sqlite:${file.toAbsolutePath()}" }
        return DataSourceHandle(source) { }
    }

    internal class DataSourceHandle(val source: DataSource, private val onClose: () -> Unit) : AutoCloseable {
        override fun close() = onClose()
    }
}
