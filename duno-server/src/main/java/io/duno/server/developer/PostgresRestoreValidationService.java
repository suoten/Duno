package io.duno.server.developer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Verifies a restored database against the schema currently serving this Duno instance.
 * The target is queried read-only; no migration or data mutation is performed here.
 */
@Service
public class PostgresRestoreValidationService {
    static final List<String> REQUIRED_TABLES = List.of(
            "duno_department", "duno_user", "duno_role", "duno_user_role",
            "duno_permission", "duno_role_permission", "duno_position", "duno_user_position",
            "duno_security_event", "duno_backup_artifact", "duno_backup_verification",
            "duno_backup_archive_inspection", "duno_backup_restore_execution", "duno_restore_rehearsal");

    // Kept separate from the original snapshot baseline to preserve v1/v2 compatibility.
    static final List<String> REQUIRED_OPERATIONAL_TABLES = List.of(
            "duno_backup_operational_alert", "duno_backup_operational_alert_action",
            "duno_backup_operational_alert_escalation", "duno_user_notification");

    // Format v3 captures these operational tables in the same exported PostgreSQL snapshot.
    static final List<String> SNAPSHOT_TABLES = java.util.stream.Stream.concat(
            REQUIRED_TABLES.stream(), REQUIRED_OPERATIONAL_TABLES.stream()).toList();

    static final List<IntegrityCheck> OPERATIONAL_INTEGRITY_CHECKS = List.of(
            new IntegrityCheck("backup_alert_owners",
                    "SELECT count(*) FROM public.duno_backup_operational_alert a " +
                    "LEFT JOIN public.duno_user assignee ON assignee.id = a.assignee_user_id " +
                    "LEFT JOIN public.duno_user acknowledger ON acknowledger.id = a.acknowledged_by " +
                    "LEFT JOIN public.duno_user resolver ON resolver.id = a.resolved_by " +
                    "WHERE (a.assignee_user_id IS NOT NULL AND assignee.id IS NULL) " +
                    "OR (a.acknowledged_by IS NOT NULL AND acknowledger.id IS NULL) " +
                    "OR (a.resolved_by IS NOT NULL AND resolver.id IS NULL)"),
            new IntegrityCheck("backup_alert_action_references",
                    "SELECT count(*) FROM public.duno_backup_operational_alert_action action " +
                    "LEFT JOIN public.duno_backup_operational_alert alert ON alert.id = action.alert_id " +
                    "LEFT JOIN public.duno_user actor ON actor.id = action.actor_user_id " +
                    "LEFT JOIN public.duno_user target ON target.id = action.target_user_id " +
                    "WHERE alert.id IS NULL OR actor.id IS NULL " +
                    "OR (action.target_user_id IS NOT NULL AND target.id IS NULL)"),
            new IntegrityCheck("backup_alert_escalation_references",
                    "SELECT count(*) FROM public.duno_backup_operational_alert_escalation escalation " +
                    "LEFT JOIN public.duno_backup_operational_alert alert ON alert.id = escalation.alert_id " +
                    "WHERE alert.id IS NULL"),
            new IntegrityCheck("user_notification_references",
                    "SELECT count(*) FROM public.duno_user_notification notification " +
                    "LEFT JOIN public.duno_user recipient ON recipient.id = notification.user_id " +
                    "LEFT JOIN public.duno_backup_operational_alert alert ON alert.id = notification.related_alert_id " +
                    "WHERE recipient.id IS NULL " +
                    "OR (notification.related_alert_id IS NOT NULL AND alert.id IS NULL)"));

