package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Assumptions;

/**
 * Cross-JVM PostgreSQL session-lock and filesystem crash integration test.
 * The child JVM uses the production file stager and the same advisory-lock key as the deletion service.
 */
class BackupQuarantineDeletionProcessCrashIntegrationTest {
    @TempDir
    Path root;

    @Test
    void secondJvmCanTakeOverAfterHolderJvmIsHardKilledAndStagedFileRemainsRecoverable() throws Exception {
        String jdbcUrl = System.getenv("DUNO_TEST_POSTGRES_URL");
        String username = System.getenv("DUNO_TEST_POSTGRES_USER");
        String password = System.getenv("DUNO_TEST_POSTGRES_PASSWORD");
        Assumptions.assumeTrue(jdbcUrl != null && !jdbcUrl.isBlank()
                && username != null && password != null,
                "PostgreSQL integration environment is not configured");

        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password);
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
        }

        Files.createDirectories(root.resolve(".duno-quarantine"));
        String content = "survives deletion worker process crash";
        Path source = Files.writeString(root.resolve(".duno-quarantine/crash.dump"), content);
        Path ready = root.resolve("holder.ready");
        long executionId = Math.floorMod(UUID.randomUUID().getMostSignificantBits(), Integer.MAX_VALUE) + 1L;
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java");
        Process holder = new ProcessBuilder(javaExecutable.toString(), "-cp", classpath,
                BackupQuarantineFileStagerCrashWorker.class.getName(),
                "postgres-holder", root.toString(), source.toString(), Long.toString(executionId),
                jdbcUrl, username, password, ready.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            awaitFile(ready, holder, Duration.ofSeconds(15));
            long backendPid = Long.parseLong(Files.readString(ready).strip());
            Path staged = root.resolve(".duno-quarantine-pending").resolve(executionId + ".pending");
            assertFalse(Files.exists(source), "production staging operation must have completed before crash");
            assertEquals(content, Files.readString(staged));
            assertFalse(probe(javaExecutable, classpath, jdbcUrl, username, password, executionId, root.resolve("probe-live")),
                    "a second JVM must not acquire the lock while the deletion worker is alive");

            holder.destroyForcibly();
            assertTrue(holder.waitFor(10, TimeUnit.SECONDS), "hard-killed holder JVM must exit");
            // A hard-killed client can leave a backend visible until PostgreSQL observes the
            // broken TCP session. Explicitly terminate that backend, as the CI shell crash
            // harness does, so the test covers deterministic server-side session cleanup.
            try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password);
                 var statement = connection.prepareStatement("SELECT pg_terminate_backend(?::integer)")) {
                statement.setInt(1, Math.toIntExact(backendPid));
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next(), "backend termination probe must return a result");
                }
            }

            boolean recoveredLock = false;
            for (int attempt = 0; attempt < 30; attempt++) {
                if (probe(javaExecutable, classpath, jdbcUrl, username, password, executionId,
                        root.resolve("probe-after-crash-" + attempt))) {
                    recoveredLock = true;
                    break;
                }
                Thread.sleep(200);
            }
            assertTrue(recoveredLock, "PostgreSQL must release the session advisory lock after JVM death");

            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            long sizeBytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            assertEquals("STAGED",
                    BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(
                            Files.exists(source), Files.exists(staged)),
                    "the production recovery classifier must locate the file in the deterministic staging area");
            String observedSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(staged)));
            var fileEvidence = BackupQuarantineDeletionExecutionService.classifyRecoveryEvidence(
                    sha256, sizeBytes, observedSha256, Files.size(staged));
            var recoveryEvidence = BackupQuarantineDeletionExecutionService.classifyStagedEvidence(fileEvidence);
            assertEquals("STAGED_MATCH", recoveryEvidence.assessment(),
                    "the production recovery classifier must require both digest and size to match");
            assertEquals(sha256, recoveryEvidence.observedSha256());
            assertEquals(sizeBytes, recoveryEvidence.observedSizeBytes());

            Path restored = new BackupQuarantineFileStager(root).restore(executionId,
                    ".duno-quarantine/crash.dump", sha256, sizeBytes);
            assertEquals(source, restored);
            assertEquals(content, Files.readString(source));
            assertFalse(Files.exists(staged), "recovery must consume the staged file only after digest verification");
        } finally {
            if (holder.isAlive()) {
                holder.destroyForcibly();
                holder.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static boolean probe(Path java, String classpath, String jdbcUrl, String username,
            String password, long executionId, Path resultFile) throws Exception {
        Files.deleteIfExists(resultFile);
        Process probe = new ProcessBuilder(java.toString(), "-cp", classpath,
                BackupQuarantineFileStagerCrashWorker.class.getName(),
                "postgres-probe", jdbcUrl, username, password, Long.toString(executionId), resultFile.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(probe.waitFor(10, TimeUnit.SECONDS), "lock probe JVM must exit promptly");
        assertEquals(0, probe.exitValue(), "lock probe JVM must complete successfully");
        return Boolean.parseBoolean(Files.readString(resultFile));
    }

    private static void awaitFile(Path ready, Process process, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(ready) && Files.size(ready) > 0) return;
            if (!process.isAlive()) {
                fail("holder JVM exited before acquiring the lock and staging the file");
            }
            Thread.sleep(50);
        }
        fail("timed out waiting for the child JVM to stage the file and publish its lock marker");
    }
}
