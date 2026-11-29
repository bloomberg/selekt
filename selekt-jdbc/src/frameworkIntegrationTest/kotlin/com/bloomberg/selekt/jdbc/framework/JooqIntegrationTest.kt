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
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.atomic.AtomicInteger
import org.jooq.DSLContext
import org.jooq.ExecuteListener
import org.jooq.SQLDialect
import org.jooq.conf.FetchTriggerValuesAfterReturning
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource

internal class JooqIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun ddlReturningCrudAndMetadata(driver: DriverUnderTest) {
        driver.pool(directory.resolve("jooq.db")).use { pool ->
            val context = schema(pool)
            context.connection(driver::assertDriver)
            val inserted = context.insertInto(ITEMS, NAME, PAYLOAD, NOTE)
                .values("jOOQ \u03bb", byteArrayOf(0, 1, -1), null)
                .returningResult(ID).fetchSingle()
            val id = inserted.value1()
            assertNotNull(id)
            assertTrue(id ?: 0L > 0)
            val row = context.select(ID, NAME, PAYLOAD, NOTE).from(ITEMS).where(ID.eq(id)).fetchSingle()
            assertEquals("jOOQ \u03bb", row.get(NAME))
            assertArrayEquals(byteArrayOf(0, 1, -1), row.get(PAYLOAD))
            assertNull(row.get(NOTE))
            assertEquals(1, context.update(ITEMS).set(NAME, "updated").set(NOTE, "present").where(ID.eq(id)).execute())
            assertEquals("present", context.select(NOTE).from(ITEMS).where(NAME.eq("updated")).fetchSingle(NOTE))
            val table = context.meta().getTables("items").first()
            assertNotNull(table.field("id"))
            assertNotNull(table.field("payload"))
            assertNotNull(table.primaryKey)
            assertEquals(1, context.deleteFrom(ITEMS).where(ID.eq(id)).execute())
            assertEquals(0, context.fetchCount(ITEMS))
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun nativeReturningSupportsInsertUpdateAndDelete(driver: DriverUnderTest) {
        driver.pool(directory.resolve("returning.db")).use { pool ->
            val context = schema(pool)
            context.settings().fetchTriggerValuesAfterReturning = FetchTriggerValuesAfterReturning.NEVER
            val id = context.insertInto(ITEMS, NAME).values("inserted").returningResult(ID).fetchSingle(ID)
            assertNotNull(id)
            assertEquals("updated", context.update(ITEMS).set(NAME, "updated").where(ID.eq(id))
                .returningResult(NAME).fetchSingle(NAME))
            assertEquals(id, context.deleteFrom(ITEMS).where(ID.eq(id)).returningResult(ID).fetchSingle(ID))
            assertEquals(0, context.fetchCount(ITEMS))
        }
    }

    @ParameterizedTest
    @MethodSource("returningModes")
    fun nativeReturningUsesForwardOnlyStatementsForAllRequestedModes(driver: DriverUnderTest, requestedType: Int) {
        driver.pool(directory.resolve("mode-$driver-$requestedType.db")).use { pool ->
            val context = schema(pool)
            context.settings().fetchTriggerValuesAfterReturning = FetchTriggerValuesAfterReturning.NEVER
            val actualType = AtomicInteger(-1)
            context.configuration().set(ExecuteListener.onPrepareEnd { event ->
                try {
                    actualType.set(event.statement()?.resultSetType ?: -1)
                } catch (failure: SQLException) {
                    throw AssertionError("Could not inspect the JDBC statement", failure)
                }
            })
            val query = context.insertInto(ITEMS, NAME).values("requested mode").returningResult(ID)
                .resultSetType(requestedType)
            assertNotNull(query.fetchSingle(ID))
            // jOOQ 3.19 prepares native DML RETURNING as forward-only even when its ResultQuery requests scrolling.
            assertEquals(ResultSet.TYPE_FORWARD_ONLY, actualType.get())
            assertEquals(1, context.fetchCount(ITEMS))
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun preparedBatchAndNestedTransactionSavepoints(driver: DriverUnderTest) {
        driver.pool(directory.resolve("transactions.db")).use { pool ->
            val context = schema(pool)
            context.transaction { configuration ->
                val transaction = DSL.using(configuration)
                transaction.connection(driver::assertDriver)
                val counts = transaction.batch(transaction.insertInto(ITEMS, NAME).values(null as String?))
                    .bind("alpha").bind("beta").execute()
                assertEquals(2, counts.size)
                // JDBC permits SUCCESS_NO_INFO; the exact persisted rows are checked below as well.
                for (count in counts) {
                    assertTrue(count == 1 || count == Statement.SUCCESS_NO_INFO)
                }
                assertThrows<IllegalStateException> {
                    transaction.transaction { nested ->
                        DSL.using(nested).insertInto(ITEMS, NAME).values("rolled back savepoint").execute()
                        error("rollback nested transaction")
                    }
                }
                transaction.insertInto(ITEMS, NAME).values("gamma").execute()
            }
            assertEquals(listOf("alpha", "beta", "gamma"), context.select(NAME).from(ITEMS).orderBy(ID).fetch(NAME))
            assertThrows<IllegalStateException> {
                context.transaction { configuration ->
                    DSL.using(configuration).deleteFrom(ITEMS).execute()
                    error("rollback outer transaction")
                }
            }
            assertEquals(3, context.fetchCount(ITEMS))
            assertEquals(listOf("beta"), context.select(NAME).from(ITEMS).orderBy(ID).limit(1).offset(1).fetch(NAME))
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun constraintFailureRollsBackTransactionAndPoolRemainsUsable(driver: DriverUnderTest) {
        driver.pool(directory.resolve("constraint.db")).use { pool ->
            val context = schema(pool)
            assertThrows<DataAccessException> {
                context.transaction { configuration ->
                    val transaction = DSL.using(configuration)
                    transaction.insertInto(ITEMS, NAME).values("duplicate").execute()
                    transaction.insertInto(ITEMS, NAME).values("duplicate").execute()
                }
            }
            assertEquals(0, context.fetchCount(ITEMS))
            assertEquals(1, context.insertInto(ITEMS, NAME).values("recovered").execute())
            assertEquals("recovered", context.select(NAME).from(ITEMS).fetchSingle(NAME))
        }
    }

    private fun schema(pool: HikariDataSource): DSLContext {
        val context = DSL.using(pool, SQLDialect.SQLITE)
        context.createTable(ITEMS)
            .column(ID, SQLDataType.BIGINT.identity(true))
            .column(NAME, SQLDataType.VARCHAR(255).nullable(false))
            .column(PAYLOAD, SQLDataType.BLOB)
            .column(NOTE, SQLDataType.VARCHAR(255))
            .constraint(DSL.primaryKey(ID)).constraint(DSL.unique(NAME)).execute()
        return context
    }

    private companion object {
        val ITEMS = DSL.table(DSL.name("items"))
        val ID = DSL.field(DSL.name("id"), Long::class.javaObjectType)
        val NAME = DSL.field(DSL.name("name"), String::class.java)
        val PAYLOAD = DSL.field(DSL.name("payload"), ByteArray::class.java)
        val NOTE = DSL.field(DSL.name("note"), String::class.java)

        @JvmStatic
        fun returningModes(): List<Arguments> = DriverUnderTest.entries.flatMap { driver ->
            listOf(ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.TYPE_SCROLL_SENSITIVE)
                .map { type -> Arguments.of(driver, type) }
        }
    }
}
