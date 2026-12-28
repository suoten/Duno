package io.duno.server.developer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class BackupArtifactVerificationServiceTest {
    @TempDir Path root;

    @Test
    void resolvesOnlyFilesInsideConfiguredRoot() throws Exception {
        Path file = root.resolve("daily/backup.dump");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "backup-data");
        assertEquals(file.toRealPath(), BackupArtifactVerificationService.resolveTarget(
                root.toRealPath(), "daily/backup.dump"));
    }

    @Test
    void rejectsTraversalAndAbsoluteReferences() throws Exception {
        Path outside = root.getParent().resolve("outside.dump");
        assertThrows(IllegalArgumentException.class, () ->
                BackupArtifactVerificationService.resolveTarget(root.toRealPath(), "../outside.dump"));
        assertThrows(IllegalArgumentException.class, () ->
                BackupArtifactVerificationService.resolveTarget(root.toRealPath(), outside.toString()));
    }

    @Test
    void rejectsSymlinksThatEscapeStorageRoot() throws Exception {
        Path outside = root.getParent().resolve("outside-backup.dump");
        Files.writeString(outside, "not-inside");
        Path link = root.resolve("escape.dump");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            return;
        }
        assertThrows(IllegalArgumentException.class, () ->
                BackupArtifactVerificationService.resolveTarget(root.toRealPath(), "escape.dump"));
    }

    @Test
    void rejectsDirectoriesAsBackupArtifacts() throws Exception {
        assertThrows(IllegalArgumentException.class, () ->
                BackupArtifactVerificationService.resolveTarget(root.toRealPath(), "."));
    }
}