    static final List<IntegrityCheck> BUSINESS_INTEGRITY_CHECKS = List.of(
            new IntegrityCheck("department_parent", "SELECT count(*) FROM public.duno_department child LEFT JOIN public.duno_department parent ON parent.id = child.parent_id WHERE child.parent_id IS NOT NULL AND parent.id IS NULL"),
            new IntegrityCheck("user_department", "SELECT count(*) FROM public.duno_user u LEFT JOIN public.duno_department d ON d.id = u.department_id WHERE u.department_id IS NOT NULL AND d.id IS NULL"),
            new IntegrityCheck("user_role_assignments", "SELECT count(*) FROM public.duno_user_role ur LEFT JOIN public.duno_user u ON u.id = ur.user_id LEFT JOIN public.duno_role r ON r.id = ur.role_id LEFT JOIN public.duno_user a ON a.id = ur.assigned_by WHERE u.id IS NULL OR r.id IS NULL OR (ur.assigned_by IS NOT NULL AND a.id IS NULL)"),
            new IntegrityCheck("role_permission_grants", "SELECT count(*) FROM public.duno_role_permission rp LEFT JOIN public.duno_role r ON r.id = rp.role_id LEFT JOIN public.duno_permission p ON p.id = rp.permission_id LEFT JOIN public.duno_user g ON g.id = rp.granted_by WHERE r.id IS NULL OR p.id IS NULL OR (rp.granted_by IS NOT NULL AND g.id IS NULL)"),
            new IntegrityCheck("position_department", "SELECT count(*) FROM public.duno_position p LEFT JOIN public.duno_department d ON d.id = p.department_id WHERE d.id IS NULL"),
            new IntegrityCheck("user_position_assignments", "SELECT count(*) FROM public.duno_user_position up LEFT JOIN public.duno_user u ON u.id = up.user_id LEFT JOIN public.duno_position p ON p.id = up.position_id LEFT JOIN public.duno_user a ON a.id = up.assigned_by WHERE u.id IS NULL OR p.id IS NULL OR (up.assigned_by IS NOT NULL AND a.id IS NULL)"),
            new IntegrityCheck("security_event_actors", "SELECT count(*) FROM public.duno_security_event e LEFT JOIN public.duno_user actor ON actor.id = e.actor_user_id LEFT JOIN public.duno_user subject ON subject.id = e.subject_user_id WHERE (e.actor_user_id IS NOT NULL AND actor.id IS NULL) OR (e.subject_user_id IS NOT NULL AND subject.id IS NULL)"),
            new IntegrityCheck("backup_artifact_owners", "SELECT count(*) FROM public.duno_backup_artifact a LEFT JOIN public.duno_user creator ON creator.id = a.created_by LEFT JOIN public.duno_user attester ON attester.id = a.attested_by WHERE creator.id IS NULL OR (a.attested_by IS NOT NULL AND attester.id IS NULL)"),
            new IntegrityCheck("backup_verification_owners", "SELECT count(*) FROM public.duno_backup_verification v LEFT JOIN public.duno_backup_artifact a ON a.id = v.backup_artifact_id LEFT JOIN public.duno_user u ON u.id = v.verified_by WHERE a.id IS NULL OR u.id IS NULL"),
            new IntegrityCheck("archive_inspection_owners", "SELECT count(*) FROM public.duno_backup_archive_inspection i LEFT JOIN public.duno_backup_artifact a ON a.id = i.backup_artifact_id LEFT JOIN public.duno_user u ON u.id = i.inspected_by WHERE a.id IS NULL OR u.id IS NULL"),
            new IntegrityCheck("restore_execution_owners", "SELECT count(*) FROM public.duno_backup_restore_execution e LEFT JOIN public.duno_backup_artifact a ON a.id = e.backup_artifact_id LEFT JOIN public.duno_user u ON u.id = e.started_by WHERE a.id IS NULL OR u.id IS NULL"),
            new IntegrityCheck("operator_rehearsal_owners", "SELECT count(*) FROM public.duno_restore_rehearsal r LEFT JOIN public.duno_backup_artifact a ON a.id = r.backup_artifact_id LEFT JOIN public.duno_user u ON u.id = r.recorded_by WHERE a.id IS NULL OR u.id IS NULL"));

