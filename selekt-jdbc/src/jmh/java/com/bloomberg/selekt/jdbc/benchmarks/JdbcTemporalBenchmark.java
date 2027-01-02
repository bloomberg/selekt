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
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Properties;
import java.util.TimeZone;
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

/** Measures temporal conversion separately from query execution; use {@code -prof gc} for bytes per operation. */
@BenchmarkMode({Mode.AverageTime, Mode.Throughput})
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class JdbcTemporalBenchmark {
    @Param({"FORWARD_ONLY", "SCROLLABLE"})
    public String cursorType;

    private Connection connection;
    private Statement statement;
    private PreparedStatement binding;
    private ResultSet rows;
    private Calendar calendar;
    private Timestamp timestamp;
    private Date date;
    private Time time;

    @Setup
    public void setUp() throws SQLException {
        connection = new SelektDriver().connect("jdbc:sqlite::memory:", new Properties());
        final int resultSetType = "SCROLLABLE".equals(cursorType)
            ? ResultSet.TYPE_SCROLL_SENSITIVE : ResultSet.TYPE_FORWARD_ONLY;
        statement = connection.createStatement(resultSetType, ResultSet.CONCUR_READ_ONLY);
        rows = statement.executeQuery("SELECT '2024-03-05 06:07:08.123456789', "
            + "'2024-03-05T06:07:08.123456789', 1709618828123, '2024-03-05', '06:07:08'");
        if (!rows.next()) {
            throw new SQLException("Missing benchmark row");
        }
        calendar = new GregorianCalendar(TimeZone.getTimeZone("America/New_York"));
        timestamp = Timestamp.valueOf("2024-03-05 06:07:08.123456789");
        date = Date.valueOf("2024-03-05");
        time = Time.valueOf("06:07:08");
        binding = connection.prepareStatement("SELECT ?");
    }

    @TearDown
    public void tearDown() throws SQLException {
        try (Connection ownedConnection = connection; Statement ownedStatement = statement;
             PreparedStatement ownedBinding = binding; ResultSet ownedRows = rows) {
            // Close in reverse ownership order, including when another close fails.
        }
    }

    @Benchmark
    public Timestamp sqlTimestamp() throws SQLException {
        return rows.getTimestamp(1);
    }

    @Benchmark
    public Timestamp isoTimestamp() throws SQLException {
        return rows.getTimestamp(2);
    }

    @Benchmark
    public Timestamp epochTimestamp() throws SQLException {
        return rows.getTimestamp(3);
    }

    @Benchmark
    public Timestamp calendarTimestamp() throws SQLException {
        return rows.getTimestamp(1, calendar);
    }

    @Benchmark
    public Date sqlDate() throws SQLException {
        return rows.getDate(4);
    }

    @Benchmark
    public Date calendarDate() throws SQLException {
        return rows.getDate(4, calendar);
    }

    @Benchmark
    public Time sqlTime() throws SQLException {
        return rows.getTime(5);
    }

    @Benchmark
    public Time calendarTime() throws SQLException {
        return rows.getTime(5, calendar);
    }

    @Benchmark
    public PreparedStatement bindTimestamp() throws SQLException {
        binding.setTimestamp(1, timestamp);
        return binding;
    }

    @Benchmark
    public PreparedStatement bindCalendarDate() throws SQLException {
        binding.setDate(1, date, calendar);
        return binding;
    }

    @Benchmark
    public PreparedStatement bindCalendarTime() throws SQLException {
        binding.setTime(1, time, calendar);
        return binding;
    }

    @Benchmark
    public PreparedStatement bindCalendarTimestamp() throws SQLException {
        binding.setTimestamp(1, timestamp, calendar);
        return binding;
    }
}
