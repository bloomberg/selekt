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

package com.bloomberg.selekt.jdbc.driver;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;
import org.openjdk.jmh.runner.options.VerboseMode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Allocation assertions run in fresh JMH forks without the unit test JVM's profiles or coverage agent. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class JdbcTypedObjectAllocationBenchmark {
    @Param({"1003", "1005"})
    public int cursorType;

    private Connection connection;
    private Statement statement;
    private ResultSet rows;

    @Setup
    public void setUp() throws SQLException {
        connection = new SelektDriver().connect("jdbc:sqlite::memory:", new Properties());
        statement = connection.createStatement(cursorType, ResultSet.CONCUR_READ_ONLY);
        rows = statement.executeQuery("SELECT 1024, 1024.75");
        if (!rows.next()) {
            throw new SQLException("Missing allocation test row");
        }
    }

    @TearDown
    public void tearDown() throws SQLException {
        try (Connection ownedConnection = connection; Statement ownedStatement = statement; ResultSet ownedRows = rows) {
            // Close all resources even if another close fails.
        }
    }

    @Benchmark
    public Object integerToPrimitiveInt() throws SQLException {
        return rows.getObject(1, int.class);
    }

    @Benchmark
    public Object integerToPrimitiveLong() throws SQLException {
        return rows.getObject(1, long.class);
    }

    @Benchmark
    public Object realToPrimitiveInt() throws SQLException {
        return rows.getObject(2, int.class);
    }

    public static void main(String[] args) throws Exception {
        final String method = args.length > 3 && "LONG".equals(args[3]) ? "integerToPrimitiveLong"
            : "1024".equals(args[0]) ? "integerToPrimitiveInt" : "realToPrimitiveInt";
        final OptionsBuilder options = new OptionsBuilder();
        options.include(Pattern.quote(JdbcTypedObjectAllocationBenchmark.class.getName() + "." + method))
            .param("cursorType", args[1])
            .forks(1)
            .warmupIterations(3).warmupTime(TimeValue.seconds(1))
            .measurementIterations(3).measurementTime(TimeValue.milliseconds(300))
            .addProfiler(GCProfiler.class)
            .verbosity(VerboseMode.SILENT)
            .jvmArgs("-Xms64m", "-Xmx64m", "-XX:-DoEscapeAnalysis")
            .shouldFailOnError(true);
        if (Runtime.version().feature() >= 25) {
            options.jvmArgsAppend("--enable-native-access=ALL-UNNAMED");
        }
        final RunResult result = new Runner(options.build()).runSingle();
        final double allocated = result.getSecondaryResults().get("gc.alloc.rate.norm").getScore();
        final long expected = Long.parseLong(args[2]);
        // The profiler samples all JVM threads; permit amortized sampling noise, well below one numeric box.
        if (!Double.isFinite(allocated) || allocated > expected + 1.0) {
            throw new AssertionError(method + " allocation: " + allocated + " bytes/read; expected at most "
                + expected + " for " + args[0] + " with cursor type " + args[1]);
        }
        System.out.println(args[0] + ": " + allocated + " bytes/read");
    }
}
