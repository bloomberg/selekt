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

import com.bloomberg.selekt.jdbc.driver.EncryptionKeySource
import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import com.zaxxer.hikari.HikariDataSource
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

internal class EncryptedFrameworkIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun jooqAndHikariCanReopenAnEncryptedSelektDatabase() {
        val file = directory.resolve("encrypted.db")
        source(file, KEY).use { source ->
            val config = DriverUnderTest.SELEKT.configuration().apply { dataSource = source.source }
            HikariDataSource(config).use { pool ->
                val context = DSL.using(pool, SQLDialect.SQLITE)
                context.connection(DriverUnderTest.SELEKT::assertDriver)
                context.execute("CREATE TABLE secrets (value TEXT NOT NULL)")
                context.transaction { configuration ->
                    DSL.using(configuration).execute("INSERT INTO secrets VALUES (?)", "encrypted value")
                }
            }
        }
        val header = Files.newInputStream(file).use { it.readNBytes(16) }
        assertEquals(16, header.size)
        assertFalse("SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII).contentEquals(header))
        assertCannotRead(file, null)
        assertCannotRead(file, "fedcba9876543210fedcba9876543210")
        // Reopening with the correct key also checks that the failed attempts left the database intact.
        source(file, KEY).use { source ->
            val config = DriverUnderTest.SELEKT.configuration().apply { dataSource = source.source }
            HikariDataSource(config).use { pool ->
                val context = DSL.using(pool, SQLDialect.SQLITE)
                context.connection(DriverUnderTest.SELEKT::assertDriver)
                assertEquals("encrypted value", context.fetchSingle("SELECT value FROM secrets").get(0, String::class.java))
            }
        }
    }

    private fun assertCannotRead(file: Path, key: String?) {
        source(file, key).use { source ->
            val config = DriverUnderTest.SELEKT.configuration().apply {
                dataSource = source.source
                initializationFailTimeout = 1
            }
            val failure = assertThrows<Exception> {
                HikariDataSource(config).use { pool ->
                    DSL.using(pool, SQLDialect.SQLITE).fetchSingle("SELECT value FROM secrets")
                }
            }
            val notADatabase = generateSequence<Throwable>(failure) { it.cause }
                .any { it is SQLException && it.errorCode == 26 }
            assertTrue(notADatabase, "Expected SQLITE_NOTADB from a missing or incorrect encryption key: $failure")
        }
    }

    private fun source(file: Path, literalKey: String?): DriverUnderTest.DataSourceHandle {
        val source = SelektDataSource().apply { databasePath = file.toAbsolutePath().toString() }
        if (literalKey != null) {
            val key = literalKey.toCharArray()
            try {
                source.setEncryption(EncryptionKeySource.Literal(key))
            } finally {
                key.fill('\u0000')
            }
        }
        return DriverUnderTest.DataSourceHandle(source, source::close)
    }

    private companion object {
        const val KEY = "0123456789abcdef0123456789abcdef"
    }
}
