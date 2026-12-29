package io.duno.server.developer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Computes a deterministic, streaming SHA-256 digest over canonical JSONB rows.
 * Rows are ordered by the table primary key; tables without a primary key use
 * their canonical JSONB representation as a stable ordering key.
 */
@Component
public class PostgresTableDigestService {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    @Value("${duno.backup.digest-fetch-size:1000}")
    private int fetchSize = 1000;
    @Value("${duno.backup.digest-timeout-seconds:1800}")
    private int timeoutSeconds = 1800;

    public void normalizeSession(Connection connection) throws SQLException {
        validateConfiguration();
        requireStreamingTransaction(connection);
        try (var statement = connection.createStatement()) {
            statement.execute("SET LOCAL TIME ZONE 'UTC'");
            statement.execute("SET LOCAL DateStyle TO 'ISO, YMD'");
            statement.execute("SET LOCAL bytea_output = 'hex'");
            statement.execute("SET LOCAL IntervalStyle = 'postgres'");
            statement.execute("SET LOCAL extra_float_digits = 3");
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT set_config('statement_timeout', ?, true)")) {
            statement.setString(1, timeoutSeconds * 1000L + "ms");
            statement.execute();
        }
    }

    public TableDigest digest(Connection connection, String table) throws SQLException {
        if (table == null || !IDENTIFIER.matcher(table).matches())
            throw new IllegalArgumentException("Invalid Duno table identifier");
        validateConfiguration();
        requireStreamingTransaction(connection);
        List<String> primaryKey = primaryKeyColumns(connection, table);
        String orderBy = primaryKey.isEmpty() ? "to_jsonb(t)::text"
                : primaryKey.stream().map(column -> "t.\"" + column.replace("\"", "\"\"") + "\"")
                        .collect(java.util.stream.Collectors.joining(", "));
        String sql = "SELECT to_jsonb(t)::text FROM public.\"" + table + "\" t ORDER BY " + orderBy;
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        update(digest, "duno-table-digest-v1");
        update(digest, table);
        long rowCount = 0;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setFetchSize(fetchSize);
            statement.setQueryTimeout(timeoutSeconds);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String json = rows.getString(1);
                    if (json == null) throw new SQLException("Canonical table row unexpectedly serialized as null");
                    update(digest, json);
                    rowCount++;
                }
            }
        }
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(rowCount).array());
        return new TableDigest(rowCount, HexFormat.of().formatHex(digest.digest()));
    }


    private static void requireStreamingTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new SQLException("Table digests require an open transaction so PostgreSQL JDBC can stream rows with a bounded fetch size");
        }
    }

    private void validateConfiguration() {
        if (fetchSize < 1 || fetchSize > 10_000)
            throw new IllegalStateException("DUNO_BACKUP_DIGEST_FETCH_SIZE must be between 1 and 10000");
        if (timeoutSeconds < 1 || timeoutSeconds > 86_400)
            throw new IllegalStateException("DUNO_BACKUP_DIGEST_TIMEOUT_SECONDS must be between 1 and 86400");
    }

    private static List<String> primaryKeyColumns(Connection connection, String table) throws SQLException {
        String relation = "public.\"" + table + "\"";
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT attribute.attname
                  FROM pg_index index_info
                  CROSS JOIN LATERAL unnest(index_info.indkey) WITH ORDINALITY AS key_column(attnum, position)
                  JOIN pg_attribute attribute
                    ON attribute.attrelid = index_info.indrelid
                   AND attribute.attnum = key_column.attnum
                 WHERE index_info.indrelid = to_regclass(?)
                   AND index_info.indisprimary
                 ORDER BY key_column.position
                """)) {
            statement.setString(1, relation);
            List<String> columns = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) columns.add(rows.getString(1));
            }
            return columns;
        }
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    public record TableDigest(long rowCount, String sha256) { }
}