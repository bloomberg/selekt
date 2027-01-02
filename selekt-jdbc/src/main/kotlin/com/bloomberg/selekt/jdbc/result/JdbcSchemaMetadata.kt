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
    private companion object {
        const val NOT_NULL_COLUMN = 3
        const val PRIMARY_KEY_COLUMN = 4
    }

    private data class Column(val name: String, val type: String, val notNull: Boolean, val primaryKey: Int)

    private val databases = mutableMapOf<String, MutableMap<String, Map<String, JdbcColumnAttributes>>>()
    private var lastColumn: ColumnMetadata? = null
    private var lastAttributes: JdbcColumnAttributes? = null

    fun column(metadata: ColumnMetadata?): JdbcColumnAttributes? {
        val table = metadata?.tableName ?: return null
        if (metadata !== lastColumn) {
            val database = metadata.databaseName ?: "main"
            val tables = databases.getOrPut(database) { mutableMapOf() }
            val attributes = tables.getOrPut(table) { readTable(database, table) }
            lastAttributes = attributes[metadata.originName]
            lastColumn = metadata
        }
        return lastAttributes
    }

    private fun readTable(database: String, table: String): Map<String, JdbcColumnAttributes> {
        val columns = readColumns(database, table)
        val key = columns.singleOrNull { it.primaryKey > 0 }?.takeIf {
            it.type.equals("INTEGER", ignoreCase = true)
        }
        // Rowid aliases have no separate primary-key index, including explicit AUTOINCREMENT columns.
        val autoIncrement = key?.takeUnless { hasPrimaryKeyIndex(database, table) }?.name
        return columns.associate {
            it.name to JdbcColumnAttributes(
                // Origin constraints cannot prove result nullability: joins, views and compound
                // queries can introduce NULL even for a NOT NULL column or an integer rowid key.
                if (it.notNull || it.name == autoIncrement) {
                    ResultSetMetaData.columnNullableUnknown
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
                            rows.getString(1),
                            rows.getString(2),
                            rows.getBoolean(NOT_NULL_COLUMN),
                            rows.getInt(PRIMARY_KEY_COLUMN)
                        )
                    )
                }
            }
        }
        return columns
    }

    private fun hasPrimaryKeyIndex(database: String, table: String): Boolean = connection.prepareStatement(
        "SELECT 1 FROM pragma_index_list(?, ?) WHERE origin = 'pk' LIMIT 1"
    ).use { statement ->
        statement.setString(1, table)
        statement.setString(2, database)
        statement.executeQuery().use { rows -> rows.next() }
    }
}
