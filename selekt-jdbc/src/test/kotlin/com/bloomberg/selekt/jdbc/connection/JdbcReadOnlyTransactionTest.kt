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

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class JdbcReadOnlyTransactionTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun snapshotSurvivesClosedResultsAndConcurrentWriter(prepared: Boolean) = source(poolSize = 2).use { source ->
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            assertEquals(1, reader.readValue(prepared))
            source.updateValue(2)
            assertEquals(1, reader.readValue(prepared), "A read-only transaction must retain its first snapshot")
            reader.commit()
            assertEquals(2, reader.readValue(prepared), "Commit must allow a new snapshot")
            reader.rollback()
        }
    }

    @Test
    fun walCheckpointAdvancesAfterReadOnlyTransactionEnds() = source().use { source ->
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            assertEquals(1, reader.readValue(false))
            source.connection.use { writer ->
                writer.updateValue(2)
                val checkpoint = writer.checkpoint("PASSIVE")
                assertTrue(checkpoint.second > checkpoint.third, "The active snapshot must retain WAL frames")
                reader.commit()
                assertEquals(Triple(0, 0, 0), writer.checkpoint("TRUNCATE"))
            }
        }
    }

    @Test
    fun concurrentReadOnlyTransactionsKeepDistinctSnapshotsWithoutClaimingTheWriter() = source().use { source ->
        source.connection.use { first ->
            source.connection.use { second ->
                first.isReadOnly = true
                first.autoCommit = false
                second.isReadOnly = true
                second.autoCommit = false
                assertEquals(1, first.readValue(false))
                source.updateValue(2)
                assertEquals(2, second.readValue(true))
                source.updateValue(3)
                assertEquals(1, first.readValue(false))
                assertEquals(2, second.readValue(true))
                first.rollback()
                assertEquals(3, first.readValue(false))
                first.commit()
                second.autoCommit = true
                assertEquals(3, second.readValue(true))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun readOnlySavepointCanBeginTheTransaction(named: Boolean) = source().use { source ->
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            val jdbcReader = reader as JdbcConnection
            assertFalse(jdbcReader.withSession { inTransaction })
            val savepoint = if (named) reader.setSavepoint("before_read") else reader.setSavepoint()
            assertTrue(jdbcReader.withSession { inTransaction })
            assertEquals(1, reader.readValue(false))
            source.updateValue(2)
            reader.rollback(savepoint)
            assertTrue(jdbcReader.withSession { inTransaction })
            val nextSavepoint = reader.setSavepoint("after_rollback")
            reader.releaseSavepoint(nextSavepoint)
            assertTrue(jdbcReader.withSession { inTransaction })
            assertEquals(1, reader.readValue(true))
            reader.rollback()
            assertFalse(jdbcReader.withSession { inTransaction })
            assertEquals(2, reader.readValue(false))
        }
    }

    @Test
    fun readOnlyModeCannotChangeDuringAnActiveTransaction() = source().use { source ->
        source.connection.use { reader ->
            reader.autoCommit = false
            reader.isReadOnly = true
            assertEquals(1, reader.readValue(false))
            reader.isReadOnly = true // Repeating a framework's existing setting is harmless.
            assertEquals("25001", assertFailsWith<SQLException> { reader.isReadOnly = false }.sqlState)
            assertTrue(reader.isReadOnly)
            reader.rollback()
            reader.isReadOnly = false
            reader.updateValue(2)
            assertEquals("25001", assertFailsWith<SQLException> { reader.isReadOnly = true }.sqlState)
            reader.rollback()
            assertEquals(1, reader.readValue(false))
        }
    }

    @Test
    fun closingReadOnlyTransactionReturnsTheOnlyReader() = source(poolSize = 2).use { source ->
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            assertEquals(1, reader.readValue(true))
            source.updateValue(2)
        }
        // A leaked reader would exhaust the pool instead of returning the committed value.
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            assertEquals(2, reader.readValue(false))
            reader.commit()
        }
    }

    @Test
    fun singleConnectionReadOnlyTransactionOwnsAndReleasesThePrimary() = source(poolSize = 1).use { source ->
        source.connection.use { reader ->
            reader.isReadOnly = true
            reader.autoCommit = false
            assertEquals(1, reader.readValue(false))
            source.connection.use { writer ->
                assertFailsWith<SQLException> { writer.updateValue(2) }
            }
        }
        source.updateValue(2)
        source.connection.use { assertEquals(2, it.readValue(false)) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun writableManualSelectBeginsARealTransaction(prepared: Boolean) = source().use { source ->
        source.connection.use { connection ->
            connection.autoCommit = false
            assertEquals(1, connection.readValue(prepared))
            source.connection.use { other ->
                assertFailsWith<SQLException> { other.updateValue(2) }
            }
            connection.updateValue(3)
            connection.rollback()
            assertEquals(1, connection.readValue(prepared))
        }
    }

    private fun source(poolSize: Int = 3): SelektDataSource = SelektDataSource().apply {
        databasePath = directory.resolve("transactions.db").toString()
        maxPoolSize = poolSize
        connection.use { setup ->
            setup.createStatement().use {
                it.execute("PRAGMA journal_mode=WAL")
                it.executeUpdate("CREATE TABLE entries(value INTEGER NOT NULL)")
                it.executeUpdate("INSERT INTO entries VALUES (1)")
            }
        }
    }

    private fun SelektDataSource.updateValue(value: Int) {
        connection.use { it.updateValue(value) }
    }

    private fun Connection.checkpoint(mode: String): Triple<Int, Int, Int> = createStatement().use { statement ->
        statement.executeQuery("PRAGMA wal_checkpoint($mode)").use { result ->
            assertTrue(result.next())
            Triple(result.getInt(1), result.getInt(2), result.getInt(3))
        }
    }

    private fun Connection.updateValue(value: Int) {
        createStatement().use { it.executeUpdate("UPDATE entries SET value=$value") }
    }

    private fun Connection.readValue(prepared: Boolean): Int = if (prepared) {
        prepareStatement("SELECT value FROM entries").use { statement ->
            statement.executeQuery().use { result ->
                assertTrue(result.next())
                result.getInt(1)
            }
        }
    } else {
        createStatement().use { statement ->
            statement.executeQuery("SELECT value FROM entries").use { result ->
                assertTrue(result.next())
                result.getInt(1)
            }
        }
    }
}
