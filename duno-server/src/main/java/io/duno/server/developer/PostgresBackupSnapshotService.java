package io.duno.server.developer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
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

    public PostgresBackupSnapshotService(DataSource dataSource) { this.dataSource = dataSource; }

    public SnapshotSession capture() throws SQLException {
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
            Map<String, Long> counts = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement()) {
                for (String table : PostgresRestoreValidationService.REQUIRED_TABLES) {
                    try (ResultSet rows = statement.executeQuery(
                            "SELECT count(*) FROM public.\"" + table + "\"")) {
                        if (!rows.next()) throw new SQLException("Could not count required business table " + table);
                        counts.put(table, rows.getLong(1));
                    }
                }
            }
            var manifest = JSON.createObjectNode();
            manifest.put("formatVersion", 1);
            manifest.put("capturedAt", capturedAt.toString());
            manifest.put("migrationVersion", migrationVersion);
            var tableCounts = manifest.putObject("tableRowCounts");
            counts.forEach(tableCounts::put);
            return new SnapshotSession(connection, snapshotId, JSON.writeValueAsString(manifest));
        } catch (Exception failure) {
            try { connection.rollback(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            try { connection.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof SQLException sql) throw sql;
            throw new SQLException("Could not capture a consistent PostgreSQL business baseline", failure);
        }
    }

    public static final class SnapshotSession implements AutoCloseable {
        private final Connection connection;
        private final String snapshotId;
        private final String manifestJson;
        SnapshotSession(Connection connection, String snapshotId, String manifestJson) {
            this.connection = connection;
            this.snapshotId = snapshotId;
            this.manifestJson = manifestJson;
        }
        public String snapshotId() { return snapshotId; }
        public String manifestJson() { return manifestJson; }
        @Override public void close() throws SQLException {
            if (connection == null) return;
            try { connection.rollback(); } finally { connection.close(); }
        }
    }
}