    record IntegrityCheck(String name, String sql) { }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcTemplate applicationJdbc;
    private final PostgresTableDigestService tableDigests;
    private final String targetUrl;
    private final String targetUsername;
    private final String targetPassword;

    public PostgresRestoreValidationService(JdbcTemplate applicationJdbc,
            PostgresTableDigestService tableDigests,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-url:}") String targetUrl,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-username:}") String targetUsername,
            @org.springframework.beans.factory.annotation.Value("${duno.backup.restore-target-password:}") String targetPassword) {
        this.applicationJdbc = applicationJdbc;
        this.tableDigests = tableDigests;
        this.targetUrl = targetUrl;
        this.targetUsername = targetUsername;
        this.targetPassword = targetPassword;
    }

    public VerificationResult verify(String applicationName) {
        return verify(applicationName, null);
    }

    public VerificationResult verify(String applicationName, String businessSnapshotJson) {
        try {
            String expectedVersion = applicationJdbc.queryForObject("""
                    SELECT version FROM flyway_schema_history
                     WHERE success = TRUE AND version IS NOT NULL
                     ORDER BY installed_rank DESC LIMIT 1
                    """, String.class);
            List<String> checks = new ArrayList<>();
            if (expectedVersion == null || expectedVersion.isBlank()) {
                checks.add(check("application_migration_version", false, "missing", "当前应用数据库没有可比较的 Flyway 迁移版本"));
                return VerificationResult.failed("当前应用数据库没有可比较的 Flyway 迁移版本", checksJson(checks));
            }

            Properties properties = new Properties();
            properties.setProperty("user", targetUsername);
            properties.setProperty("password", targetPassword);
            properties.setProperty("connectTimeout", "15");
            properties.setProperty("socketTimeout", "30");
            properties.setProperty("ApplicationName", applicationName);
            try (Connection connection = DriverManager.getConnection(targetUrl, properties)) {
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                connection.setReadOnly(true);
                connection.setAutoCommit(false);
                tableDigests.normalizeSession(connection);
                String actualVersion = latestSuccessfulVersion(connection);
                if (actualVersion == null) {
                    checks.add(check("migration_version", false, "missing", "恢复目标缺少成功的 Flyway 迁移记录"));
                    return VerificationResult.failed("恢复目标缺少成功的 Flyway 迁移记录", checksJson(checks));
                }
                boolean migrationMatches = sameMigrationVersion(expectedVersion, actualVersion);
                checks.add(check("migration_version", migrationMatches, actualVersion,
                        "application=" + expectedVersion + "; target=" + actualVersion));
                if (!migrationMatches) {
                    return VerificationResult.failed("数据库迁移版本不兼容：应用版本 " + expectedVersion
                            + "，恢复目标版本 " + actualVersion, checksJson(checks));
                }

                List<String> missing = new ArrayList<>();
                for (String table : REQUIRED_TABLES) {
                    if (!tableExists(connection, table)) missing.add(table);
                }
                checks.add(check("required_tables", missing.isEmpty(), REQUIRED_TABLES.size() - missing.size(),
                        missing.isEmpty() ? "全部必要表存在" : "missing=" + String.join(",", missing)));
                if (!missing.isEmpty()) {
                    return VerificationResult.failed("恢复目标缺少必要数据表：" + String.join(", ", missing), checksJson(checks));
                }
                List<String> missingOperational = new ArrayList<>();
                for (String table : REQUIRED_OPERATIONAL_TABLES) {
                    if (!tableExists(connection, table)) missingOperational.add(table);
                }
                checks.add(check("required_operational_tables", missingOperational.isEmpty(),
                        REQUIRED_OPERATIONAL_TABLES.size() - missingOperational.size(),
                        missingOperational.isEmpty() ? "备份告警、操作审计、SLA 升级和站内通知表全部存在"
                                : "missing=" + String.join(",", missingOperational)));
                if (!missingOperational.isEmpty()) {
                    return VerificationResult.failed("恢复目标缺少必要运维数据表：" + String.join(", ", missingOperational),
                            checksJson(checks));
                }
                long invalidForeignKeys = scalarLong(connection,
                        "SELECT count(*) FROM pg_constraint WHERE contype='f' AND NOT convalidated");
                checks.add(check("validated_foreign_keys", invalidForeignKeys == 0, invalidForeignKeys, "未验证外键约束数量"));
                if (invalidForeignKeys != 0) {
                    return VerificationResult.failed("恢复目标存在 " + invalidForeignKeys + " 个未验证的外键约束", checksJson(checks));
                }
                List<String> businessFailures = new ArrayList<>();
                for (IntegrityCheck integrityCheck : BUSINESS_INTEGRITY_CHECKS) {
                    long violations = scalarLong(connection, integrityCheck.sql());
                    checks.add(check(integrityCheck.name(), violations == 0, violations, "孤立关系记录数量"));
                    if (violations != 0) businessFailures.add(integrityCheck.name() + "=" + violations);
                }
                if (!businessFailures.isEmpty()) {
                    return VerificationResult.failed("恢复目标业务关系检查失败：" + String.join(", ", businessFailures), checksJson(checks));
                }
                List<String> operationalFailures = new ArrayList<>();
                for (IntegrityCheck integrityCheck : OPERATIONAL_INTEGRITY_CHECKS) {
                    long violations = scalarLong(connection, integrityCheck.sql());
                    checks.add(check(integrityCheck.name(), violations == 0, violations, "备份运维关系异常记录数量"));
                    if (violations != 0) operationalFailures.add(integrityCheck.name() + "=" + violations);
                }
                if (!operationalFailures.isEmpty()) {
                    return VerificationResult.failed("恢复目标备份运维关系检查失败："
                            + String.join(", ", operationalFailures), checksJson(checks));
                }
                long auditChainViolations = scalarLong(connection, """
                        WITH ordered_events AS (
                            SELECT id, event_type, actor_user_id, subject_user_id, detail_json,
                                   occurred_at, chain_position, previous_hash, event_hash,
                                   row_number() OVER (ORDER BY chain_position) AS expected_position,
                                   lag(event_hash) OVER (ORDER BY chain_position) AS prior_hash
                              FROM public.duno_security_event
                        )
                        SELECT count(*)
                          FROM ordered_events
                         WHERE chain_position <> expected_position
                            OR previous_hash <> COALESCE(prior_hash, repeat('0', 64)::CHAR(64))
                            OR event_hash <> duno_audit_event_digest(
                                id, event_type, actor_user_id, subject_user_id,
                                detail_json, occurred_at, previous_hash)
                        """);
                checks.add(check("audit_hash_chain", auditChainViolations == 0, auditChainViolations,
                        "安全审计哈希链异常事件数量"));
                if (auditChainViolations != 0) {
                    return VerificationResult.failed("恢复目标存在 " + auditChainViolations
                            + " 条安全审计哈希链完整性异常", checksJson(checks));
                }
                List<String> counts = new ArrayList<>();
                List<String> operationalCounts = new ArrayList<>();
                Map<String, Long> restoredCounts = new java.util.LinkedHashMap<>();
                Map<String, String> restoredHashes = new java.util.LinkedHashMap<>();
                for (String table : SNAPSHOT_TABLES) {
                    PostgresTableDigestService.TableDigest tableDigest = tableDigests.digest(connection, table);
                    restoredCounts.put(table, tableDigest.rowCount());
                    restoredHashes.put(table, tableDigest.sha256());
                    (REQUIRED_TABLES.contains(table) ? counts : operationalCounts).add(
                            table + "=" + tableDigest.rowCount());
                }
                checks.add(check("required_table_row_counts", true, REQUIRED_TABLES.size(), String.join(", ", counts)));
                checks.add(check("operational_table_row_counts", true, REQUIRED_OPERATIONAL_TABLES.size(),
                        String.join(", ", operationalCounts)));
                if (businessSnapshotJson == null || businessSnapshotJson.isBlank()) {
                    checks.add(checkStatus("business_snapshot_comparison", "NOT_AVAILABLE", "none",
                            "该备份未携带同一 PostgreSQL 快照生成的业务基线；当前摘要仅作诊断"));
                } else {
                    JsonNode baseline = JSON.readTree(businessSnapshotJson);
                    JsonNode baselineCounts = baseline.path("tableRowCounts");
                    int formatVersion = baseline.path("formatVersion").asInt(-1);
                    boolean baselineVersionMatches = expectedVersion.equals(baseline.path("migrationVersion").asText());
                    if ((formatVersion < 1 || formatVersion > 3) || !baselineCounts.isObject()
                            || !baselineVersionMatches) {
                        checks.add(check("business_snapshot_comparison", false, "invalid",
                                "备份业务基线格式无效，或其迁移版本与当前应用不一致"));
                        return VerificationResult.failed("备份业务基线格式无效，或其迁移版本与当前应用不一致",
                                checksJson(checks));
                    }
                    List<String> differences = new ArrayList<>();
                    JsonNode baselineHashes = baseline.path("tableRowSha256");
                    if (formatVersion >= 2 && !baselineHashes.isObject()) {
                        checks.add(check("business_snapshot_content_comparison", false, "missing",
                                "版本 2/3 业务基线缺少逐表 SHA-256 摘要"));
                        return VerificationResult.failed("版本 2/3 业务基线缺少逐表 SHA-256 摘要", checksJson(checks));
                    }
                    List<String> comparisonTables = formatVersion >= 3 ? SNAPSHOT_TABLES : REQUIRED_TABLES;
                    for (String table : comparisonTables) {
                        JsonNode expected = baselineCounts.get(table);
                        if (expected == null || !expected.canConvertToLong()) {
                            differences.add(table + "=missing_baseline");
                            checks.add(check("business_snapshot_" + table, false, "missing",
                                    "备份快照未记录该表的基线数量"));
                            continue;
                        }
                        long expectedCount = expected.asLong();
                        long actualCount = restoredCounts.get(table);
                        boolean countMatches = expectedCount == actualCount;
                        JsonNode expectedHash = formatVersion >= 2 ? baselineHashes.get(table) : null;
                        boolean validHash = formatVersion >= 2 && expectedHash != null
                                && expectedHash.asText().matches("[0-9a-f]{64}");
                        String actualHash = restoredHashes.get(table);
                        boolean hashMatches = validHash && expectedHash.asText().equals(actualHash);
                        checks.add(tableComparison(table, expectedCount, actualCount,
                                formatVersion >= 2 ? expectedHash == null ? null : expectedHash.asText() : null,
                                actualHash, countMatches, formatVersion >= 2 ? hashMatches : null,
                                formatVersion));
                        if (!countMatches) differences.add(table + "=" + expectedCount + "->" + actualCount);
                        if (formatVersion >= 2 && !hashMatches) differences.add(table + "=content_hash_mismatch");
                    }
                    if (!differences.isEmpty()) {
                        checks.add(check("business_snapshot_comparison", false, differences.size(),
                                String.join(",", differences)));
                        return VerificationResult.failed("恢复目标关键表与备份快照基线不一致：" + String.join(", ", differences),
                                checksJson(checks));
                    }
                    checks.add(check("business_snapshot_comparison", true, comparisonTables.size(),
                            formatVersion >= 2
                                    ? (formatVersion >= 3
                                        ? "全部核心及备份运维表记录数与规范化逐行 SHA-256 摘要均与 pg_dump 同一导出快照一致"
                                        : "所有核心表记录数及规范化逐行 SHA-256 摘要均与 pg_dump 同一导出快照一致")
                                    : "所有核心表记录数与旧版 pg_dump 导出快照基线一致；该版本不含逐行摘要"));
                    if (formatVersion == 1) {
                        checks.add(checkStatus("business_snapshot_content_comparison", "NOT_AVAILABLE", "formatVersion=1",
                                "旧版备份只记录表行数，不包含逐行 SHA-256 摘要"));
                    } else {
                        checks.add(check("business_snapshot_content_comparison", true, comparisonTables.size(),
                                formatVersion >= 3 ? "全部核心及备份运维表逐行 SHA-256 摘要匹配"
                                        : "全部核心表逐行 SHA-256 摘要匹配"));
                    }
                }
                return new VerificationResult("PASSED",
                        REQUIRED_TABLES.size() + REQUIRED_OPERATIONAL_TABLES.size(), expectedVersion,
                        "迁移版本、核心表、备份运维表、外键约束、业务关系、安全审计哈希链及业务快照比较通过；"
                                + "业务关系异常=0，备份运维关系异常=0，审计链异常=0；关键表记录数："
                                + String.join(", ", counts) + "；运维表记录数：" + String.join(", ", operationalCounts),
                        checksJson(checks));
            }
        } catch (SQLException | RuntimeException | JsonProcessingException failure) {
            return VerificationResult.failed("恢复后数据库验证失败，连接或结构检查未通过", "[]");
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


    static String tableComparison(String table, long baselineRows, long restoredRows,
                                          String baselineSha256, String restoredSha256,
                                          boolean rowCountMatches, Boolean sha256Matches, int formatVersion) {
        var evidence = JSON.createObjectNode();
        evidence.put("name", "business_snapshot_table_comparison");
        evidence.put("table", table);
        evidence.put("status", rowCountMatches && (sha256Matches == null || sha256Matches)
                ? "PASSED" : "FAILED");
        evidence.put("baselineRowCount", baselineRows);
        evidence.put("restoredRowCount", restoredRows);
        evidence.put("rowCountMatches", rowCountMatches);
        if (formatVersion == 2) {
            if (baselineSha256 != null) evidence.put("baselineSha256", baselineSha256);
            else evidence.putNull("baselineSha256");
            evidence.put("restoredSha256", restoredSha256);
            evidence.put("sha256Matches", Boolean.TRUE.equals(sha256Matches));
        } else {
            evidence.putNull("baselineSha256");
            evidence.put("restoredSha256", restoredSha256);
            evidence.putNull("sha256Matches");
        }
        evidence.put("detail", formatVersion >= 2
                ? "逐表比较同一导出快照基线与恢复后的规范化 SHA-256"
                : "旧版基线仅支持行数比较，内容摘要不可用");
        try { return JSON.writeValueAsString(evidence); }
        catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize per-table restore comparison", failure);
        }
    }

    private static String check(String name, boolean passed, Object observedValue, String detail) {
        return checkStatus(name, passed ? "PASSED" : "FAILED", observedValue, detail);
    }
    private static String checkStatus(String name, String status, Object observedValue, String detail) {
        var evidence = JSON.createObjectNode();
        evidence.put("name", name);
        evidence.put("status", status);
        evidence.put("observedValue", String.valueOf(observedValue));
        evidence.put("detail", detail);
        try {
            return JSON.writeValueAsString(evidence);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not serialize restore validation evidence", failure);
        }
    }
    private static String checksJson(List<String> checks) { return "[" + String.join(",", checks) + "]"; }
    private static String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }
    public record VerificationResult(String status, int verifiedTableCount,
                                     String migrationVersion, String detail, String checksJson) {
        static VerificationResult failed(String detail) { return failed(detail, "[]"); }
        static VerificationResult failed(String detail, String checksJson) {
            return new VerificationResult("FAILED", 0, null, detail, checksJson);
        }
    }
}
