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

import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.Statement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

internal class HikariIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    @Suppress("Detekt.NestedBlockDepth")
    fun driverClassConfigurationSupportsGeneratedKeysAndIndependentConnections(driver: DriverUnderTest) {
        driver.pool(directory.resolve("driver.db")).use { pool ->
            pool.connection.use { first ->
                pool.connection.use { second ->
                    driver.assertDriver(first)
                    driver.assertDriver(second)
                    assertTrue(first.isValid(1))
                    assertTrue(second.isValid(1))
                    assertEquals(2, pool.hikariPoolMXBean.activeConnections)
                    first.createStatement().use { statement ->
                        statement.executeUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)")
                    }
                    first.prepareStatement("INSERT INTO items(name) VALUES (?)", Statement.RETURN_GENERATED_KEYS)
                        .use { insert ->
                            insert.setString(1, "pooled \u03bb")
                            assertEquals(1, insert.executeUpdate())
                            insert.generatedKeys.use { keys ->
                                assertTrue(keys.next())
                                assertEquals(1L, keys.getLong(1))
                                assertFalse(keys.next())
                            }
                        }
                    assertEquals("pooled \u03bb", name(second))
                }
            }
            assertEquals(0, pool.hikariPoolMXBean.activeConnections)
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun returningDirtyConnectionRollsBackAndResetsAutoCommit(driver: DriverUnderTest) {
        val config = driver.configuration().apply {
            maximumPoolSize = 1
            minimumIdle = 1
            maxLifetime = 0
            keepaliveTime = 0
            driverClassName = driver.driverClassName
            jdbcUrl = "jdbc:sqlite:${directory.resolve("reset.db")}"
        }
        HikariDataSource(config).use { pool ->
            val physical = pool.connection.use { connection ->
                driver.assertDriver(connection)
                val underlying = driver.physicalConnection(connection)
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT)")
                    statement.executeUpdate("INSERT INTO items VALUES (1, 'committed')")
                }
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.executeUpdate("UPDATE items SET name = 'uncommitted'")
                }
                underlying
            }
            pool.connection.use { connection ->
                driver.assertDriver(connection)
                // Reusing the same connection ensures rollback and state reset cannot be masked by replacement.
                assertSame(physical, driver.physicalConnection(connection))
                assertTrue(connection.autoCommit)
                assertTrue(connection.isValid(1))
                assertEquals("committed", name(connection))
                connection.autoCommit = false
                connection.createStatement().use { statement ->
                    statement.executeUpdate("UPDATE items SET name = 'next borrower'")
                }
                connection.commit()
            }
            pool.connection.use { connection ->
                assertEquals("next borrower", name(connection))
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    @Suppress("Detekt.NestedBlockDepth")
    fun dataSourceConfigurationSupportsValidationAndReborrowing(driver: DriverUnderTest) {
        driver.dataSource(directory.resolve("datasource.db")).use { source ->
            val config = driver.configuration().apply { dataSource = source.source }
            HikariDataSource(config).use { pool ->
                pool.connection.use { connection ->
                    driver.assertDriver(connection)
                    connection.createStatement().use { statement ->
                        statement.executeUpdate("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT)")
                        statement.executeUpdate("INSERT INTO items VALUES (1, 'data source')")
                    }
                }
                pool.connection.use { connection ->
                    driver.assertDriver(connection)
                    assertTrue(connection.isValid(1))
                    assertEquals("data source", name(connection))
                }
            }
        }
    }

    private fun name(connection: Connection): String = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT name FROM items ORDER BY id").use { result ->
            assertTrue(result.next())
            val value = result.getString(1)
            assertFalse(result.next())
            value
        }
    }
}
