package io.duno.server.developer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Instant;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Removes only deterministic staged files whose matching database execution committed SUCCEEDED.
 * The per-execution transaction advisory lock is shared with deletion and manual review/restore.
 * Unknown, failed, malformed, busy, and unsafe entries are retained for manual investigation.
 */
final class BackupQuarantineStagedFileCleaner {
    private final JdbcTemplate jdbc;
    private final String storageRoot;
    private final TransactionTemplate transactions;

    BackupQuarantineStagedFileCleaner(JdbcTemplate jdbc, String storageRoot,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.storageRoot = storageRoot;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    CleanupResult cleanupCommittedStagedFiles() {
        if (storageRoot == null || storageRoot.isBlank()) return new CleanupResult(0, 0, 0, 0);
        BackupQuarantineFileStager stager = new BackupQuarantineFileStager(Path.of(storageRoot));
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
                        CleanupDisposition disposition = transactions.execute(status ->
                                cleanupOneUnderExecutionLock(staged, executionId));
                        if (disposition == CleanupDisposition.DELETED) deleted.incrementAndGet();
                        else preserved.incrementAndGet();
                    } catch (RuntimeException unavailable) {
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

    Inventory inventory() {
        if (storageRoot == null || storageRoot.isBlank()) {
            return new Inventory(false, 0, 0, 0, null, 0);
        }
        int total = 0;
        int malformed = 0;
        int unsafe = 0;
        Instant oldest = null;
        try {
            Path directory = new BackupQuarantineFileStager(Path.of(storageRoot)).stagingDirectoryPath();
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return new Inventory(true, 0, 0, 0, null, 0);
            }
            try (Stream<Path> entries = Files.list(directory)) {
                for (Path entry : entries.toList()) {
                    total++;
                    if (executionIdFromStagedFileName(entry.getFileName().toString()) == null) {
                        malformed++;
                    } else if (Files.isSymbolicLink(entry)
                            || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        unsafe++;
                    }
                    FileTime modified = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS);
                    Instant timestamp = modified.toInstant();
                    if (oldest == null || timestamp.isBefore(oldest)) oldest = timestamp;
                }
            }
            long age = oldest == null ? 0 : Math.max(0, Instant.now().toEpochMilli() - oldest.toEpochMilli());
            return new Inventory(true, total, malformed, unsafe, oldest, age);
        } catch (IOException | RuntimeException unavailable) {
            return new Inventory(false, total, malformed, unsafe, oldest, 0);
        }
    }

    record Inventory(boolean available, int totalEntries, int malformedEntries,
            int unsafeEntries, Instant oldestModifiedAt, long oldestAgeMillis) { }

    private CleanupDisposition cleanupOneUnderExecutionLock(Path staged, long executionId) {
        try {
            return cleanupOneUnderExecutionLockChecked(staged, executionId);
        } catch (java.nio.file.NoSuchFileException alreadyRemovedByAnotherInstance) {
            return CleanupDisposition.PRESERVED;
        } catch (IOException | NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("staged file could not be safely verified", unavailable);
        }
    }

    private CleanupDisposition cleanupOneUnderExecutionLockChecked(Path staged, long executionId)
            throws IOException, NoSuchAlgorithmException {
        if (Files.isSymbolicLink(staged)
                || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Quarantine staging entry is not a regular file; executionId={0}", executionId);
            return CleanupDisposition.PRESERVED;
        }

        Boolean locked = jdbc.queryForObject("""
            SELECT pg_try_advisory_xact_lock(
                (1146441807::bigint << 32) | (?::bigint & 4294967295))
            """, Boolean.class, executionId);
        if (!Boolean.TRUE.equals(locked)) return CleanupDisposition.PRESERVED;

        Boolean committed = jdbc.queryForObject("""
            SELECT EXISTS (
                SELECT 1 FROM duno_backup_quarantine_deletion_execution
                 WHERE id = ? AND status = 'SUCCEEDED'
            )
            """, Boolean.class, executionId);
        if (!Boolean.TRUE.equals(committed)) return CleanupDisposition.PRESERVED;

        String expectedSha256 = jdbc.queryForObject("""
            SELECT verified_sha256 FROM duno_backup_quarantine_deletion_execution
             WHERE id = ? AND status = 'SUCCEEDED'
            """, String.class, executionId);
        Long expectedSizeBytes = jdbc.queryForObject("""
            SELECT verified_size_bytes FROM duno_backup_quarantine_deletion_execution
             WHERE id = ? AND status = 'SUCCEEDED'
            """, Long.class, executionId);
        if (expectedSha256 == null || expectedSizeBytes == null || expectedSizeBytes < 0) {
            return CleanupDisposition.PRESERVED;
        }

        BasicFileAttributes before = Files.readAttributes(
                staged, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || !matches(staged, expectedSha256, expectedSizeBytes)) {
            return CleanupDisposition.PRESERVED;
        }
        BasicFileAttributes after = Files.readAttributes(
                staged, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameFileGeneration(before, after)
                || Files.isSymbolicLink(staged)
                || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
            return CleanupDisposition.PRESERVED;
        }
        return Files.deleteIfExists(staged) ? CleanupDisposition.DELETED : CleanupDisposition.PRESERVED;
    }

    private static boolean sameFileGeneration(BasicFileAttributes before, BasicFileAttributes after) {
        if (before.fileKey() != null && after.fileKey() != null) {
            return before.fileKey().equals(after.fileKey())
                    && before.size() == after.size()
                    && before.lastModifiedTime().equals(after.lastModifiedTime());
        }
        return before.size() == after.size()
                && before.creationTime().equals(after.creationTime())
                && before.lastModifiedTime().equals(after.lastModifiedTime());
    }

    private static boolean matches(Path file, String expectedSha256, long expectedSizeBytes)
            throws IOException, NoSuchAlgorithmException {
        if (expectedSizeBytes < 0 || Files.size(file) != expectedSizeBytes) return false;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(expectedSha256);
    }

    private enum CleanupDisposition { DELETED, PRESERVED }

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
