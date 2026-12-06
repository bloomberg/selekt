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
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class JdbcPropertyWarningBenchmark {
    @Param({"EMPTY", "KNOWN", "INHERITED", "UNKNOWN"})
    public String propertyKind;

    private final SelektDriver driver = new SelektDriver();
    private SelektDataSource dataSource;
    private Connection anchor;
    private final String url = "jdbc:sqlite::memory:";
    private Properties properties;

    @Setup
    public void setUp() throws SQLException {
        final Properties known = new Properties();
        known.setProperty("busyTimeout", "100");
        known.setProperty("mmapSizeBytes", "0");
        switch (propertyKind) {
            case "UNKNOWN":
                properties = new Properties();
                for (final String name : new String[] {
                    "journal_mode", "busy_timeout", "foreign_keys", "open_mode", "synchronous", "unknownOption"
                }) {
                    properties.setProperty(name, "private-value");
                }
                break;
            case "KNOWN":
                properties = known;
                break;
            case "INHERITED":
                properties = new Properties(known);
                break;
            default:
                properties = new Properties();
                break;
        }
        // Retain the physical in-memory database while measuring logical connection creation.
        anchor = driver.connect(url, properties);
        int warningCount = 0;
        for (SQLWarning warning = anchor.getWarnings(); warning != null; warning = warning.getNextWarning()) {
            warningCount++;
        }
        if (warningCount != (propertyKind.equals("UNKNOWN") ? 6 : 0)) {
            throw new IllegalStateException("Unexpected connection property warning count: " + warningCount);
        }
        dataSource = new SelektDataSource();
        dataSource.setDatabasePath(":memory:");
        try (Connection connection = dataSource.getConnection()) {
            if (connection.getWarnings() != null) {
                throw new IllegalStateException("DataSource defaults must not warn");
            }
        }
    }

    @Benchmark
    public boolean driverConnection() throws SQLException {
        try (Connection connection = driver.connect(url, properties)) {
            return connection.getWarnings() == null;
        }
    }

    @Benchmark
    public boolean dataSourceConnection() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return connection.getWarnings() == null;
        }
    }

    @TearDown
    public void tearDown() throws SQLException {
        try {
            if (dataSource != null) {
                dataSource.close();
            }
        } finally {
            if (anchor != null) {
                anchor.close();
            }
        }
    }
}
