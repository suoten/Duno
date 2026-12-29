package io.duno.server.developer;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Removes only deterministic staged files whose matching database execution committed SUCCEEDED.
 * Unknown, failed, malformed, and unsafe entries are retained for manual investigation.
 */
final class BackupQuarantineStagedFileCleaner {
    private final JdbcTemplate jdbc;
    private final String storageRoot;

    BackupQuarantineStagedFileCleaner(JdbcTemplate jdbc, String storageRoot) {
        this.jdbc = jdbc;
        this.storageRoot = storageRoot;
    }

    CleanupResult cleanupCommittedStagedFiles() {
        if (storageRoot == null || storageRoot.isBlank()) return new CleanupResult(0, 0, 0, 0);
        BackupQuarantineFileStager stager =
                new BackupQuarantineFileStager(Path.of(storageRoot));
        AtomicInteger scanned = new AtomicInteger();
        AtomicInteger deleted = new AtomicInteger();
        AtomicInteger preserved = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        try {
            Path stagingDirectory = stager.stagingDirectoryPath();
            if (Files.notExists(stagingDirectory, LinkOption.NOFOLLOW_LINKS)) {
                return new CleanupResult(0, 0, 0, 0);
            }
            try (Stream<Path> stagedFiles = Files.list(stagingDirectory)) {
                stagedFiles.forEach(staged -> {
                    scanned.incrementAndGet();
                    Long executionId = executionIdFromStagedFileName(staged.getFileName().toString());
                    if (executionId == null) {
                        preserved.incrementAndGet();
                        return;
                    }
                    try {
                        if (Files.isSymbolicLink(staged)
                                || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
                            preserved.incrementAndGet();
                            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                                    "Quarantine staging entry is not a regular file; executionId={0}", executionId);
                            return;
                        }
                        Boolean committed = jdbc.queryForObject("""
                            SELECT EXISTS (
                                SELECT 1 FROM duno_backup_quarantine_deletion_execution
                                 WHERE id = ? AND status = 'SUCCEEDED'
                            )
                            """, Boolean.class, executionId);
                        if (Boolean.TRUE.equals(committed)) {
                            if (Files.deleteIfExists(staged)) deleted.incrementAndGet();
                            else preserved.incrementAndGet();
                        } else {
                            preserved.incrementAndGet();
                        }
                    } catch (IOException | RuntimeException unavailable) {
                        failures.incrementAndGet();
                        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                                "Could not reconcile committed quarantine staging file; executionId={0}",
                                executionId);
                    }
                });
            }
        } catch (IOException | RuntimeException unavailable) {
            failures.incrementAndGet();
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not enumerate committed quarantine staging directory; next reconciliation will retry",
                    unavailable);
        }
        return new CleanupResult(scanned.get(), deleted.get(), preserved.get(), failures.get());
    }

    record CleanupResult(int scanned, int deleted, int preserved, int failures) { }

    static Long executionIdFromStagedFileName(String fileName) {
        if (fileName == null || !fileName.matches("[1-9][0-9]*\\.pending")) return null;
        try {
            return Long.parseLong(fileName.substring(0, fileName.length() - ".pending".length()));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
