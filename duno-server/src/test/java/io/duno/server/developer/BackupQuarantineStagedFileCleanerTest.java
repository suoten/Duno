package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupQuarantineStagedFileCleanerTest {
    @TempDir
    Path root;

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

        BackupQuarantineStagedFileCleaner.CleanupResult result =
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString()).cleanupCommittedStagedFiles();

        assertEquals(4, result.scanned());
        assertEquals(1, result.deleted());
        assertEquals(3, result.preserved());
        assertEquals(0, result.failures());
        assertFalse(Files.exists(committed));
        assertTrue(Files.exists(failed));
        assertTrue(Files.exists(unknown));
        assertTrue(Files.exists(malformed));
        verify(jdbc, times(3)).queryForObject(anyString(), eq(Boolean.class), anyLong());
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
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString()).cleanupCommittedStagedFiles();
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
                new BackupQuarantineStagedFileCleaner(jdbc, root.toString()).cleanupCommittedStagedFiles();

        assertEquals(1, result.scanned());
        assertEquals(0, result.deleted());
        assertEquals(0, result.preserved());
        assertEquals(1, result.failures());
        assertTrue(Files.exists(staged));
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
}
