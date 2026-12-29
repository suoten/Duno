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

    int cleanupCommittedStagedFiles() {
        if (storageRoot == null || storageRoot.isBlank()) return 0;
        BackupQuarantineFileStager stager =
                new BackupQuarantineFileStager(Path.of(storageRoot));
        AtomicInteger deleted = new AtomicInteger();
        try {
            Path stagingDirectory = stager.stagingDirectoryPath();
            if (Files.notExists(stagingDirectory, LinkOption.NOFOLLOW_LINKS)) return 0;
            try (Stream<Path> stagedFiles = Files.list(stagingDirectory)) {
                stagedFiles.forEach(staged -> {
                    Long executionId = executionIdFromStagedFileName(staged.getFileName().toString());
                    if (executionId == null) return;
                    try {
                        if (Files.isSymbolicLink(staged)
                                || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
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
                        if (Boolean.TRUE.equals(committed) && Files.deleteIfExists(staged)) {
                            deleted.incrementAndGet();
                        }
                    } catch (IOException | RuntimeException unavailable) {
                        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                                "Could not reconcile committed quarantine staging file; executionId={0}",
                                executionId);
                    }
                });
            }
        } catch (IOException | RuntimeException unavailable) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Could not enumerate committed quarantine staging directory; next reconciliation will retry",
                    unavailable);
        }
        return deleted.get();
    }

    static Long executionIdFromStagedFileName(String fileName) {
        if (fileName == null || !fileName.matches("[1-9][0-9]*\\.pending")) return null;
        try {
            return Long.parseLong(fileName.substring(0, fileName.length() - ".pending".length()));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
