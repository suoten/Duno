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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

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
import java.util.List;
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

            assertLegacyReviewEscalation(first.getBean(JdbcTemplate.class),
                    first.getBean(PlatformTransactionManager.class));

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

    private static void assertLegacyReviewEscalation(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> {
            String suffix = java.util.UUID.randomUUID().toString().replace("-", "");
            String executorName = "it-delete-executor-" + suffix;
            String requesterName = "it-delete-requester-" + suffix;
            String approverName = "it-delete-approver-" + suffix;
            String reviewerName = "it-delete-reviewer-" + suffix;
            long executor = createIntegrationUser(jdbc, executorName);
            long requester = createIntegrationUser(jdbc, requesterName);
            long approver = createIntegrationUser(jdbc, approverName);
            long reviewer = createIntegrationUser(jdbc, reviewerName);

            // Temporary shadow tables let the real production review service and the migrated
            // PostgreSQL trigger exercise a complete legacy execution without polluting the
            // permanent backup/quarantine business ledger.
            jdbc.execute("""
                CREATE TEMP TABLE duno_user (
                    id BIGINT PRIMARY KEY, username VARCHAR(64), status VARCHAR(16)
                ) ON COMMIT DROP
                """);
            jdbc.update("INSERT INTO pg_temp.duno_user(id, username, status) VALUES (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE')",
                    executor, executorName, requester, requesterName, approver, approverName, reviewer, reviewerName);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine (
                    id BIGINT PRIMARY KEY, quarantine_relative_path VARCHAR(512)
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_request (
                    id BIGINT PRIMARY KEY, requested_by BIGINT, approved_by BIGINT
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_execution (
                    id BIGINT PRIMARY KEY, deletion_request_id BIGINT, quarantine_id BIGINT,
                    executed_by BIGINT, recovery_assessment VARCHAR(24), error_code VARCHAR(64),
                    status VARCHAR(16), verified_sha256 VARCHAR(64), verified_size_bytes BIGINT,
                    recovery_observed_sha256 VARCHAR(64), recovery_observed_size_bytes BIGINT
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_review (
                    id BIGSERIAL PRIMARY KEY, deletion_execution_id BIGINT NOT NULL UNIQUE,
                    quarantine_id BIGINT NOT NULL, disposition VARCHAR(24) NOT NULL,
                    reason VARCHAR(500) NOT NULL, reviewed_by BIGINT NOT NULL,
                    reviewed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TRIGGER trg_it_legacy_review_guard
                BEFORE INSERT OR UPDATE OR DELETE ON pg_temp.duno_backup_quarantine_deletion_review
                FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_review()
                """);

            long executionId = (java.util.UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) + 1;
            long quarantineId = executionId + 1;
            long requestId = executionId + 2;
            jdbc.update("INSERT INTO pg_temp.duno_backup_quarantine VALUES (?, ?)",
                    quarantineId, ".duno-quarantine/legacy-" + suffix);
            jdbc.update("INSERT INTO pg_temp.duno_backup_quarantine_deletion_request VALUES (?, ?, ?)",
                    requestId, requester, approver);
            jdbc.update("""
                INSERT INTO pg_temp.duno_backup_quarantine_deletion_execution
                    (id, deletion_request_id, quarantine_id, executed_by, recovery_assessment,
                     error_code, status, verified_sha256, verified_size_bytes)
                VALUES (?, ?, ?, ?, NULL, 'FILESYSTEM_DELETE_FAILED', 'FAILED', ?, 128)
                """, executionId, requestId, quarantineId, executor, "a".repeat(64));

            var previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(reviewerName, "integration-test", List.of()));
            try {
                BackupQuarantineDeletionReviewService service =
                        new BackupQuarantineDeletionReviewService(jdbc,
                                mock(PermissionAuthorizationService.class), "");
                var saved = service.review(executionId, "ESCALATED",
                        "Legacy execution has no structured file evidence; escalated for investigation");
                assertEquals(executionId, saved.deletionExecutionId());
                assertEquals("ESCALATED", saved.disposition());
                assertEquals(reviewer, saved.reviewedBy());

                // The database trigger must independently reject unsafe dispositions even when
                // callers bypass the Java service and write directly to the review table.
                jdbc.execute("""
                    DO $legacy_review$
                    BEGIN
                        BEGIN
                            INSERT INTO duno_backup_quarantine_deletion_review
                                (deletion_execution_id, quarantine_id, disposition, reason, reviewed_by)
                            VALUES (%d, %d, 'RETRY_APPROVED', 'must be rejected without evidence', %d);
                            RAISE EXCEPTION 'legacy evidence unexpectedly allowed RETRY_APPROVED';
                        EXCEPTION WHEN check_violation THEN
                            NULL;
                        END;
                        BEGIN
                            INSERT INTO duno_backup_quarantine_deletion_review
                                (deletion_execution_id, quarantine_id, disposition, reason, reviewed_by)
                            VALUES (%d, %d, 'RESTORE_STAGED', 'must be rejected without evidence', %d);
                            RAISE EXCEPTION 'legacy evidence unexpectedly allowed RESTORE_STAGED';
                        EXCEPTION WHEN check_violation THEN
                            NULL;
                        END;
                    END
                    $legacy_review$
                    """.formatted(executionId, quarantineId, reviewer,
                            executionId, quarantineId, reviewer));
                assertEquals(1, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pg_temp.duno_backup_quarantine_deletion_review", Integer.class));
                assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_security_event
                     WHERE event_type = 'BACKUP_QUARANTINE_DELETION_MANUALLY_REVIEWED'
                       AND detail_json ->> 'deletionExecutionId' = ?
                    """, Integer.class, Long.toString(executionId)));

                Boolean validAudit = jdbc.queryForObject("""
                    SELECT e.event_hash = duno_audit_event_digest(
                               e.id, e.event_type, e.actor_user_id, e.subject_user_id,
                               e.detail_json, e.occurred_at, e.previous_hash)
                           AND e.previous_hash = COALESCE(
                               (SELECT prior.event_hash FROM duno_security_event prior
                                 WHERE prior.chain_position = e.chain_position - 1),
                               repeat('0', 64)::CHAR(64))
                      FROM duno_security_event e
                     WHERE e.event_type = 'BACKUP_QUARANTINE_DELETION_MANUALLY_REVIEWED'
                       AND e.detail_json ->> 'deletionExecutionId' = ?
                    """, Boolean.class, Long.toString(executionId));
                assertEquals(Boolean.TRUE, validAudit,
                        "successful ESCALATED review must append a valid event to the real audit hash chain");
            } finally {
                SecurityContextHolder.clearContext();
                if (previousAuthentication != null) {
                    SecurityContextHolder.getContext().setAuthentication(previousAuthentication);
                }
            }
        });
    }

    private static long createIntegrationUser(JdbcTemplate jdbc, String username) {
        return jdbc.queryForObject("""
            INSERT INTO duno_user (username, password_hash, display_name, status)
            VALUES (?, 'integration-test-not-a-login-credential', ?, 'ACTIVE')
            RETURNING id
            """, Long.class, username, username);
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
