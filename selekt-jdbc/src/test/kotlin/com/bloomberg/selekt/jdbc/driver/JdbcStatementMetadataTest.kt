/*
 * Copyright 2027 Bloomberg Finance L.P.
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

package com.bloomberg.selekt.jdbc.driver

import java.nio.file.Path
import java.sql.ResultSet
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class JdbcStatementMetadataTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun emptyMetadataDoesNotSuppressMaterializedWrites() {
        assertNotNull(SelektDriver().connect("jdbc:sqlite:${directory.resolve("write.db")}", Properties())).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE items(value INTEGER)")
                statement.executeUpdate("INSERT INTO items VALUES(1)")
            }
            connection.createStatement(ResultSet.TYPE_SCROLL_SENSITIVE, ResultSet.CONCUR_READ_ONLY).use { statement ->
                statement.executeQuery("UPDATE items SET value=2").use { result ->
                    assertFalse(result.next())
                    assertEquals(0, result.metaData.columnCount)
                }
            }
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT value FROM items").use { result ->
                    assertTrue(result.next())
                    assertEquals(2, result.getInt(1))
                }
            }
        }
    }
}
