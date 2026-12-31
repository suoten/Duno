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
import static org.mockito.Mockito.when;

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
            var runReport = new BackupQuarantineDeletionExecutionService.ReconciliationReport(
                    2, 1, 1, 0,
                    new BackupQuarantineStagedFileCleaner.CleanupResult(3, 1, 2, 0),
                    4, java.time.Instant.now().minusSeconds(30));
            firstService.recordReconciliationRun(runReport, 125, "SUCCESS", null);
            JdbcTemplate historyJdbc = first.getBean(JdbcTemplate.class);
            Long historyId = historyJdbc.queryForObject("""
                    SELECT id FROM duno_backup_quarantine_deletion_reconciliation_run
                     ORDER BY id DESC LIMIT 1
                    """, Long.class);
            assertNotNull(historyId);
            assertEquals("SUCCESS", historyJdbc.queryForObject("""
                    SELECT outcome FROM duno_backup_quarantine_deletion_reconciliation_run WHERE id = ?
                    """, String.class, historyId));
            assertEquals(3, historyJdbc.queryForObject("""
                    SELECT staged_scanned FROM duno_backup_quarantine_deletion_reconciliation_run WHERE id = ?
                    """, Integer.class, historyId));
            assertEquals(125L, historyJdbc.queryForObject("""
                    SELECT duration_ms FROM duno_backup_quarantine_deletion_reconciliation_run WHERE id = ?
                    """, Long.class, historyId));
            assertThrows(DataIntegrityViolationException.class, () -> historyJdbc.update("""
                    UPDATE duno_backup_quarantine_deletion_reconciliation_run
                       SET outcome = 'FAILED' WHERE id = ?
                    """, historyId));
            BackupOperationalAlertService alertService = first.getBean(BackupOperationalAlertService.class);
            var operationalAlert = alertService.observe(
                    "CI_OPERATIONAL_ALERT_LIFECYCLE", "WARNING", "integration alert");
            var slaAlert = alertService.observe("CI_ALERT_SLA_" + System.nanoTime(),
                    "INFO", "SLA integration alert");
            assertEquals("OPEN", operationalAlert.status());
            String operatorName = historyJdbc.queryForObject("""
                    SELECT username FROM duno_user WHERE status = 'ACTIVE' ORDER BY id LIMIT 1
                    """, String.class);
            Long operatorId = historyJdbc.queryForObject("""
                    SELECT id FROM duno_user WHERE username = ?
                    """, Long.class, operatorName);
            org.springframework.security.core.context.SecurityContextHolder.getContext()
                    .setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                            .authenticated(operatorName, "n/a", java.util.List.of()));
            try {
                io.duno.server.identity.UserDataScopeService alertScopes =
                        mock(io.duno.server.identity.UserDataScopeService.class);
                when(alertScopes.currentUserScope()).thenReturn(
                        new io.duno.server.identity.UserDataScopeService.UserScope(1L, 1L, true, false, false));
                BackupOperationalAlertService assignmentProbe = new BackupOperationalAlertService(
                        historyJdbc, mock(PermissionAuthorizationService.class), alertScopes);
                var assigned = assignmentProbe.assign(operationalAlert.id(), operatorId, "CI integration assignment");
                assertEquals(operatorId, assigned.assigneeUserId());
                assertEquals("CI integration assignment", historyJdbc.queryForObject("""
                        SELECT assignment_note FROM duno_backup_operational_alert WHERE id = ?
                        """, String.class, operationalAlert.id()));
                assertEquals(operatorId, historyJdbc.queryForObject("""
                        SELECT target_user_id FROM duno_backup_operational_alert_action
                         WHERE alert_id = ? AND action = 'ASSIGNED'
                        """, Long.class, operationalAlert.id()));
                assertTrue(assignmentProbe.searchAssignees(operatorName, 20).stream()
                        .anyMatch(candidate -> candidate.id() == operatorId));
                assertTrue(assignmentProbe.assignedToCurrentUser(20).stream()
                        .anyMatch(item -> item.id() == operationalAlert.id()));
                var performanceProbe = new BackupOperationalAlertSlaService(historyJdbc,
                        mock(PermissionAuthorizationService.class), alertScopes, Duration.ofMinutes(30),
                        Duration.ofMinutes(15), Duration.ofMinutes(5), Duration.ofHours(8),
                        Duration.ofHours(4), Duration.ofHours(1));
                var performance = performanceProbe.performance(20);
                assertTrue(performance.stream().anyMatch(item -> item.userId() == operatorId
                        && item.assignedCount() >= 1 && item.openWorkloadCount() >= 1));

                assertTrue(assignmentProbe.notifications(20).notifications().stream()
                        .anyMatch(item -> operationalAlert.id() == item.relatedAlertId()));
                assertTrue(historyJdbc.queryForObject("""
                        SELECT COUNT(*) FROM duno_user_notification
                         WHERE user_id = ? AND related_alert_id = ?
                           AND notification_type = 'BACKUP_ALERT_ASSIGNED'
                        """, Integer.class, operatorId, operationalAlert.id()) == 1);
                assertEquals(operatorId, historyJdbc.queryForObject("""
                        SELECT assignee_user_id FROM duno_backup_operational_alert_action
                         WHERE alert_id = ? AND action = 'ASSIGNED'
                        """, Long.class, operationalAlert.id()));

                assignmentProbe.assign(slaAlert.id(), operatorId, "CI SLA owner");
                assertTrue(assignmentProbe.notifications(20).unreadCount() >= 2);
                assertTrue(assignmentProbe.markAllNotificationsRead() >= 2);
                assertEquals(0L, assignmentProbe.notifications(20).unreadCount());

            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
            alertService.resolve("CI_OPERATIONAL_ALERT_LIFECYCLE");
            assertEquals("RESOLVED", historyJdbc.queryForObject("""
                    SELECT status FROM duno_backup_operational_alert WHERE id = ?
                    """, String.class, operationalAlert.id()));
            assertEquals("自动巡检确认问题已恢复", historyJdbc.queryForObject("""
                    SELECT resolution_reason FROM duno_backup_operational_alert WHERE id = ?
                    """, String.class, operationalAlert.id()));
            historyJdbc.update("""
                UPDATE duno_backup_operational_alert
                   SET first_seen_at = CURRENT_TIMESTAMP - INTERVAL '31 minutes'
                 WHERE id = ?
                """, slaAlert.id());
            BackupOperationalAlertSlaService slaService = first.getBean(BackupOperationalAlertSlaService.class);
            assertTrue(slaService.escalateOverdueAlerts() >= 1);
            assertEquals("WARNING", historyJdbc.queryForObject("""
                    SELECT severity FROM duno_backup_operational_alert WHERE id = ?
                    """, String.class, slaAlert.id()));
            assertEquals(1, historyJdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_backup_operational_alert_escalation
                     WHERE alert_id = ? AND stage = 'ACKNOWLEDGEMENT'
                    """, Integer.class, slaAlert.id()));
            assertEquals(operatorId, historyJdbc.queryForObject("""
                    SELECT assignee_user_id FROM duno_backup_operational_alert_escalation
                     WHERE alert_id = ? AND stage = 'ACKNOWLEDGEMENT'
                    """, Long.class, slaAlert.id()));

            assertEquals(1, historyJdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_user_notification
                     WHERE user_id = ? AND related_alert_id = ?
                       AND notification_type = 'BACKUP_ALERT_SLA_ESCALATED'
                    """, Integer.class, operatorId, slaAlert.id()));

            assertEquals(0, slaService.escalateOverdueAlerts());
            historyJdbc.update("""
                UPDATE duno_backup_operational_alert
                   SET status = 'ACKNOWLEDGED', acknowledged_at = CURRENT_TIMESTAMP - INTERVAL '5 hours',
                       acknowledged_by = ?, acknowledgement_note = 'CI acknowledgement'
                 WHERE id = ?
                """, operatorId, slaAlert.id());
            assertTrue(slaService.escalateOverdueAlerts() >= 1);
            assertEquals("CRITICAL", historyJdbc.queryForObject("""
                    SELECT severity FROM duno_backup_operational_alert WHERE id = ?
                    """, String.class, slaAlert.id()));
            assertEquals(2, historyJdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_backup_operational_alert_escalation WHERE alert_id = ?
                    """, Integer.class, slaAlert.id()));

            io.duno.server.identity.UserDataScopeService metricScopes =
                    mock(io.duno.server.identity.UserDataScopeService.class);
            when(metricScopes.currentUserScope()).thenReturn(
                    new io.duno.server.identity.UserDataScopeService.UserScope(1L, 1L, true, false, false));
            var alertMetrics = new BackupOperationalAlertService(historyJdbc,
                    mock(PermissionAuthorizationService.class), metricScopes).metrics();
            assertTrue(alertMetrics.eventsLast30Days() >= 1);
            assertTrue(alertMetrics.openCount() >= 0);
            assertTrue(alertMetrics.acknowledgedCount() >= 0);


            assertInterruptedAuditUniqueness(first.getBean(JdbcTemplate.class));
            assertNotSame(first.getBean(BackupQuarantineDeletionExecutionService.class),
                    second.getBean(BackupQuarantineDeletionExecutionService.class));
            assertNotSame(first.getBean(BackupQuarantineDeletionReconciliationScheduler.class),
                    second.getBean(BackupQuarantineDeletionReconciliationScheduler.class));

            // Exercise the production status aggregation against the migrated PostgreSQL schema,
            // not just a mocked RowMapper/SQL-string assertion.
            io.duno.server.identity.UserDataScopeService statusScopes =
                    mock(io.duno.server.identity.UserDataScopeService.class);
            when(statusScopes.currentUserScope()).thenReturn(
                    new io.duno.server.identity.UserDataScopeService.UserScope(1L, 1L, true, false, false));
            BackupQuarantineDeletionExecutionService statusProbe =
                    new BackupQuarantineDeletionExecutionService(first.getBean(JdbcTemplate.class),
                            mock(PermissionAuthorizationService.class), statusScopes, storageRoot.toString(),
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
            assertTrue(status.stagedFileInventory().available());
            assertEquals(0, status.stagedFileInventory().totalEntries());
            assertEquals(0, status.stagedFileInventory().malformedEntries());
            assertEquals(0, status.stagedFileInventory().unsafeEntries());
            assertNull(status.stagedFileInventory().oldestModifiedAt());
            assertEquals(0, status.stagedFileInventory().oldestAgeMillis());

            // Execute both manual-review queue queries on the migrated PostgreSQL schema.
            io.duno.server.identity.UserDataScopeService reviewScopes =
                    mock(io.duno.server.identity.UserDataScopeService.class);
            when(reviewScopes.currentUserScope()).thenReturn(
                    new io.duno.server.identity.UserDataScopeService.UserScope(1L, 1L, true, false, false));
            BackupQuarantineDeletionReviewService reviewProbe =
                    new BackupQuarantineDeletionReviewService(first.getBean(JdbcTemplate.class),
                            mock(PermissionAuthorizationService.class), reviewScopes, storageRoot.toString());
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
        assertNotNull(jdbc.queryForObject(
                "SELECT to_regclass('public.duno_backup_quarantine_deletion_retry_consumption')", String.class),
                "V75 retry-consumption ledger must exist in the migrated PostgreSQL schema");
        assertNotNull(jdbc.queryForObject(
                "SELECT to_regprocedure('duno_guard_backup_quarantine_deletion_retry_consumption()')", String.class),
                "V75 retry-consumption trigger function must be installed");
        assertNotNull(jdbc.queryForObject(
                "SELECT to_regprocedure('duno_assert_backup_quarantine_retry_approval_consumed()')", String.class),
                "V76 deferred retry-authorization invariant must be installed");
        transaction.executeWithoutResult(status -> {
            String suffix = java.util.UUID.randomUUID().toString().replace("-", "");
            String executorName = "it-delete-executor-" + suffix;
            String requesterName = "it-delete-requester-" + suffix;
            String approverName = "it-delete-approver-" + suffix;
            String reviewerName = "it-delete-reviewer-" + suffix;
            String retryExecutorName = "it-delete-retry-executor-" + suffix;
            long executor = createIntegrationUser(jdbc, executorName);
            long requester = createIntegrationUser(jdbc, requesterName);
            long approver = createIntegrationUser(jdbc, approverName);
            long reviewer = createIntegrationUser(jdbc, reviewerName);
            long retryExecutor = createIntegrationUser(jdbc, retryExecutorName);

            // Temporary shadow tables let the real production review service and the migrated
            // PostgreSQL trigger exercise a complete legacy execution without polluting the
            // permanent backup/quarantine business ledger.
            jdbc.execute("""
                CREATE TEMP TABLE duno_user (
                    id BIGINT PRIMARY KEY, username VARCHAR(64), status VARCHAR(16)
                ) ON COMMIT DROP
                """);
            jdbc.update("INSERT INTO pg_temp.duno_user(id, username, status) VALUES (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE'), (?, ?, 'ACTIVE')",
                    executor, executorName, requester, requesterName, approver, approverName,
                    reviewer, reviewerName, retryExecutor, retryExecutorName);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_artifact (
                    id BIGINT PRIMARY KEY, created_by BIGINT NOT NULL
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine (
                    id BIGINT PRIMARY KEY, quarantine_relative_path VARCHAR(512)
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_request (
                    id BIGINT PRIMARY KEY, quarantine_id BIGINT, requested_by BIGINT, approved_by BIGINT,
                    backup_artifact_id BIGINT, evaluation_id BIGINT, status VARCHAR(16)
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_execution (
                    id BIGINT PRIMARY KEY, deletion_request_id BIGINT, quarantine_id BIGINT,
                    executed_by BIGINT, recovery_assessment VARCHAR(24), error_code VARCHAR(64),
                    status VARCHAR(16), verified_sha256 VARCHAR(64), verified_size_bytes BIGINT,
                    recovery_observed_sha256 VARCHAR(64), recovery_observed_size_bytes BIGINT,
                    backup_artifact_id BIGINT, evaluation_id BIGINT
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
            jdbc.execute("""
                CREATE TEMP TABLE duno_backup_quarantine_deletion_retry_consumption (
                    id BIGSERIAL PRIMARY KEY, review_id BIGINT NOT NULL UNIQUE,
                    prior_execution_id BIGINT NOT NULL UNIQUE, retry_execution_id BIGINT NOT NULL UNIQUE,
                    consumed_by BIGINT NOT NULL, consumed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
                ) ON COMMIT DROP
                """);
            jdbc.execute("""
                CREATE TRIGGER trg_it_retry_consumption_guard
                BEFORE INSERT OR UPDATE OR DELETE ON pg_temp.duno_backup_quarantine_deletion_retry_consumption
                FOR EACH ROW EXECUTE FUNCTION duno_guard_backup_quarantine_deletion_retry_consumption()
                """);
            jdbc.execute("""
                CREATE CONSTRAINT TRIGGER trg_duno_quarantine_retry_requires_consumption
                AFTER INSERT ON pg_temp.duno_backup_quarantine_deletion_execution
                DEFERRABLE INITIALLY DEFERRED
                FOR EACH ROW EXECUTE FUNCTION duno_assert_backup_quarantine_retry_approval_consumed()
                """);

            long executionId = (java.util.UUID.randomUUID().getMostSignificantBits() & 0x3fffffffffffffffL) + 1;
            long quarantineId = executionId + 1;
            long requestId = executionId + 2;
            long legacyArtifactId = executionId + 3;
            jdbc.update("INSERT INTO pg_temp.duno_backup_artifact(id, created_by) VALUES (?, ?)",
                    legacyArtifactId, requester);
            jdbc.update("INSERT INTO pg_temp.duno_backup_quarantine VALUES (?, ?)",
                    quarantineId, ".duno-quarantine/legacy-" + suffix);
            jdbc.update("""
                INSERT INTO pg_temp.duno_backup_quarantine_deletion_request
                    (id, quarantine_id, requested_by, approved_by)
                VALUES (?, ?, ?, ?)
                """, requestId, quarantineId, requester, approver);
            jdbc.update("""
                INSERT INTO pg_temp.duno_backup_quarantine_deletion_execution
                    (id, deletion_request_id, quarantine_id, executed_by, recovery_assessment,
                     error_code, status, verified_sha256, verified_size_bytes, backup_artifact_id)
                VALUES (?, ?, ?, ?, NULL, 'FILESYSTEM_DELETE_FAILED', 'FAILED', ?, 128, ?)
                """, executionId, requestId, quarantineId, executor, "a".repeat(64), legacyArtifactId);

            var previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(reviewerName, "integration-test", List.of()));
            try {
                BackupQuarantineDeletionReviewService service =
                        new BackupQuarantineDeletionReviewService(jdbc,
                                mock(PermissionAuthorizationService.class),
                                mock(io.duno.server.identity.UserDataScopeService.class), "");
                var saved = service.review(executionId, "ESCALATED",
                        "Legacy execution has no structured file evidence; escalated for investigation");
                assertEquals(executionId, saved.executionId());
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

                // A second failed attempt has complete PRESENT_MATCH evidence and receives a
                // separate RETRY_APPROVED decision. The approval is then consumed exactly once.
                long retryRequestId = requestId + 10;
                long priorExecutionId = executionId + 11;
                long retryExecutionId = executionId + 12;
                long retryQuarantineId = quarantineId + 10;
                long artifactId = executionId + 20;
                long evaluationId = executionId + 30;
                String expectedDigest = "b".repeat(64);
                jdbc.update("INSERT INTO pg_temp.duno_backup_artifact(id, created_by) VALUES (?, ?)",
                        artifactId, requester);
                jdbc.update("INSERT INTO pg_temp.duno_backup_quarantine VALUES (?, ?)",
                        retryQuarantineId, ".duno-quarantine/retry-" + suffix);
                jdbc.update("""
                    INSERT INTO pg_temp.duno_backup_quarantine_deletion_request
                        (id, quarantine_id, requested_by, approved_by, backup_artifact_id, evaluation_id, status)
                    VALUES (?, ?, ?, ?, ?, ?, 'APPROVED')
                    """, retryRequestId, retryQuarantineId, requester, approver, artifactId, evaluationId);
                jdbc.update("""
                    INSERT INTO pg_temp.duno_backup_quarantine_deletion_execution
                        (id, deletion_request_id, quarantine_id, executed_by, recovery_assessment,
                         error_code, status, verified_sha256, verified_size_bytes,
                         recovery_observed_sha256, recovery_observed_size_bytes, backup_artifact_id, evaluation_id)
                    VALUES (?, ?, ?, ?, 'PRESENT_MATCH', 'FILESYSTEM_DELETE_FAILED', 'FAILED',
                            ?, 128, ?, 128, ?, ?)
                    """, priorExecutionId, retryRequestId, retryQuarantineId, executor,
                        expectedDigest, expectedDigest, artifactId, evaluationId);
                var retryReview = service.review(priorExecutionId, "RETRY_APPROVED",
                        "Independent review confirmed the quarantined file digest and size; authorize one retry");
                assertEquals("RETRY_APPROVED", retryReview.disposition());
                jdbc.update("""
                    INSERT INTO pg_temp.duno_backup_quarantine_deletion_execution
                        (id, deletion_request_id, quarantine_id, executed_by, recovery_assessment,
                         error_code, status, verified_sha256, verified_size_bytes, backup_artifact_id, evaluation_id)
                    VALUES (?, ?, ?, ?, NULL, NULL, 'PREPARING', ?, 128, ?, ?)
                    """, retryExecutionId, retryRequestId, retryQuarantineId, retryExecutor,
                        expectedDigest, artifactId, evaluationId);
                jdbc.update("""
                    INSERT INTO pg_temp.duno_backup_quarantine_deletion_retry_consumption
                        (review_id, prior_execution_id, retry_execution_id, consumed_by)
                    VALUES (?, ?, ?, ?)
                    """, retryReview.id(), priorExecutionId, retryExecutionId, retryExecutor);
                assertEquals(1, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pg_temp.duno_backup_quarantine_deletion_retry_consumption",
                        Integer.class));
                jdbc.execute("""
                    DO $retry_consumption$
                    BEGIN
                        BEGIN
                            INSERT INTO duno_backup_quarantine_deletion_retry_consumption
                                (review_id, prior_execution_id, retry_execution_id, consumed_by)
                            VALUES (%d, %d, %d, %d);
                            RAISE EXCEPTION 'retry approval was consumed more than once';
                        EXCEPTION WHEN unique_violation THEN
                            NULL;
                        END;
                        BEGIN
                            UPDATE duno_backup_quarantine_deletion_retry_consumption
                               SET consumed_by = %d;
                            RAISE EXCEPTION 'retry consumption record unexpectedly mutable';
                        EXCEPTION WHEN check_violation THEN
                            NULL;
                        END;
                        BEGIN
                            DELETE FROM duno_backup_quarantine_deletion_retry_consumption;
                            RAISE EXCEPTION 'retry consumption record unexpectedly deletable';
                        EXCEPTION WHEN check_violation THEN
                            NULL;
                        END;
                    END
                    $retry_consumption$
                    """.formatted(retryReview.id(), priorExecutionId, retryExecutionId, retryExecutor,
                            retryExecutor));
                assertEquals(1, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pg_temp.duno_backup_quarantine_deletion_retry_consumption",
                        Integer.class));
                assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM duno_security_event
                     WHERE event_type = 'BACKUP_QUARANTINE_DELETION_RETRY_APPROVAL_CONSUMED'
                       AND detail_json ->> 'retryExecutionId' = ?
                    """, Integer.class, Long.toString(retryExecutionId)),
                    "database trigger must audit every retry consumption, even when inserted directly");
                Boolean validRetryAudit = jdbc.queryForObject("""
                    SELECT e.event_hash = duno_audit_event_digest(
                               e.id, e.event_type, e.actor_user_id, e.subject_user_id,
                               e.detail_json, e.occurred_at, e.previous_hash)
                           AND e.previous_hash = COALESCE(
                               (SELECT prior.event_hash FROM duno_security_event prior
                                 WHERE prior.chain_position = e.chain_position - 1),
                               repeat('0', 64)::CHAR(64))
                      FROM duno_security_event e
                     WHERE e.event_type = 'BACKUP_QUARANTINE_DELETION_RETRY_APPROVAL_CONSUMED'
                       AND e.detail_json ->> 'retryExecutionId' = ?
                    """, Boolean.class, Long.toString(retryExecutionId));
                assertEquals(Boolean.TRUE, validRetryAudit,
                        "retry approval consumption must append a valid event to the audit hash chain");

                // The deferred database invariant must reject a later PREPARING attempt
                // inserted directly without consuming a retry approval.
                long bypassQuarantineId = retryQuarantineId + 10;
                long bypassRequestId = retryRequestId + 10;
                long bypassPriorExecutionId = priorExecutionId + 10;
                long bypassRetryExecutionId = retryExecutionId + 10;
                jdbc.execute("SET CONSTRAINTS trg_duno_quarantine_retry_requires_consumption IMMEDIATE");
                try {
                    jdbc.execute("""
                        DO $retry_bypass$
                        BEGIN
                            INSERT INTO duno_backup_quarantine VALUES (%d, '.duno-quarantine/bypass-%s');
                            INSERT INTO duno_backup_quarantine_deletion_request
                                (id, quarantine_id, requested_by, approved_by, backup_artifact_id, evaluation_id, status)
                            VALUES (%d, %d, %d, %d, %d, %d, 'APPROVED');
                            INSERT INTO duno_backup_quarantine_deletion_execution
                                (id, deletion_request_id, quarantine_id, executed_by, recovery_assessment,
                                 error_code, status, verified_sha256, verified_size_bytes,
                                 recovery_observed_sha256, recovery_observed_size_bytes, backup_artifact_id, evaluation_id)
                            VALUES (%d, %d, %d, %d, 'PRESENT_MATCH', 'FILESYSTEM_DELETE_FAILED', 'FAILED',
                                    '%s', 128, '%s', 128, %d, %d);
                            INSERT INTO duno_backup_quarantine_deletion_execution
                                (id, deletion_request_id, quarantine_id, executed_by, status,
                                 verified_sha256, verified_size_bytes, backup_artifact_id, evaluation_id)
                            VALUES (%d, %d, %d, %d, 'PREPARING', '%s', 128, %d, %d);
                            RAISE EXCEPTION 'database accepted a retry execution without consuming approval';
                        EXCEPTION WHEN check_violation THEN
                            NULL;
                        END
                        $retry_bypass$
                        """.formatted(bypassQuarantineId, suffix, bypassRequestId, bypassQuarantineId,
                                requester, approver, artifactId + 10, evaluationId + 10,
                                bypassPriorExecutionId, bypassRequestId, bypassQuarantineId, executor,
                                expectedDigest, expectedDigest, artifactId + 10, evaluationId + 10,
                                bypassRetryExecutionId, bypassRequestId, bypassQuarantineId, retryExecutor,
                                expectedDigest, artifactId + 10, evaluationId + 10));
                } finally {
                    jdbc.execute("SET CONSTRAINTS trg_duno_quarantine_retry_requires_consumption DEFERRED");
                }
                assertEquals(0, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM pg_temp.duno_backup_quarantine_deletion_execution
                     WHERE id = ?
                    """, Integer.class, bypassRetryExecutionId),
                    "a direct retry execution without approval must be rolled back");
                assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM pg_temp.duno_backup_quarantine_deletion_retry_consumption
                     WHERE retry_execution_id = ?
                    """, Integer.class, retryExecutionId),
                    "the legitimate retry remains linked to exactly one consumed approval");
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
                        "--duno.backup.quarantine-deletion-reconciliation-initial-delay-ms=3600000",
                        "--duno.backup.alert.sla.reconciliation-interval-ms=3600000",
                        "--duno.backup.alert.sla.reconciliation-initial-delay-ms=3600000");
    }
}
