package io.duno.server.developer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class PostgresBackupSnapshotService {
    private static final Pattern SNAPSHOT_ID = Pattern.compile("[0-9A-Fa-f-]+");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSource dataSource;
    private final PostgresTableDigestService tableDigests;
    @Value("${duno.backup.snapshot-max-idle:PT2H5M}")
    private Duration snapshotMaxIdle = Duration.ofMinutes(125);

    public PostgresBackupSnapshotService(DataSource dataSource, PostgresTableDigestService tableDigests) {
        this.dataSource = dataSource;
        this.tableDigests = tableDigests;
    }

    public SnapshotSession capture() throws SQLException {
        return capture("duno-backup-snapshot");
    }

    public SnapshotSession capture(String applicationName) throws SQLException {
        validateSnapshotMaxIdle();
        if (applicationName == null || !applicationName.matches("[a-zA-Z0-9_-]{1,63}"))
            throw new IllegalArgumentException("PostgreSQL snapshot application name is invalid");
        Connection connection = dataSource.getConnection();
        try {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            String snapshotId;
            Instant capturedAt;
            String migrationVersion;
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("""
                         SELECT pg_export_snapshot(), transaction_timestamp(),
                                (SELECT version FROM public.flyway_schema_history
                                  WHERE success = TRUE AND version IS NOT NULL
                                  ORDER BY installed_rank DESC LIMIT 1)
                         """)) {
                if (!rows.next()) throw new SQLException("Could not export PostgreSQL backup snapshot");
                snapshotId = rows.getString(1);
                capturedAt = rows.getTimestamp(2).toInstant();
                migrationVersion = rows.getString(3);
            }
            if (snapshotId == null || !SNAPSHOT_ID.matcher(snapshotId).matches())
                throw new SQLException("PostgreSQL returned an invalid exported snapshot identifier");
            if (migrationVersion == null || migrationVersion.isBlank())
                throw new SQLException("No successful Flyway migration version is available for backup baseline");
            try (Statement settings = connection.createStatement()) {
                settings.execute("SET LOCAL application_name = '" + applicationName + "'");
                settings.execute("SET LOCAL idle_in_transaction_session_timeout = '"
                        + snapshotMaxIdle.toMillis() + "ms'");
            }
            tableDigests.normalizeSession(connection);
            Map<String, Long> counts = new LinkedHashMap<>();
            Map<String, String> hashes = new LinkedHashMap<>();
            for (String table : PostgresRestoreValidationService.REQUIRED_TABLES) {
                PostgresTableDigestService.TableDigest tableDigest = tableDigests.digest(connection, table);
                counts.put(table, tableDigest.rowCount());
                hashes.put(table, tableDigest.sha256());
            }
            var manifest = JSON.createObjectNode();
            manifest.put("formatVersion", 2);
            manifest.put("capturedAt", capturedAt.toString());
            manifest.put("migrationVersion", migrationVersion);
            var tableCounts = manifest.putObject("tableRowCounts");
            counts.forEach(tableCounts::put);
            var tableHashes = manifest.putObject("tableRowSha256");
            hashes.forEach(tableHashes::put);
            return new SnapshotSession(connection, snapshotId, capturedAt, JSON.writeValueAsString(manifest));
        } catch (Exception failure) {
            try { connection.rollback(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            try { connection.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof SQLException sql) throw sql;
            throw new SQLException("Could not capture a consistent PostgreSQL business baseline", failure);
        }
    }

    /** Ensures the exported snapshot remains available for the full pg_dump timeout plus cleanup margin. */
    public void validateForBackupTimeout(Duration backupTimeout) {
        validateSnapshotMaxIdle();
        if (backupTimeout == null || backupTimeout.isZero() || backupTimeout.isNegative())
            throw new IllegalStateException("DUNO_BACKUP_EXECUTION_TIMEOUT must be positive");
        Duration required;
        try { required = backupTimeout.plus(Duration.ofMinutes(5)); }
        catch (ArithmeticException overflow) {
            throw new IllegalStateException("DUNO_BACKUP_EXECUTION_TIMEOUT is too large", overflow);
        }
        if (snapshotMaxIdle.compareTo(required) < 0)
            throw new IllegalStateException("DUNO_BACKUP_SNAPSHOT_MAX_IDLE must be at least PT5M longer than DUNO_BACKUP_EXECUTION_TIMEOUT");
    }

    private void validateSnapshotMaxIdle() {
        if (snapshotMaxIdle == null || snapshotMaxIdle.compareTo(Duration.ofMinutes(1)) < 0
                || snapshotMaxIdle.compareTo(Duration.ofHours(24)) > 0)
            throw new IllegalStateException("DUNO_BACKUP_SNAPSHOT_MAX_IDLE must be between PT1M and PT24H");
    }

    public static final class SnapshotSession implements AutoCloseable {
        private final Connection connection;
        private final String snapshotId;
        private final Instant capturedAt;
        private final String manifestJson;
        SnapshotSession(Connection connection, String snapshotId, Instant capturedAt, String manifestJson) {
            this.connection = connection;
            this.snapshotId = snapshotId;
            this.capturedAt = capturedAt;
            this.manifestJson = manifestJson;
        }
        public String snapshotId() { return snapshotId; }
        public String manifestJson() { return manifestJson; }
        public Instant capturedAt() { return capturedAt; }
        public Duration age() { return Duration.between(capturedAt, Instant.now()); }
        @Override public void close() throws SQLException {
            if (connection == null) return;
            try { connection.rollback(); } finally { connection.close(); }
        }
    }
}