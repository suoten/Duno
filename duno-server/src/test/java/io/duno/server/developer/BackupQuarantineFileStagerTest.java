package io.duno.server.developer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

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
    void publishesVerifiedFileAtDeterministicNoReplaceStagingPath() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "approved backup content");

        Path staged = stager().stage(source, 42);

        assertEquals(root.resolve(".duno-quarantine-pending/42.pending"), staged);
        assertFalse(Files.exists(source));
        assertEquals("approved backup content", Files.readString(staged));
    }

    @Test
    void refusesToStageFileThatDoesNotMatchApprovedDigestAndSize() throws Exception {
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, "changed after approval");
        BackupQuarantineFileStager stager = stager();
        String wrongSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("original approved content".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        assertThrows(IOException.class, () -> stager.stage(source, 41, wrongSha,
                "original approved content".length()));
        assertTrue(Files.isRegularFile(source), "a manifest mismatch must not move the source");
        assertEquals("changed after approval", Files.readString(source));
        assertFalse(Files.exists(root.resolve(".duno-quarantine-pending/41.pending")));
    }

    @Test
    void validatesTheApprovedManifestAtTheDeterministicStagedPath() throws Exception {
        String content = "approved content";
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, content);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Path staged = stager().stage(source, 43, sha, content.length());

        assertEquals(root.resolve(".duno-quarantine-pending/43.pending"), staged);
        assertEquals(content, Files.readString(staged));
        assertFalse(Files.exists(source));
    }

    @Test
    void rejectsInvalidManifestBeforeMovingSource() throws Exception {
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, "approved backup content");

        assertThrows(IllegalArgumentException.class, () -> stager().stage(source, 44, "not-a-sha", 24));
        assertTrue(Files.exists(source));
        assertFalse(Files.exists(root.resolve(".duno-quarantine-pending/44.pending")));
    }

    @Test
    void stagedFileSurvivesHardJvmExitImmediatelyAfterProductionAtomicMove() throws Exception {
        String content = "survives a hard JVM exit";
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, content);
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java");
        Process worker = new ProcessBuilder(javaExecutable.toString(), "-cp", classpath,
                BackupQuarantineFileStagerCrashWorker.class.getName(), root.toString(), source.toString(), "93")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();

        assertTrue(worker.waitFor(10, TimeUnit.SECONDS), "crash worker must terminate promptly");
        assertEquals(73, worker.exitValue(), "worker must halt immediately after staging");
        Path staged = root.resolve(".duno-quarantine-pending/93.pending");
        assertFalse(Files.exists(source));
        assertTrue(Files.isRegularFile(staged));
        assertEquals(content, Files.readString(staged));
    }
    @Test
    void restoredFileSurvivesHardJvmExitAndRepeatedRestoreIsIdempotent() throws Exception {
        String content = "restored before an interrupted review commit";
        Path source = root.resolve(".duno-quarantine/restore-after-crash.dump");
        Files.writeString(source, content);
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 94);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java");
        Process worker = new ProcessBuilder(javaExecutable.toString(), "-cp", classpath,
                BackupQuarantineFileStagerCrashWorker.class.getName(), root.toString(),
                ".duno-quarantine/restore-after-crash.dump", "94", "restore", sha,
                Integer.toString(content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();

        assertTrue(worker.waitFor(10, TimeUnit.SECONDS), "restore crash worker must terminate promptly");
        assertEquals(73, worker.exitValue(), "worker must halt immediately after the production restore move");
        Path staged = root.resolve(".duno-quarantine-pending/94.pending");
        assertTrue(Files.isRegularFile(source));
        assertEquals(content, Files.readString(source));
        assertFalse(Files.exists(staged));

        // Simulate a reviewer retry after the file move committed but before its DB audit transaction.
        assertEquals(source, stager.restore(94, ".duno-quarantine/restore-after-crash.dump", sha,
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
        assertEquals(content, Files.readString(source));
    }

    @Test
    void completesInterruptedHardLinkRestoreWithoutTreatingIndependentCopiesAsSafe() throws Exception {
        String content = "same inode after atomic restore publication";
        Path source = root.resolve(".duno-quarantine/recover-link.dump");
        Files.writeString(source, content);
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 96);
        Path staged = root.resolve(".duno-quarantine-pending/96.pending");
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        // Simulate a crash after the atomic destination link was created but before the
        // staging link was removed.
        Files.createLink(source, staged);
        assertTrue(Files.isSameFile(source, staged));

        assertEquals(source, stager.restore(96, ".duno-quarantine/recover-link.dump", sha,
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length));
        assertTrue(Files.exists(source));
        assertFalse(Files.exists(staged));
        assertEquals(content, Files.readString(source));
    }

    @Test
    void restoresSafelyWhenStagePublicationWasInterruptedBeforeOriginalUnlink() throws Exception {
        String content = "same inode after interrupted staging publication";
        Path source = root.resolve(".duno-quarantine/interrupted-stage.dump");
        Files.writeString(source, content);
        Path stagingDirectory = Files.createDirectories(root.resolve(".duno-quarantine-pending"));
        Path staged = stagingDirectory.resolve("97.pending");
        Files.createLink(staged, source);
        assertTrue(Files.isSameFile(source, staged));
        assertEquals("STAGED",
                BackupQuarantineDeletionExecutionService.classifyRecoveryLocation(
                        true, true, Files.isSameFile(source, staged)),
                "reconciliation must recognize an interrupted hard-link staging publication");

        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        Path restored = stager().restore(97, ".duno-quarantine/interrupted-stage.dump", sha,
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);

        assertEquals(source, restored);
        assertTrue(Files.isRegularFile(source));
        assertFalse(Files.exists(staged), "only the redundant staging name may be removed");
        assertEquals(content, Files.readString(source));
    }

    @Test
    void refusesRestoreWhenOriginalAndStagedCopiesBothExist() throws Exception {
        String content = "preserve both copies";
        Path source = root.resolve(".duno-quarantine/ambiguous.dump");
        Files.writeString(source, content);
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 95);
        Path staged = root.resolve(".duno-quarantine-pending/95.pending");
        Files.writeString(source, content);

        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> stager.restore(95,
                ".duno-quarantine/ambiguous.dump", sha, content.length()));
        assertEquals(content, Files.readString(source));
        assertEquals(content, Files.readString(staged));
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
    void restoresMatchingStagedFileAtomicallyToOriginalQuarantinePath() throws Exception {
        String content = "recoverable staged backup";
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, content);
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 88);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        Path restored = stager.restore(88, ".duno-quarantine/backup.dump", sha,
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);

        assertEquals(source, restored);
        assertEquals(content, Files.readString(source));
        assertFalse(Files.exists(root.resolve(".duno-quarantine-pending/88.pending")));
    }

    @Test
    void refusesRestoreWhenStagedFileDoesNotMatchManifest() throws Exception {
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, "original");
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 89);

        assertThrows(IOException.class, () -> stager.restore(89,
                ".duno-quarantine/backup.dump", "0".repeat(64), 8));
        assertFalse(Files.exists(source));
        assertTrue(Files.exists(root.resolve(".duno-quarantine-pending/89.pending")));
    }

    @Test
    void refusesRestoreWhenOriginalDestinationIsOccupied() throws Exception {
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, "staged content");
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 90);
        Files.writeString(source, "unrelated replacement");

        assertThrows(IOException.class, () -> stager.restore(90,
                ".duno-quarantine/backup.dump", "0".repeat(64), 14));
        assertEquals("unrelated replacement", Files.readString(source));
        assertTrue(Files.exists(root.resolve(".duno-quarantine-pending/90.pending")));
    }

    @Test
    void restoreIsIdempotentAfterMoveSucceededButReviewCommitWasInterrupted() throws Exception {
        String content = "already restored";
        Path source = root.resolve(".duno-quarantine/backup.dump");
        Files.writeString(source, content);
        BackupQuarantineFileStager stager = stager();
        stager.stage(source, 91);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        stager.restore(91, ".duno-quarantine/backup.dump", sha, content.length());

        Path repeated = stager.restore(91, ".duno-quarantine/backup.dump", sha, content.length());
        assertEquals(source, repeated);
        assertEquals(content, Files.readString(source));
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
    void exposesOnlyValidatedStagingDirectoryForReconciliation() throws Exception {
        BackupQuarantineFileStager stager = stager();
        assertEquals(root.resolve(".duno-quarantine-pending"), stager.stagingDirectoryPath());
        Path external = root.resolve("external-staging");
        Files.createDirectories(external);
        try {
            Files.createSymbolicLink(root.resolve(".duno-quarantine-pending"), external);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            org.junit.jupiter.api.Assumptions.abort("symbolic links are unavailable on this filesystem");
        }
        assertThrows(IOException.class, stager::stagingDirectoryPath);
    }

    @Test
    void rejectsNonPositiveExecutionIds() throws Exception {
        Path source = root.resolve(".duno-quarantine").resolve("backup.dump");
        Files.writeString(source, "content");
        assertThrows(IllegalArgumentException.class, () -> stager().stage(source, 0));
        assertTrue(Files.exists(source));
    }
}
