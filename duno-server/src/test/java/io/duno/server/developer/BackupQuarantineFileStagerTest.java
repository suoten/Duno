package io.duno.server.developer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BackupQuarantineFileStagerTest {
    @TempDir
    Path root;

    @BeforeEach
    void createQuarantineDirectory() throws IOException {
        Files.createDirectories(root.resolve(".duno-quarantine"));
    }

    private BackupQuarantineFileStager stager() throws IOException {
        Files.createDirectories(root.resolve(".duno-quarantine"));
        return new BackupQuarantineFileStager(root);
    }

    @Test
    void atomicallyMovesQuarantineFileToDeterministicExecutionPath() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "approved backup content");

        Path staged = stager().stage(source, 42);

        assertEquals(root.resolve(".duno-quarantine-pending/42.pending"), staged);
        assertFalse(Files.exists(source));
        assertEquals("approved backup content", Files.readString(staged));
    }

    @Test
    void stagedFileCanBeDiscoveredAfterSimulatedProcessRestart() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "recoverable after crash");
        BackupQuarantineFileStager worker = stager();
        Path staged = worker.stage(source, 77);

        // A new stager instance represents a fresh process after the DB transaction was interrupted.
        BackupQuarantineFileStager restartedWorker = new BackupQuarantineFileStager(root);
        Path recovered = restartedWorker.stagedPath(77);
        assertEquals(staged, recovered);
        assertEquals("recoverable after crash", Files.readString(recovered));
        assertFalse(Files.exists(source));
    }

    @Test
    void refusesToOverwriteAnExistingStagedExecutionFile() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "approved backup content");
        BackupQuarantineFileStager stager = stager();
        Path target = root.resolve(".duno-quarantine-pending/42.pending");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "pre-existing content");

        assertThrows(IOException.class, () -> stager.stage(source, 42));
        assertTrue(Files.exists(source));
        assertEquals("pre-existing content", Files.readString(target));
    }

    @Test
    void refusesFilesOutsideManagedQuarantineDirectory() throws Exception {
        Path outside = root.resolve("outside.dump");
        Files.writeString(outside, "content");

        assertThrows(IOException.class, () -> stager().stage(outside, 42));
        assertTrue(Files.exists(outside));
    }

    @Test
    void refusesSymbolicLinkStagingDirectoryWithoutTouchingExternalFiles() throws Exception {
        Path external = root.resolve("external");
        Files.createDirectories(external);
        Path protectedFile = external.resolve("99.pending");
        Files.writeString(protectedFile, "must survive");
        Path stagingLink = root.resolve(".duno-quarantine-pending");
        try {
            Files.createSymbolicLink(stagingLink, external);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("symbolic links are unavailable on this filesystem");
        }
        BackupQuarantineFileStager stager = stager();
        assertThrows(IOException.class, () -> stager.stagedPath(99));
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "content");
        assertThrows(IOException.class, () -> stager.stage(source, 100));
        assertEquals("must survive", Files.readString(protectedFile));
        assertTrue(Files.exists(source));
    }

    @Test
    void rejectsNonPositiveExecutionIds() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "content");
        assertThrows(IllegalArgumentException.class, () -> stager().stage(source, 0));
        assertTrue(Files.exists(source));
    }
}
