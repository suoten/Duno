package io.duno.server.developer;

import io.duno.server.DunoApplication;
import io.duno.server.identity.PermissionAuthorizationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.time.Duration;

import static org.mockito.Mockito.mock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Boots two complete, isolated Duno Spring Boot application instances against the same
 * PostgreSQL database already migrated by CI. Each instance binds an ephemeral HTTP port;
 * both health endpoints and all application, security, JDBC, transaction and scheduler wiring are exercised.
 */
class BackupQuarantineDeletionSpringContextIntegrationTest {
    @TempDir
    Path storageRoot;

    @Test
    void twoCompleteBootInstancesCanRunProductionReconciliationConcurrently() throws Exception {
        String url = System.getenv("DUNO_TEST_POSTGRES_URL");
        String user = System.getenv("DUNO_TEST_POSTGRES_USER");
        String password = System.getenv("DUNO_TEST_POSTGRES_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank()
                        && user != null && password != null,
                "Migrated PostgreSQL integration database is configured in CI");

        Files.createDirectories(storageRoot.resolve(".duno-quarantine-pending"));
        Files.createDirectories(storageRoot.resolve(".duno-quarantine"));

        try (ConfigurableApplicationContext first = boot(url, user, password, "instance-a");
             ConfigurableApplicationContext second = boot(url, user, password, "instance-b")) {
            BackupQuarantineDeletionExecutionService firstService =
                    first.getBean(BackupQuarantineDeletionExecutionService.class);
            BackupQuarantineDeletionExecutionService secondService =
                    second.getBean(BackupQuarantineDeletionExecutionService.class);
            assertNotSame(first, second);
            int firstPort = ((ServletWebServerApplicationContext) first).getWebServer().getPort();
            int secondPort = ((ServletWebServerApplicationContext) second).getWebServer().getPort();
            assertTrue(firstPort > 0);
            assertTrue(secondPort > 0);
            assertNotEquals(firstPort, secondPort);
            assertHealthyHttpEndpoint(firstPort);
            assertHealthyHttpEndpoint(secondPort);
            assertInterruptedAuditUniqueness(first.getBean(JdbcTemplate.class));
            assertNotSame(first.getBean(BackupQuarantineDeletionExecutionService.class),
                    second.getBean(BackupQuarantineDeletionExecutionService.class));
            assertNotSame(first.getBean(BackupQuarantineDeletionReconciliationScheduler.class),
                    second.getBean(BackupQuarantineDeletionReconciliationScheduler.class));

            // Exercise the production status aggregation against the migrated PostgreSQL schema,
            // not just a mocked RowMapper/SQL-string assertion.
            BackupQuarantineDeletionExecutionService statusProbe =
                    new BackupQuarantineDeletionExecutionService(first.getBean(JdbcTemplate.class),
                            mock(PermissionAuthorizationService.class), storageRoot.toString(),
                            Duration.ofHours(24), Duration.ofHours(2),
                            first.getBean(PlatformTransactionManager.class));
            var status = statusProbe.reconciliationStatus();
            assertEquals(0, status.pendingExecutions());
            assertEquals(0, status.staleHeartbeatCandidates());
            assertNull(status.oldestPendingHeartbeat());
            assertEquals(0, status.awaitingManualReview());
            assertEquals(0, status.stagedMatch());
            assertEquals(0, status.stagedMismatch());
            assertEquals(0, status.ambiguousCopies());
            assertEquals(0, status.unsafeOrUnavailable());
            assertEquals(0, status.originalMatch());
            assertEquals(0, status.originalMismatch());
            assertEquals(0, status.missingFiles());
            assertEquals(0, status.unclassified());
            assertEquals(Duration.ofHours(2).plusMinutes(5).toMillis(), status.staleAfterMillis());

            // Execute both manual-review queue queries on the migrated PostgreSQL schema.
            BackupQuarantineDeletionReviewService reviewProbe =
                    new BackupQuarantineDeletionReviewService(first.getBean(JdbcTemplate.class),
                            mock(PermissionAuthorizationService.class), storageRoot.toString());
            assertTrue(reviewProbe.pending(100, null).isEmpty());
            var reviewQueue = reviewProbe.pendingSummary();
            assertEquals(0, reviewQueue.totalPending());
            assertEquals(0, reviewQueue.unclassified());

            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                Future<BackupQuarantineDeletionExecutionService.ReconciliationReport> firstRun =
                        workers.submit(firstService::reconcileAbandonedExecutionsWithReport);
                Future<BackupQuarantineDeletionExecutionService.ReconciliationReport> secondRun =
                        workers.submit(secondService::reconcileAbandonedExecutionsWithReport);
                var firstReport = firstRun.get(30, TimeUnit.SECONDS);
                var secondReport = secondRun.get(30, TimeUnit.SECONDS);

                assertEquals(0, firstReport.failedExecutions());
                assertEquals(0, secondReport.failedExecutions());
                assertEquals(0, firstReport.pendingExecutions());
                assertEquals(0, secondReport.pendingExecutions());
                assertEquals(0, firstReport.staleCandidates());
                assertEquals(0, secondReport.staleCandidates());
            } finally {
                workers.shutdownNow();
            }
        }
    }

    private static void assertHealthyHttpEndpoint(int port) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(java.time.Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "health endpoint must be reachable over HTTP");
        assertTrue(response.body().contains("\"status\":\"UP\""),
                "health endpoint must report UP, including the configured PostgreSQL health check");
    }


    private static void assertInterruptedAuditUniqueness(JdbcTemplate jdbc) {
        long randomExecutionId = java.util.UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        final long executionId = randomExecutionId == 0 ? 1 : randomExecutionId;
        String insert = """
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES ('BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED', NULL, NULL,
                    jsonb_build_object(
                        'deletionRequestId', 11,
                        'deletionExecutionId', ?,
                        'quarantineId', 12,
                        'backupArtifactId', 13,
                        'evaluationId', 14,
                        'reason', 'EXECUTION_INTERRUPTED',
                        'recoveryAssessment', 'PRESENT_MATCH',
                        'expectedSha256', repeat('a', 64),
                        'expectedSizeBytes', 128,
                        'observedSha256', repeat('a', 64),
                        'observedSizeBytes', 128))
            """;
        String malformed = """
            INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
            VALUES ('BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED', NULL, NULL,
                    jsonb_build_object('deletionExecutionId', 'not-a-numeric-id'))
            """;
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(malformed),
                "the database must reject malformed interruption evidence");
        assertEquals(1, jdbc.update(insert, executionId),
                "the first complete interruption event must be appended to the audit chain");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(insert, executionId),
                "the database unique index must reject a duplicate event for the same execution");
        var evidence = jdbc.queryForObject("""
            SELECT COUNT(*) AS event_count,
                   COUNT(*) FILTER (WHERE actor_user_id IS NULL AND subject_user_id IS NULL) AS system_count,
                   COUNT(*) FILTER (WHERE event_hash IS NOT NULL AND chain_position IS NOT NULL) AS chained_count
              FROM duno_security_event
             WHERE event_type = 'BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED'
               AND detail_json ->> 'deletionExecutionId' = ?
            """, (rs, row) -> new long[] {
                rs.getLong("event_count"), rs.getLong("system_count"), rs.getLong("chained_count")
            }, Long.toString(executionId));
        assertNotNull(evidence);
        assertArrayEquals(new long[] {1, 1, 1}, evidence,
                "exactly one complete system-originated event must exist and be hash-chained");

        Boolean validDigestAndLink = jdbc.queryForObject("""
            SELECT e.event_hash = duno_audit_event_digest(
                       e.id, e.event_type, e.actor_user_id, e.subject_user_id,
                       e.detail_json, e.occurred_at, e.previous_hash)
                   AND e.previous_hash = COALESCE(
                       (SELECT prior.event_hash FROM duno_security_event prior
                         WHERE prior.chain_position = e.chain_position - 1),
                       repeat('0', 64)::CHAR(64))
              FROM duno_security_event e
             WHERE e.event_type = 'BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED'
               AND e.detail_json ->> 'deletionExecutionId' = ?
            """, Boolean.class, Long.toString(executionId));
        assertEquals(Boolean.TRUE, validDigestAndLink,
                "PostgreSQL must recompute the event digest and verify its predecessor link");
    }

    private ConfigurableApplicationContext boot(String url, String user, String password, String instanceId) {
        return new SpringApplicationBuilder(DunoApplication.class)
                .web(WebApplicationType.SERVLET)
                // Command-line properties outrank application.yml and environment-backed defaults.
                // Builder.properties(...) only adds low-priority defaults and can silently lose here.
                .run(
                        "--spring.application.name=duno-" + instanceId,
                        "--server.port=0",
                        "--spring.datasource.url=" + url,
                        "--spring.datasource.username=" + user,
                        "--spring.datasource.password=" + password,
                        "--spring.flyway.enabled=false",
                        "--duno.backup.local-storage-root=" + storageRoot,
                        "--duno.backup.quarantine-deletion-reconciliation-interval-ms=3600000",
                        "--duno.backup.quarantine-deletion-reconciliation-initial-delay-ms=3600000");
    }
}
