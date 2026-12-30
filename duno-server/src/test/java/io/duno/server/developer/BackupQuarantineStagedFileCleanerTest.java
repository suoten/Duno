package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupQuarantineStagedFileCleanerTest {
    @TempDir
    Path root;

    @Test
    void inventoryReportsStagedResidueMalformedEntriesAndOldestAge() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path valid = Files.writeString(staging.resolve("201.pending"), "pending");
        Files.writeString(staging.resolve("bad-name.pending"), "unknown");
        Files.writeString(staging.resolve("202.pending.bak"), "backup");
        Instant modified = Instant.now().minusSeconds(300);
        Files.setLastModifiedTime(valid, FileTime.from(modified));

        var inventory = new BackupQuarantineStagedFileCleaner(
                mock(JdbcTemplate.class), root.toString(), transactionManager()).inventory();

        assertTrue(inventory.available());
        assertEquals(3, inventory.totalEntries());
        assertEquals(2, inventory.malformedEntries());
        assertEquals(0, inventory.unsafeEntries());
        assertNotNull(inventory.oldestModifiedAt());
        assertTrue(inventory.oldestAgeMillis() >= 300_000);
    }

    @Test
    void inventoryReportsMissingStagingDirectoryAsAvailableAndEmpty() {
        var inventory = new BackupQuarantineStagedFileCleaner(
                mock(JdbcTemplate.class), root.toString(), transactionManager()).inventory();

        assertTrue(inventory.available());
        assertEquals(0, inventory.totalEntries());
        assertNull(inventory.oldestModifiedAt());
    }

    @Test
    void inventoryFailsClosedWhenStorageRootIsUnavailable() {
        var inventory = new BackupQuarantineStagedFileCleaner(
                mock(JdbcTemplate.class), "", transactionManager()).inventory();

        assertFalse(inventory.available());
        assertEquals(0, inventory.totalEntries());
    }

    @Test
    void deletesOnlyFilesWhoseExecutionIsCommittedSucceededRegardlessOfAge() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path committed = Files.writeString(staging.resolve("101.pending"), "committed");
        Path failed = Files.writeString(staging.resolve("102.pending"), "failed");
        Path unknown = Files.writeString(staging.resolve("103.pending"), "unknown");
        Path malformed = Files.writeString(staging.resolve("not-an-id.pending"), "malformed");

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(101L))).thenReturn(true);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(102L))).thenReturn(false);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(103L))).thenReturn(false);
        when(jdbc.queryForObject(contains("SELECT verified_sha256"), eq(String.class), eq(101L)))
                .thenReturn(sha256("committed"));
        when(jdbc.queryForObject(contains("SELECT verified_size_bytes"), eq(Long.class), eq(101L)))
                .thenReturn(9L);

        BackupQuarantineStagedFileCleaner.CleanupResult result =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager()).cleanupCommittedStagedFiles();

        assertEquals(4, result.scanned());
        assertEquals(1, result.deleted());
        assertEquals(3, result.preserved());
        assertEquals(0, result.failures());
        assertFalse(Files.exists(committed));
        assertTrue(Files.exists(failed));
        assertTrue(Files.exists(unknown));
        assertTrue(Files.exists(malformed));
        verify(jdbc, times(4)).queryForObject(anyString(), eq(Boolean.class), anyLong());
    }

    @Test
    void preservesCommittedStagedFileWhenSharedExecutionLockIsBusy() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path staged = Files.writeString(staging.resolve("107.pending"), "committed-but-being-reviewed");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(contains("pg_try_advisory_xact_lock"), eq(Boolean.class), eq(107L)))
                .thenReturn(false);

        BackupQuarantineStagedFileCleaner.CleanupResult result =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager())
                        .cleanupCommittedStagedFiles();

        assertEquals(1, result.scanned());
        assertEquals(0, result.deleted());
        assertEquals(1, result.preserved());
        assertEquals(0, result.failures());
        assertTrue(Files.exists(staged), "a concurrent deletion or manual restore owns the execution lock");
        verify(jdbc, times(1)).queryForObject(contains("pg_try_advisory_xact_lock"),
                eq(Boolean.class), eq(107L));
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void doesNotFollowOrDeleteSymbolicLinkStagingEntries() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path external = Files.writeString(root.resolve("external.pending"), "protected");
        Path link = staging.resolve("104.pending");
        try {
            Files.createSymbolicLink(link, external);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("symbolic links are unavailable on this filesystem");
        }
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        BackupQuarantineStagedFileCleaner.CleanupResult result =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager()).cleanupCommittedStagedFiles();
        assertEquals(1, result.scanned());
        assertEquals(0, result.deleted());
        assertEquals(1, result.preserved());
        assertEquals(0, result.failures());

        assertTrue(Files.isSymbolicLink(link));
        assertEquals("protected", Files.readString(external));
        verifyNoInteractions(jdbc);
    }

    @Test
    void recordsDatabaseLookupFailuresWithoutDeletingOrHidingTheStagedFile() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path staged = Files.writeString(staging.resolve("105.pending"), "preserve-on-db-error");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(105L)))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("database unavailable"));

        BackupQuarantineStagedFileCleaner.CleanupResult result =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager()).cleanupCommittedStagedFiles();

        assertEquals(1, result.scanned());
        assertEquals(0, result.deleted());
        assertEquals(0, result.preserved());
        assertEquals(1, result.failures());
        assertTrue(Files.exists(staged));
    }

    @Test
    void twoIndependentCleanersRacingForOneCommittedFileDeleteItExactlyOnce() throws Exception {
        Path staging = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path staged = Files.writeString(staging.resolve("106.pending"), "committed-once");
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CountDownLatch bothLookupsStarted = new CountDownLatch(2);
        CountDownLatch allowLookupsToFinish = new CountDownLatch(1);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(106L))).thenAnswer(invocation -> {
            bothLookupsStarted.countDown();
            if (!allowLookupsToFinish.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out synchronizing concurrent cleaner instances");
            }
            return true;
        });
        when(jdbc.queryForObject(contains("SELECT verified_sha256"), eq(String.class), eq(106L)))
                .thenReturn(sha256("committed-once"));
        when(jdbc.queryForObject(contains("SELECT verified_size_bytes"), eq(Long.class), eq(106L)))
                .thenReturn(14L);

        BackupQuarantineStagedFileCleaner firstInstance =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager());
        BackupQuarantineStagedFileCleaner secondInstance =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString(), transactionManager());
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<BackupQuarantineStagedFileCleaner.CleanupResult> first =
                    workers.submit(firstInstance::cleanupCommittedStagedFiles);
            Future<BackupQuarantineStagedFileCleaner.CleanupResult> second =
                    workers.submit(secondInstance::cleanupCommittedStagedFiles);
            assertTrue(bothLookupsStarted.await(5, TimeUnit.SECONDS),
                    "both independent cleaner instances must reach the database check");
            allowLookupsToFinish.countDown();

            var firstResult = first.get(5, TimeUnit.SECONDS);
            var secondResult = second.get(5, TimeUnit.SECONDS);
            assertEquals(2, firstResult.scanned() + secondResult.scanned());
            assertEquals(1, firstResult.deleted() + secondResult.deleted(),
                    "Files.deleteIfExists must ensure only one instance reports a deletion");
            assertEquals(1, firstResult.preserved() + secondResult.preserved(),
                    "the losing cleanup race must be recorded as already absent");
            assertEquals(0, firstResult.failures() + secondResult.failures());
            assertFalse(Files.exists(staged));
        } finally {
            allowLookupsToFinish.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void strictFileNameParserRejectsMalformedAndOverflowingExecutionIds() {
        assertEquals(101L, BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("101.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("0.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("../101.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName("101.pending.bak"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName(
                "999999999999999999999999.pending"));
        assertNull(BackupQuarantineStagedFileCleaner.executionIdFromStagedFileName(null));
    }

    private static PlatformTransactionManager transactionManager() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        return manager;
    }

    private static String sha256(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
