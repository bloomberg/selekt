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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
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

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
@State(Scope.Thread)
public class JdbcResultMetadataBenchmark {
    @Param({"8", "64"})
    public int columnCount;

    private SelektDataSource source;
    private Connection connection;
    private PreparedStatement query;
    private Statement warmStatement;
    private ResultSet warmRows;
    private ResultSetMetaData warmMetadata;

    @Setup
    public void setUp() throws SQLException {
        source = new SelektDataSource();
        source.setDatabasePath(":memory:");
        connection = source.getConnection();
        final StringBuilder columns = new StringBuilder("c0 INTEGER PRIMARY KEY");
        for (int column = 1; column < columnCount; ++column) {
            columns.append(",c").append(column).append(column % 2 == 0 ? " DECIMAL(1024,128)" : " VARCHAR(1024) NOT NULL");
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE items(" + columns + ")");
        }
        query = connection.prepareStatement("SELECT * FROM items");
        warmStatement = connection.createStatement();
        warmRows = warmStatement.executeQuery("SELECT * FROM items");
        warmMetadata = warmRows.getMetaData();
        for (int column = 1; column <= columnCount; ++column) {
            warmMetadata.isNullable(column);
            warmMetadata.isAutoIncrement(column);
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
    public void labels(final Blackhole blackhole) throws SQLException {
        try (ResultSet rows = query.executeQuery()) {
            final ResultSetMetaData metadata = rows.getMetaData();
            for (int column = 1; column <= columnCount; ++column) {
                blackhole.consume(metadata.getColumnLabel(column));
            }
        }
    }

    @Benchmark
    public void declarations(final Blackhole blackhole) throws SQLException {
        for (int column = 1; column <= columnCount; ++column) {
            blackhole.consume(warmMetadata.getPrecision(column));
            blackhole.consume(warmMetadata.getScale(column));
        }
    }

    @Benchmark
    public void schemaCold(final Blackhole blackhole) throws SQLException {
        try (ResultSet rows = query.executeQuery()) {
            final ResultSetMetaData metadata = rows.getMetaData();
            consumeAttributes(metadata, blackhole);
        }
    }

    @Benchmark
    public void schemaWarm(final Blackhole blackhole) throws SQLException {
        consumeAttributes(warmMetadata, blackhole);
    }

    private void consumeAttributes(final ResultSetMetaData metadata, final Blackhole blackhole) throws SQLException {
        for (int column = 1; column <= columnCount; ++column) {
            blackhole.consume(metadata.isNullable(column));
            blackhole.consume(metadata.isAutoIncrement(column));
        }
    }
}
