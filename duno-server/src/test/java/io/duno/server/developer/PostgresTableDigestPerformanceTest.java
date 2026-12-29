package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Opt-in PostgreSQL benchmark. Point it at a disposable PostgreSQL database and
 * set DUNO_RUN_DIGEST_PERFORMANCE_TESTS=true to execute the 100k/1m row matrix.
 */
class PostgresTableDigestPerformanceTest {
    private static final String TABLE = "duno_digest_perf_probe";

    @Test
    void benchmarksLargeTableDigestAcrossFetchSizes() throws Exception {
        assumeTrue("true".equalsIgnoreCase(System.getenv("DUNO_RUN_DIGEST_PERFORMANCE_TESTS")),
                "Set DUNO_RUN_DIGEST_PERFORMANCE_TESTS=true to run the opt-in benchmark");
        String url = required("DUNO_DIGEST_BENCHMARK_JDBC_URL");
        String username = required("DUNO_DIGEST_BENCHMARK_USERNAME");
        String password = System.getenv().getOrDefault("DUNO_DIGEST_BENCHMARK_PASSWORD", "");
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        try (Connection setup = DriverManager.getConnection(url, properties);
             Statement statement = setup.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS public." + TABLE);
            statement.execute("CREATE TABLE public." + TABLE
                    + " (id BIGINT PRIMARY KEY, payload TEXT NOT NULL, category INTEGER NOT NULL)");
            try {
                for (int rows : new int[]{100_000, 1_000_000}) {
                    statement.execute("TRUNCATE TABLE public." + TABLE);
                    statement.execute("INSERT INTO public." + TABLE
                            + " (id, payload, category) SELECT n, md5(n::text), (n % 97)::integer"
                            + " FROM generate_series(1, " + rows + ") AS n");
                    statement.execute("ANALYZE public." + TABLE);
                    explain(statement, rows);
                    for (int fetchSize : new int[]{1_000, 5_000, 10_000}) {
                        PostgresTableDigestService service = new PostgresTableDigestService();
                        var field = PostgresTableDigestService.class.getDeclaredField("fetchSize");
                        field.setAccessible(true);
                        field.setInt(service, fetchSize);
                        long heapBefore = usedHeap();
                        long started = System.nanoTime();
                        PostgresTableDigestService.TableDigest digest;
                        try (Connection read = DriverManager.getConnection(url, properties)) {
                            read.setAutoCommit(false);
                            read.setReadOnly(true);
                            service.normalizeSession(read);
                            digest = service.digest(read, TABLE);
                            read.rollback();
                        }
                        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
                        long heapDelta = usedHeap() - heapBefore;
                        System.out.printf(
                                "digest rows=%d fetchSize=%d elapsedMs=%d heapDeltaBytes=%d sha256=%s%n",
                                rows, fetchSize, elapsedMillis, heapDelta, digest.sha256());
                    }
                }
            } finally {
                statement.execute("DROP TABLE IF EXISTS public." + TABLE);
            }
        }
    }

    private static void explain(Statement statement, int rows) throws Exception {
        try (var result = statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)"
                + " SELECT to_jsonb(t)::text FROM public." + TABLE + " t ORDER BY t.id")) {
            System.out.println("EXPLAIN rows=" + rows);
            while (result.next()) System.out.println(result.getString(1));
        }
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
        return value;
    }
}
