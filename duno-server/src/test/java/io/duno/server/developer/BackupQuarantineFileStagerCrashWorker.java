package io.duno.server.developer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/** Child JVM used to hard-stop immediately after the production staging operation. */
public final class BackupQuarantineFileStagerCrashWorker {
    private BackupQuarantineFileStagerCrashWorker() { }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "postgres-holder".equals(args[0])) {
            holdPostgresDeletionLockAndStageFile(args);
            return;
        }
        if (args.length > 0 && "postgres-probe".equals(args[0])) {
            probePostgresDeletionLock(args);
            return;
        }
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

    private static void holdPostgresDeletionLockAndStageFile(String[] args) throws Exception {
        Path root = Path.of(args[1]);
        Path source = Path.of(args[2]);
        long executionId = Long.parseLong(args[3]);
        String jdbcUrl = args[4];
        String username = args[5];
        String password = args[6];
        Path readyFile = Path.of(args[7]);
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password)) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET application_name = 'duno-quarantine-crash-holder'");
            }
            acquireDeletionLock(connection, executionId);
            new BackupQuarantineFileStager(root).stage(source, executionId);
            long backendPid;
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT pg_backend_pid()")) {
                if (!rows.next()) throw new IllegalStateException("Could not identify PostgreSQL backend");
                backendPid = rows.getLong(1);
            }
            Path readyTemporary = readyFile.resolveSibling(readyFile.getFileName() + ".tmp");
            Files.writeString(readyTemporary, Long.toString(backendPid));
            Files.move(readyTemporary, readyFile, StandardCopyOption.ATOMIC_MOVE);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT pg_sleep(120)");
            }
        }
    }

    private static void probePostgresDeletionLock(String[] args) throws Exception {
        String jdbcUrl = args[1];
        String username = args[2];
        String password = args[3];
        long executionId = Long.parseLong(args[4]);
        Path resultFile = Path.of(args[5]);
        try (Connection connection = DriverManager.getConnection(jdbcUrl, username, password)) {
            boolean acquired;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_try_advisory_lock((1146441807::bigint << 32) | (?::bigint & 4294967295))")) {
                statement.setLong(1, executionId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) throw new IllegalStateException("Advisory lock probe returned no row");
                    acquired = rows.getBoolean(1);
                }
            }
            if (acquired) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT pg_advisory_unlock((1146441807::bigint << 32) | (?::bigint & 4294967295))")) {
                    statement.setLong(1, executionId);
                    statement.execute();
                }
            }
            Files.writeString(resultFile, Boolean.toString(acquired));
        }
    }

    private static void acquireDeletionLock(Connection connection, long executionId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_lock((1146441807::bigint << 32) | (?::bigint & 4294967295))")) {
            statement.setLong(1, executionId);
            statement.execute();
        }
    }
}
