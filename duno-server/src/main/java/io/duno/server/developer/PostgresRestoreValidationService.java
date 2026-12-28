package io.duno.server.developer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Verifies a restored database against the schema currently serving this Duno instance.
 * The target is queried read-only; no migration or data mutation is performed here.
 */
@Service
public class PostgresRestoreValidationService {
    private static final List<String> REQUIRED_TABLES = List.of(
            "duno_user", "duno_role", "duno_permission", "duno_role_permission",
            "duno_security_event", "duno_backup_artifact", "duno_backup_restore_execution");

    private final JdbcTemplate applicationJdbc;
    private final String targetUrl;
    private final String targetUsername;
    private final String targetPassword;

    public PostgresRestoreValidationService(JdbcTemplate applicationJdbc,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-url:}") String targetUrl,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-username:}") String targetUsername,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-password:}") String targetPassword) {
        this.applicationJdbc = applicationJdbc;
        this.targetUrl = targetUrl;
        this.targetUsername = targetUsername;
        this.targetPassword = targetPassword;
    }

    public VerificationResult verify(String applicationName) {
        try {
            String expectedVersion = applicationJdbc.queryForObject("""
                    SELECT version FROM flyway_schema_history
                     WHERE success = TRUE AND version IS NOT NULL
                     ORDER BY installed_rank DESC LIMIT 1
                    """, String.class);
            if (expectedVersion == null || expectedVersion.isBlank()) {
                return VerificationResult.failed("当前应用数据库没有可比较的 Flyway 迁移版本");
            }

            Properties properties = new Properties();
            properties.setProperty("user", targetUsername);
            properties.setProperty("password", targetPassword);
            properties.setProperty("connectTimeout", "15");
            properties.setProperty("socketTimeout", "30");
            properties.setProperty("ApplicationName", applicationName);
            try (Connection connection = DriverManager.getConnection(targetUrl, properties)) {
                connection.setReadOnly(true);
                String actualVersion = latestSuccessfulVersion(connection);
                if (actualVersion == null) {
                    return VerificationResult.failed("恢复目标缺少成功的 Flyway 迁移记录");
                }
                if (!sameMigrationVersion(expectedVersion, actualVersion)) {
                    return VerificationResult.failed("数据库迁移版本不兼容：应用版本 " + expectedVersion
                            + "，恢复目标版本 " + actualVersion);
                }

                List<String> missing = new ArrayList<>();
                for (String table : REQUIRED_TABLES) {
                    if (!tableExists(connection, table)) missing.add(table);
                }
                if (!missing.isEmpty()) {
                    return VerificationResult.failed("恢复目标缺少必要数据表：" + String.join(", ", missing));
                }

                long invalidForeignKeys = scalarLong(connection,
                        "SELECT count(*) FROM pg_constraint WHERE contype='f' AND NOT convalidated");
                if (invalidForeignKeys != 0) {
                    return VerificationResult.failed("恢复目标存在 " + invalidForeignKeys + " 个未验证的外键约束");
                }

                List<String> counts = new ArrayList<>();
                for (String table : REQUIRED_TABLES) {
                    counts.add(table + "=" + scalarLong(connection, "SELECT count(*) FROM public.\"" + table + "\""));
                }
                return new VerificationResult("PASSED", REQUIRED_TABLES.size(), expectedVersion,
                        "结构、迁移版本、外键约束检查通过；关键表记录数：" + String.join(", ", counts));
            }
        } catch (SQLException | RuntimeException failure) {
            return VerificationResult.failed("恢复后数据库验证失败，连接或结构检查未通过");
        }
    }

    static boolean sameMigrationVersion(String expected, String actual) {
        return expected != null && !expected.isBlank() && expected.equals(actual);
    }

    private static String latestSuccessfulVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT version FROM public.flyway_schema_history
                      WHERE success = TRUE AND version IS NOT NULL
                      ORDER BY installed_rank DESC LIMIT 1
                     """)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static boolean tableExists(Connection connection, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setString(1, "public." + table);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    private static long scalarLong(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            if (!rows.next()) throw new SQLException("Expected scalar query result");
            return rows.getLong(1);
        }
    }

    public record VerificationResult(String status, int verifiedTableCount,
                                     String migrationVersion, String detail) {
        static VerificationResult failed(String detail) {
            return new VerificationResult("FAILED", 0, null, detail);
        }
    }
}
