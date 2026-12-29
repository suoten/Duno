# PostgreSQL table-digest performance benchmark

Duno's table digest is intentionally streamed through a JDBC cursor. The benchmark below is opt-in because generating one million rows and collecting execution plans should not slow or destabilize the regular CI suite.

## Safety and prerequisites

- Use a disposable PostgreSQL database. The test creates and drops `public.duno_digest_perf_probe`.
- Use an account allowed to create/drop tables and read the probe table.
- Do not point this test at a production database.
- The test measures 100,000 and 1,000,000 rows at JDBC fetch sizes 1,000, 5,000, and 10,000.
- It prints elapsed time, a before/after used-heap delta, the resulting SHA-256, and PostgreSQL `EXPLAIN (ANALYZE, BUFFERS)` output.

## Run

From the repository root:

```bash
DUNO_RUN_DIGEST_PERFORMANCE_TESTS=true \
DUNO_DIGEST_BENCHMARK_JDBC_URL='jdbc:postgresql://localhost:5432/duno_digest_benchmark' \
DUNO_DIGEST_BENCHMARK_USERNAME=duno_benchmark \
DUNO_DIGEST_BENCHMARK_PASSWORD='[disposable-database-password]' \
mvn -pl duno-server -am -Dtest=PostgresTableDigestPerformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

The benchmark is skipped unless `DUNO_RUN_DIGEST_PERFORMANCE_TESTS=true`. The database URL and username are required; the password defaults to an empty string.

## Interpreting results

- Compare elapsed time across fetch sizes for the same row count. A larger fetch size is not automatically better; it trades round trips against client-side buffering.
- Compare the 100k and 1m runs to understand scale behavior. Repeat runs on the same PostgreSQL/JVM host before drawing conclusions.
- The reported `heapDeltaBytes` is only the difference in used heap before and after a run. It is **not** peak memory usage and can be affected by garbage collection; do not treat it as a precise memory ceiling.
- Inspect the plan for an index scan on the primary key versus a sequential scan plus sort. The benchmark intentionally reports the actual plan and buffer activity rather than asserting a planner choice that may vary with PostgreSQL version, cache state, and table statistics.
- Each digest run uses a separate read-only transaction and the same production digest implementation, including session normalization and query timeout. The benchmark does not run as part of ordinary CI.

The benchmark currently provides measurements, not a hard performance pass/fail threshold. Establish thresholds only after collecting repeatable baselines on representative hardware and data distributions.
