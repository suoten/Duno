package io.duno.server.developer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Moves an approved quarantine file into a deterministic same-filesystem staging area.
 * The execution id makes the staged file discoverable after a process crash.
 */
final class BackupQuarantineFileStager {
    static final String STAGING_DIRECTORY = ".duno-quarantine-pending";
    private static final String QUARANTINE_DIRECTORY = ".duno-quarantine";
    private final Path configuredRoot;

    BackupQuarantineFileStager(Path configuredRoot) {
        this.configuredRoot = configuredRoot;
    }

    Path stage(Path source, long executionId) throws IOException {
        if (executionId < 1) throw new IllegalArgumentException("executionId must be positive");
        Path root = configuredRoot.toRealPath();
        Path quarantine = root.resolve(QUARANTINE_DIRECTORY);
        if (Files.isSymbolicLink(quarantine)
                || !Files.isDirectory(quarantine, LinkOption.NOFOLLOW_LINKS)
                || !quarantine.toRealPath().equals(quarantine)) {
            throw new IOException("quarantine directory is missing or unsafe");
        }
        Path normalizedSource = source.toAbsolutePath().normalize();
        if (!normalizedSource.startsWith(quarantine)
                || Files.isSymbolicLink(normalizedSource)
                || !Files.isRegularFile(normalizedSource, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("source is outside the managed quarantine directory");
        }
        Path staging = stagingDirectory(root, true);
        if (!Files.getFileStore(normalizedSource).equals(Files.getFileStore(staging))) {
            throw new IOException("quarantine staging must be on the same filesystem");
        }
        Path target = stagedPath(staging, executionId);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("staged deletion target already exists");
        }
        // No copy/delete fallback: atomicity is a safety requirement.
        return Files.move(normalizedSource, target, StandardCopyOption.ATOMIC_MOVE);
    }

    Path stagedPath(long executionId) throws IOException {
        if (executionId < 1) throw new IllegalArgumentException("executionId must be positive");
        Path root = configuredRoot.toRealPath();
        Path staging = stagingDirectory(root, false);
        return stagedPath(staging, executionId);
    }

    private Path stagingDirectory(Path root, boolean create) throws IOException {
        Path staging = root.resolve(STAGING_DIRECTORY);
        if (create && Files.notExists(staging, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(staging);
        }
        if (Files.notExists(staging, LinkOption.NOFOLLOW_LINKS)) {
            return staging;
        }
        if (Files.isSymbolicLink(staging)
                || !Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)
                || !staging.toRealPath().equals(staging)) {
            throw new IOException("quarantine staging directory is unsafe");
        }
        return staging;
    }

    private static Path stagedPath(Path staging, long executionId) {
        return staging.resolve(executionId + ".pending");
    }
}
