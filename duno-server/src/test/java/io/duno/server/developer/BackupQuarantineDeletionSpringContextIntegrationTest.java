package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Starts two independent Spring application contexts against the same migrated PostgreSQL database.
 * Each context owns its own DataSource, JdbcTemplate, transaction manager, execution service and scheduler.
 */
class BackupQuarantineDeletionSpringContextIntegrationTest {
    @TempDir
    Path storageRoot;

    @Test
    void twoIndependentSpringContextsCanRunProductionReconciliationConcurrently() throws Exception {
        String url = System.getenv("DUNO_TEST_POSTGRES_URL");
        String user = System.getenv("DUNO_TEST_POSTGRES_USER");
        String password = System.getenv("DUNO_TEST_POSTGRES_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank()
                        && user != null && password != null,
                "Migrated PostgreSQL integration database is configured in CI");
        Files.createDirectories(storageRoot.resolve(".duno-quarantine-pending"));

        try (AnnotationConfigApplicationContext first = createContext(url, user, password);
             AnnotationConfigApplicationContext second = createContext(url, user, password)) {
            BackupQuarantineDeletionExecutionService firstService =
                    first.getBean(BackupQuarantineDeletionExecutionService.class);
            BackupQuarantineDeletionExecutionService secondService =
                    second.getBean(BackupQuarantineDeletionExecutionService.class);
            assertNotSame(first.getBean(JdbcTemplate.class), second.getBean(JdbcTemplate.class));
            assertNotSame(first.getBean(PlatformTransactionManager.class),
                    second.getBean(PlatformTransactionManager.class));
            assertNotSame(firstService, secondService);
            assertNotSame(first.getBean(BackupQuarantineDeletionReconciliationScheduler.class),
                    second.getBean(BackupQuarantineDeletionReconciliationScheduler.class));

            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                Future<BackupQuarantineDeletionExecutionService.ReconciliationReport> firstRun =
                        workers.submit(firstService::reconcileAbandonedExecutionsWithReport);
                Future<BackupQuarantineDeletionExecutionService.ReconciliationReport> secondRun =
                        workers.submit(secondService::reconcileAbandonedExecutionsWithReport);
                var firstReport = firstRun.get(20, TimeUnit.SECONDS);
                var secondReport = secondRun.get(20, TimeUnit.SECONDS);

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

    private AnnotationConfigApplicationContext createContext(String url, String user, String password)
            throws Exception {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, user, password);
        context.registerBean(DataSource.class, () -> dataSource);
        context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(dataSource));
        context.registerBean(PlatformTransactionManager.class,
                () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(BackupQuarantineDeletionExecutionService.class, () ->
                new BackupQuarantineDeletionExecutionService(
                        context.getBean(JdbcTemplate.class),
                        mock(PermissionAuthorizationService.class),
                        storageRoot.toString(),
                        Duration.ofHours(24),
                        Duration.ofHours(2),
                        context.getBean(PlatformTransactionManager.class)));
        context.registerBean(BackupQuarantineDeletionReconciliationScheduler.class, () ->
                new BackupQuarantineDeletionReconciliationScheduler(
                        context.getBean(BackupQuarantineDeletionExecutionService.class)));
        context.refresh();
        return context;
    }
}
