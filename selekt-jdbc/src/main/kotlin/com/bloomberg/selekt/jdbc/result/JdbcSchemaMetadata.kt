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

package com.bloomberg.selekt.jdbc.result

import com.bloomberg.selekt.ColumnMetadata
import java.sql.Connection
import java.sql.ResultSetMetaData

internal data class JdbcColumnAttributes(val nullable: Int, val autoIncrement: Boolean)

/** Lazily snapshots origin-table attributes for one result set. */
internal class JdbcSchemaMetadata(private val connection: Connection) {
    private data class Column(val name: String, val type: String, val notNull: Boolean, val primaryKey: Int)

    private val tables = mutableMapOf<Pair<String, String>, Map<String, JdbcColumnAttributes>>()

    fun column(metadata: ColumnMetadata?): JdbcColumnAttributes? {
        val table = metadata?.tableName ?: return null
        val database = metadata.databaseName ?: "main"
        val attributes = tables.getOrPut(database to table) { readTable(database, table) }
        return attributes[metadata.originName]
    }

    private fun readTable(database: String, table: String): Map<String, JdbcColumnAttributes> {
        val columns = readColumns(database, table)
        val key = columns.filter { it.primaryKey > 0 }.singleOrNull()?.takeIf {
            it.type.equals("INTEGER", ignoreCase = true)
        }
        // Rowid aliases have no separate primary-key index, including explicit AUTOINCREMENT columns.
        val autoIncrement = key?.takeUnless { hasPrimaryKeyIndex(database, table) }?.name
        return columns.associate {
            it.name to JdbcColumnAttributes(
                if (it.notNull || it.name == autoIncrement) {
                    ResultSetMetaData.columnNoNulls
                } else {
                    ResultSetMetaData.columnNullable
                },
                it.name == autoIncrement
            )
        }
    }

    private fun readColumns(database: String, table: String): List<Column> {
        val columns = mutableListOf<Column>()
        connection.prepareStatement("SELECT name, type, \"notnull\", pk FROM pragma_table_xinfo(?, ?)").use { statement ->
            statement.setString(1, table)
            statement.setString(2, database)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    columns.add(
                        Column(
                            rows.getString("name"), rows.getString("type"), rows.getBoolean("notnull"), rows.getInt("pk")
                        )
                    )
                }
            }
        }
        return columns
    }

    private fun hasPrimaryKeyIndex(database: String, table: String): Boolean = connection.prepareStatement(
        "SELECT count(*) FROM pragma_index_list(?, ?) WHERE origin = 'pk'"
    ).use { statement ->
        statement.setString(1, table)
        statement.setString(2, database)
        statement.executeQuery().use { rows -> rows.next() && rows.getInt(1) > 0 }
    }
}
