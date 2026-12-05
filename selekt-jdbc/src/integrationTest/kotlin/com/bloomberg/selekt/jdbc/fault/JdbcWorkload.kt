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

package com.bloomberg.selekt.jdbc.fault

import com.bloomberg.selekt.jdbc.driver.SelektDataSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException

/** Uses the public JDBC facade; no replication hooks, engine mocks or Xerial connections participate. */
internal object JdbcWorkload {
    fun source(path: Path, journal: String, poolSize: Int = 4): SelektDataSource = SelektDataSource().apply {
        databasePath = path.toString()
        journalMode = journal
        maxPoolSize = poolSize
        busyTimeout = 100
        borrowWaitTimeoutMillis = 2_000L
    }

    fun connect(source: SelektDataSource): Connection = source.connection.also { connection ->
        try {
            configureDurability(connection)
        } catch (failure: Exception) {
            connection.close()
            throw failure
        }
    }

    fun initialize(source: SelektDataSource) {
        connect(source).use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE registers(id INTEGER PRIMARY KEY, value INTEGER NOT NULL)")
                it.executeUpdate("CREATE TABLE bank(id INTEGER PRIMARY KEY, balance INTEGER NOT NULL CHECK(balance>=0))")
                it.executeUpdate("CREATE TABLE ledger(id INTEGER PRIMARY KEY)")
                it.executeUpdate("CREATE TABLE payload(id INTEGER PRIMARY KEY, data BLOB NOT NULL)")
                it.executeUpdate("INSERT INTO registers VALUES(1, 0)")
                it.executeUpdate("INSERT INTO bank VALUES(0, 100), (1, 100)")
            }
        }
    }

    fun configureJournal(connection: Connection, journal: String) {
        // The data-source journalMode option selects a pool preset; configure SQLite itself explicitly.
        require(journal in JdbcJournal.values().map { it.name })
        connection.createStatement().use { it.execute("PRAGMA journal_mode=" + journal) }
        configureDurability(connection)
        verifySettings(connection, journal)
    }

    private fun configureDurability(connection: Connection) {
        connection.createStatement().use {
            it.execute("PRAGMA synchronous=FULL")
            it.execute("PRAGMA wal_autocheckpoint=0")
        }
    }

    fun verifySettings(connection: Connection, journal: String) {
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA journal_mode").use {
                check(it.next()) { "Missing journal mode" }
                val actual = it.getString(1)
                check(actual.equals(journal, ignoreCase = true)) { "Expected journal mode " + journal + ", got " + actual }
            }
            statement.executeQuery("PRAGMA synchronous").use {
                check(it.next() && it.getInt(1) == 2) { "Durability test requires synchronous=FULL" }
            }
        }
    }

    fun execute(source: SelektDataSource, command: JdbcCommand): List<Int> = connect(source).use { connection ->
        when (command.function) {
            JdbcFunction.READ -> query(connection, "SELECT value FROM registers WHERE id=1")
            JdbcFunction.BALANCES -> query(connection, "SELECT balance FROM bank ORDER BY id")
            JdbcFunction.CONTENTS -> query(connection, "SELECT id FROM ledger ORDER BY id")
            JdbcFunction.WRITE -> {
                update(connection, "UPDATE registers SET value=? WHERE id=1", command.value)
                emptyList()
            }
            JdbcFunction.CAS -> listOf(
                update(connection, "UPDATE registers SET value=? WHERE id=1 AND value=?", command.value, command.expected)
            )
            JdbcFunction.APPEND -> listOf(update(connection, "INSERT INTO ledger VALUES(?)", command.id))
            JdbcFunction.TRANSFER -> transaction(connection) { transfer(connection, command) }
            JdbcFunction.ROLLBACK -> {
                connection.autoCommit = false
                update(connection, "UPDATE registers SET value=? WHERE id=1", -command.id)
                update(connection, "UPDATE bank SET balance=balance+1 WHERE id=0")
                update(connection, "INSERT INTO ledger VALUES(?)", command.id)
                connection.rollback()
                emptyList()
            }
        }
    }

    private fun transaction(connection: Connection, action: () -> List<Int>): List<Int> {
        connection.autoCommit = false
        return try {
            val result = action()
            connection.commit()
            result
        } catch (failure: SQLException) {
            // A BUSY result is definite only after the unfinished transaction has been successfully rolled back.
            try {
                connection.rollback()
            } catch (cleanup: SQLException) {
                cleanup.addSuppressed(failure)
                throw IllegalStateException("Could not establish transaction rollback", cleanup)
            }
            throw failure
        }
    }

    private fun transfer(connection: Connection, command: JdbcCommand): List<Int> {
        // Acquire the writer before reading so a deferred read-to-write upgrade cannot invalidate the model.
        update(connection, "UPDATE bank SET balance=balance WHERE id=?", command.expected)
        val balance = query(connection, "SELECT balance FROM bank WHERE id=" + command.expected).single()
        return if (balance < command.value) {
            listOf(0)
        } else {
            update(connection, "UPDATE bank SET balance=balance-? WHERE id=?", command.value, command.expected)
            update(connection, "UPDATE bank SET balance=balance+? WHERE id=?", command.value, 1 - command.expected)
            update(connection, "INSERT INTO ledger VALUES(?)", command.id)
            listOf(1)
        }
    }

    fun update(connection: Connection, sql: String, vararg values: Int): Int = connection.prepareStatement(sql).use {
        values.forEachIndexed { index, value -> it.setInt(index + 1, value) }
        it.executeUpdate()
    }

    fun query(connection: Connection, sql: String): List<Int> = connection.createStatement().use {
        it.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getInt(1)) } }
    }

    fun verifyRecovery(source: SelektDataSource): String = connect(source).use { connection ->
        check(query(connection, "SELECT count(*) FROM payload") == listOf(0)) { "Uncommitted payload survived" }
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA integrity_check").use { rows ->
                check(rows.next())
                rows.getString(1).also { check(it == "ok" && !rows.next()) { "Integrity check failed: " + it } }
            }
        }
    }
}
