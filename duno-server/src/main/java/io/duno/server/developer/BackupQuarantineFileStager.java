package io.duno.server.developer;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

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
        try {
            Manifest manifest = manifest(source);
            return stage(source, executionId, manifest.sha256(), manifest.sizeBytes());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA-256 is unavailable; refusing quarantine staging", unavailable);
        }
    }

    /**
     * Revalidates the immutable database manifest before no-replace hard-link publication and again
     * at the deterministic staged path. A changed/replaced source is never treated as deletable.
     * If the post-publication check fails, both names are deliberately retained for manual recovery.
     */
    Path stage(Path source, long executionId, String expectedSha256, long expectedSizeBytes)
            throws IOException, NoSuchAlgorithmException {
        if (executionId < 1 || expectedSizeBytes < 1 || expectedSha256 == null
                || !expectedSha256.matches("(?i)[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid quarantine deletion manifest");
        }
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
        if (!matches(normalizedSource, expectedSha256, expectedSizeBytes)) {
            throw new IOException("quarantine source no longer matches the approved SHA-256 and size manifest");
        }
        Path target = stagedPath(staging, executionId);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("staged deletion target already exists");
        }
        // Publish with an atomic no-replace hard link. A competing file can never be
        // overwritten as it could be with ATOMIC_MOVE on some file systems.
        Files.createLink(target, normalizedSource);
        if (Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || !Files.isSameFile(normalizedSource, target)
                || !matches(target, expectedSha256, expectedSizeBytes)) {
            // Keep both names as evidence. Reconciliation will distinguish a same-file
            // interrupted publication from two independent/ambiguous copies.
            throw new IOException("hard-link staged quarantine file no longer matches the approved manifest");
        }
        // Only unlink the original name after proving that it still identifies the
        // exact staged file. If the process exits before this unlink, recovery can
        // safely restore the original name from the same inode.
        Files.delete(normalizedSource);
        return target;
    }

    private static Manifest manifest(Path file) throws IOException, NoSuchAlgorithmException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("quarantine source is not a regular file");
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return new Manifest(HexFormat.of().formatHex(digest.digest()), Files.size(file));
    }

    private record Manifest(String sha256, long sizeBytes) { }

    Path restore(long executionId, String relativePath, String expectedSha256, long expectedSizeBytes)
            throws IOException, NoSuchAlgorithmException {
        if (executionId < 1 || expectedSizeBytes < 0 || expectedSha256 == null
                || !expectedSha256.matches("(?i)[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid staged restore manifest");
        }
        Path root = configuredRoot.toRealPath();
        Path quarantine = root.resolve(QUARANTINE_DIRECTORY);
        if (Files.isSymbolicLink(quarantine)
                || !Files.isDirectory(quarantine, LinkOption.NOFOLLOW_LINKS)
                || !quarantine.toRealPath().equals(quarantine)) {
            throw new IOException("quarantine directory is missing or unsafe");
        }
        if (relativePath == null || relativePath.indexOf('\\') >= 0) {
            throw new IOException("quarantine restore path is unsafe");
        }
        Path relative = Path.of(relativePath);
        if (relative.isAbsolute() || relative.getNameCount() != 2
                || !QUARANTINE_DIRECTORY.equals(relative.getName(0).toString())) {
            throw new IOException("quarantine restore path is outside the managed directory");
        }
        Path destination = root.resolve(relative).normalize();
        if (!destination.startsWith(quarantine) || !destination.getParent().equals(quarantine)) {
            throw new IOException("quarantine restore path is outside the managed directory");
        }
        Path staging = stagingDirectory(root, false);
        Path staged = stagedPath(staging, executionId);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(destination) || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                    || !matches(destination, expectedSha256, expectedSizeBytes)) {
                throw new IOException("quarantine restore destination already exists or does not match manifest");
            }
            if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(staged) || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isSameFile(destination, staged)
                        || !matches(staged, expectedSha256, expectedSizeBytes)) {
                    throw new IOException("both staged and original quarantine files exist; manual investigation required");
                }
                // A previous restore may have atomically linked the destination and crashed
                // before unlinking the staging name. Complete that exact same-file operation.
                Files.delete(staged);
            }
            return destination;
        }
        if (!Files.exists(staged, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(staged)
                || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)
                || !matches(staged, expectedSha256, expectedSizeBytes)) {
            throw new IOException("staged quarantine file is missing, unsafe, or does not match manifest");
        }
        if (!Files.getFileStore(staged).equals(Files.getFileStore(quarantine))) {
            throw new IOException("quarantine restore must remain on the same filesystem");
        }
        // createLink is an atomic, no-replace publication: unlike ATOMIC_MOVE, it cannot
        // silently replace a destination created by a competing process. If the process
        // crashes after link creation, the next restore recognizes the two names as one file.
        Files.createLink(destination, staged);
        if (Files.isSymbolicLink(destination)
                || !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                || !Files.isSameFile(destination, staged)
                || !matches(destination, expectedSha256, expectedSizeBytes)) {
            throw new IOException("restored quarantine destination failed post-publication verification");
        }
        Files.delete(staged);
        return destination;
    }

    private static boolean matches(Path file, String expectedSha256, long expectedSizeBytes)
            throws IOException, NoSuchAlgorithmException {
        if (Files.size(file) != expectedSizeBytes) return false;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(expectedSha256);
    }

    Path stagedPath(long executionId) throws IOException {
        if (executionId < 1) throw new IllegalArgumentException("executionId must be positive");
        Path root = configuredRoot.toRealPath();
        Path staging = stagingDirectory(root, false);
        return stagedPath(staging, executionId);
    }

    Path stagingDirectoryPath() throws IOException {
        Path root = configuredRoot.toRealPath();
        return stagingDirectory(root, false);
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
