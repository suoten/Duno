package io.duno.server.developer;

import java.nio.file.Path;

/** Child JVM used to hard-stop immediately after the production staging move. */
public final class BackupQuarantineFileStagerCrashWorker {
    private BackupQuarantineFileStagerCrashWorker() { }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path source = Path.of(args[1]);
        long executionId = Long.parseLong(args[2]);
        BackupQuarantineFileStager stager = new BackupQuarantineFileStager(root);
        if (args.length > 3 && "restore".equals(args[3])) {
            stager.restore(executionId, args[1], args[4], Long.parseLong(args[5]));
        } else {
            stager.stage(source, executionId);
        }
        Runtime.getRuntime().halt(73);
    }
}
