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

package com.bloomberg.selekt.jdbc.benchmarks;

import com.bloomberg.selekt.jdbc.driver.SelektDataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/** Measures complete metadata calls, including result consumption and cursor release. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
@State(Scope.Thread)
public class JdbcDatabaseMetadataBenchmark {
    private static final String[] TABLE_TYPES = {"TABLE", "VIEW"};

    @Param({"8", "64"})
    public int columnCount;

    private SelektDataSource source;
    private Connection connection;
    private DatabaseMetaData metadata;

    @Setup
    public void setUp() throws SQLException {
        source = new SelektDataSource();
        source.setDatabasePath(":memory:");
        connection = source.getConnection();
        metadata = connection.getMetaData();
        final StringBuilder columns = new StringBuilder("c0 INTEGER PRIMARY KEY");
        for (int column = 1; column < columnCount; ++column) {
            columns.append(",c").append(column).append(column % 2 == 0 ? " DECIMAL(12,2)" : " VARCHAR(20)");
        }
        try (Statement statement = connection.createStatement()) {
            for (int table = 0; table < 16; ++table) {
                statement.executeUpdate("CREATE TABLE table_" + table + "(" + columns + ")");
            }
            statement.executeUpdate("CREATE INDEX plain_index ON table_0(c1,c2 DESC)");
            statement.executeUpdate("CREATE UNIQUE INDEX unique_index ON table_0(c3,c4)");
            statement.executeUpdate("CREATE VIEW table_view AS SELECT * FROM table_0");
        }
    }

    @TearDown
    public void tearDown() throws SQLException {
        try {
            if (connection != null) {
                connection.close();
            }
        } finally {
            if (source != null) {
                source.close();
            }
        }
    }

    @Benchmark
    public void tables(final Blackhole blackhole) throws SQLException {
        try (ResultSet rows = metadata.getTables(null, null, "table%", TABLE_TYPES)) {
            while (rows.next()) {
                blackhole.consume(rows.getString("TABLE_NAME"));
                blackhole.consume(rows.getString("TABLE_TYPE"));
            }
        }
    }

    @Benchmark
    public void columns(final Blackhole blackhole) throws SQLException {
        try (ResultSet rows = metadata.getColumns(null, null, "table\\_0", null)) {
            while (rows.next()) {
                blackhole.consume(rows.getString("COLUMN_NAME"));
                blackhole.consume(rows.getString("TYPE_NAME"));
                blackhole.consume(rows.getInt("COLUMN_SIZE"));
                blackhole.consume(rows.getInt("ORDINAL_POSITION"));
            }
        }
    }

    @Benchmark
    public void indexes(final Blackhole blackhole) throws SQLException {
        try (ResultSet rows = metadata.getIndexInfo(null, null, "table_0", false, false)) {
            while (rows.next()) {
                blackhole.consume(rows.getString("INDEX_NAME"));
                blackhole.consume(rows.getString("COLUMN_NAME"));
                blackhole.consume(rows.getInt("ORDINAL_POSITION"));
            }
        }
    }
}
