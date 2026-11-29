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
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.nio.file.Path
import java.sql.ResultSet
import java.sql.SQLException
import org.hibernate.HibernateException
import org.hibernate.ScrollMode
import org.hibernate.SessionFactory
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource

internal class HibernateIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun schemaGenerationIdentityCrudAndTypedValues(driver: DriverUnderTest) {
        driver.pool(directory.resolve("hibernate.db")).use { pool ->
            factory(pool).use { factory ->
                val id = factory.fromTransaction { session ->
                    session.doWork(driver::assertDriver)
                    val item = Item("Hibernate \u03bb", byteArrayOf(0, 1, -1), null)
                    session.persist(item)
                    session.flush()
                    assertNotNull(item.id)
                    assertTrue(item.id ?: 0L > 0)
                    item.id
                }
                factory.inTransaction { session ->
                    val item = session.find(Item::class.java, id)
                    assertEquals("Hibernate \u03bb", item.name)
                    assertArrayEquals(byteArrayOf(0, 1, -1), item.payload)
                    assertNull(item.note)
                    assertEquals(0, item.version)
                    item.name = "updated"
                    item.note = "now present"
                }
                factory.inTransaction { session ->
                    val item = session.createQuery("from FrameworkItem where name = :name", Item::class.java)
                        .setParameter("name", "updated").singleResult
                    assertEquals(id, item.id)
                    assertEquals("now present", item.note)
                    assertEquals(1, item.version)
                    session.remove(item)
                }
                factory.inTransaction { session ->
                    assertEquals(0L, session.createQuery("select count(*) from FrameworkItem", Long::class.javaObjectType)
                        .singleResult)
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DriverUnderTest::class)
    fun rollbackDoesNotLeakFlushedChangesToTheNextSession(driver: DriverUnderTest) {
        driver.pool(directory.resolve("rollback.db")).use { pool ->
            factory(pool).use { factory ->
                factory.inTransaction { session -> session.persist(Item("committed", byteArrayOf(1), null)) }
                factory.openSession().use { session ->
                    val transaction = session.beginTransaction()
                    session.persist(Item("rolled back", byteArrayOf(2), "discard"))
                    session.createMutationQuery("update FrameworkItem set note = 'discard'").executeUpdate()
                    session.flush()
                    transaction.rollback()
                }
                factory.inTransaction { session ->
                    session.doWork(driver::assertDriver)
                    val items = session.createQuery("from FrameworkItem order by id", Item::class.java).resultList
                    assertEquals(1, items.size)
                    assertEquals("committed", items[0].name)
                    assertNull(items[0].note)
                    session.persist(Item("after rollback", byteArrayOf(3), null))
                }
                factory.inTransaction { session ->
                    assertEquals(2L, session.createQuery("select count(*) from FrameworkItem", Long::class.javaObjectType)
                        .singleResult)
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("returningModes")
    fun nativeReturningHonoursRequestedScrollMode(driver: DriverUnderTest, requestedType: Int) {
        val mode = when (requestedType) {
            ResultSet.TYPE_FORWARD_ONLY -> ScrollMode.FORWARD_ONLY
            ResultSet.TYPE_SCROLL_INSENSITIVE -> ScrollMode.SCROLL_INSENSITIVE
            ResultSet.TYPE_SCROLL_SENSITIVE -> ScrollMode.SCROLL_SENSITIVE
            else -> throw IllegalArgumentException("Unexpected result set type: $requestedType")
        }
        driver.pool(directory.resolve("mode-$driver-$requestedType.db")).use { pool ->
            factory(pool, forceScrollable = true).use { factory ->
                val sql = "INSERT INTO framework_items(name, version) VALUES ('requested mode', 0) RETURNING id"
                if (requestedType == ResultSet.TYPE_FORWARD_ONLY) {
                    factory.inTransaction { session ->
                        session.createNativeQuery(sql, Long::class.javaObjectType).scroll(mode).use { results ->
                            assertTrue(results.next())
                            assertTrue(results.get() > 0)
                            assertFalse(results.next())
                        }
                    }
                } else {
                    val failure = assertThrows<HibernateException> {
                        factory.inTransaction { session ->
                            session.createNativeQuery(sql, Long::class.javaObjectType).scroll(mode).use { it.next() }
                        }
                    }
                    assertInstanceOf(SQLException::class.java, failure.cause)
                }
                factory.inTransaction { session ->
                    assertEquals(if (requestedType == ResultSet.TYPE_FORWARD_ONLY) 1L else 0L,
                        session.createQuery("select count(*) from FrameworkItem", Long::class.javaObjectType).singleResult)
                }
            }
        }
    }

    private fun factory(pool: HikariDataSource, forceScrollable: Boolean = false): SessionFactory {
        val builder = StandardServiceRegistryBuilder()
            .applySetting("hibernate.connection.datasource", pool)
            .applySetting("hibernate.dialect", "org.hibernate.community.dialect.SQLiteDialect")
            .applySetting("hibernate.hbm2ddl.auto", "create-drop")
            .applySetting("hibernate.hbm2ddl.halt_on_error", true)
            .applySetting("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_RELEASE_AFTER_TRANSACTION")
        if (forceScrollable) {
            builder.applySetting("hibernate.jdbc.use_scrollable_resultset", true)
        }
        val registry = builder.build()
        try {
            return MetadataSources(registry).addAnnotatedClass(Item::class.java).buildMetadata().buildSessionFactory()
        } catch (failure: RuntimeException) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        } catch (failure: Error) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        }
    }

    @Entity(name = "FrameworkItem")
    @Table(name = "framework_items")
    internal open class Item protected constructor() {
        @field:Id
        @field:GeneratedValue(strategy = GenerationType.IDENTITY)
        open var id: Long? = null

        @field:Column(nullable = false)
        open var name: String = ""

        open var payload: ByteArray? = null
        open var note: String? = null

        @field:Version
        open var version: Int = 0

        constructor(name: String, payload: ByteArray, note: String?) : this() {
            this.name = name
            this.payload = payload
            this.note = note
        }
    }

    private companion object {
        @JvmStatic
        fun returningModes(): List<Arguments> = DriverUnderTest.entries.flatMap { driver ->
            listOf(ResultSet.TYPE_FORWARD_ONLY, ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.TYPE_SCROLL_SENSITIVE)
                .map { type -> Arguments.of(driver, type) }
        }
    }
}
