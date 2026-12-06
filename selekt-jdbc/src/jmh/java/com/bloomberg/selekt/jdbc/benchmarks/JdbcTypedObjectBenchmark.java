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

package com.bloomberg.selekt.jdbc.benchmarks;

import com.bloomberg.selekt.jdbc.driver.SelektDriver;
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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** Measures conversion latency and, with {@code -prof gc}, allocation per getter without query setup. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class JdbcTypedObjectBenchmark {
    @Param({"FORWARD_ONLY", "SCROLLABLE"})
    public String cursorType;

    private Connection connection;
    private Statement statement;
    private ResultSet rows;

    @Setup
    public void setUp() throws SQLException {
        connection = new SelektDriver().connect("jdbc:sqlite::memory:", new Properties());
        final int resultSetType = "SCROLLABLE".equals(cursorType)
            ? ResultSet.TYPE_SCROLL_SENSITIVE : ResultSet.TYPE_FORWARD_ONLY;
        statement = connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY);
        // Values outside the wrapper caches make intermediate boxing visible to the allocation profiler.
        rows = statement.executeQuery("SELECT 1024, 1024.75, '1024'");
        if (!rows.next()) {
            throw new SQLException("Missing benchmark row");
        }
    }

    @TearDown
    public void tearDown() throws SQLException {
        try (Connection ownedConnection = connection; Statement ownedStatement = statement; ResultSet ownedRows = rows) {
            // Close in reverse ownership order, including when another close fails.
        }
    }

    @Benchmark
    public int directInt() throws SQLException {
        return rows.getInt(1);
    }

    @Benchmark
    public Object untypedInteger() throws SQLException {
        return rows.getObject(1);
    }

    @Benchmark
    public Object integerToPrimitiveInt() throws SQLException {
        return rows.getObject(1, int.class);
    }

    @Benchmark
    public Object realToPrimitiveInt() throws SQLException {
        return rows.getObject(2, int.class);
    }

    @Benchmark
    public Object integerToBoxedInt() throws SQLException {
        return rows.getObject(1, Integer.class);
    }

    @Benchmark
    public Object realToBoxedInt() throws SQLException {
        return rows.getObject(2, Integer.class);
    }

    @Benchmark
    public Object textToBoxedInt() throws SQLException {
        return rows.getObject(3, Integer.class);
    }
}
