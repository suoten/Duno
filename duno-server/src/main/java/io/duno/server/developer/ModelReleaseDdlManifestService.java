package io.duno.server.developer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Produces a deterministic, read-only install manifest from immutable model releases.
 * This service deliberately has no DDL execution capability.
 */
@Service
public class ModelReleaseDdlManifestService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ACTIONS = Set.of("NO ACTION", "RESTRICT", "CASCADE", "SET NULL");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public ModelReleaseDdlManifestService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                          UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public ReleaseDdlPlan preview(long modelId, int releaseNumber) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (modelId < 1 || releaseNumber < 1) {
            throw new IllegalArgumentException("模型ID和发布版本必须大于0");
        }
        ModelState modelState = jdbc.query("""
                SELECT model_code, status, version, published_version
                  FROM duno_data_model WHERE id = ?
                """, rs -> rs.next() ? new ModelState(rs.getString("model_code"),
                rs.getString("status"), rs.getInt("version"), rs.getInt("published_version")) : null,
                modelId);
        if (modelState == null) throw new IllegalArgumentException("模型不存在");
        requireModelWithinCurrentScope(modelId);
        String currentModelCode = modelState.modelCode();
        Release release = jdbc.query("""
                SELECT release_number, source_model_version, table_name, sql_sha256,
                       snapshot::text AS snapshot
                  FROM duno_data_model_release
                 WHERE model_id = ? AND release_number = ?
                """, rs -> rs.next() ? new Release(rs.getInt("release_number"),
                rs.getInt("source_model_version"), rs.getString("table_name"),
                rs.getString("sql_sha256"), rs.getString("snapshot")) : null, modelId, releaseNumber);
        if (release == null) throw new IllegalArgumentException("模型发布版本不存在");
        if (!DataModelDraftService.verifyReleaseSnapshot(
                release.tableName(), release.sqlSha256(), release.snapshot())) {
            throw new IllegalStateException("发布快照摘要校验失败，已阻止生成 DDL 清单");
        }

        try {
            var root = JSON.readTree(release.snapshot());
            String modelCode = root.path("modelCode").asText(null);
            String storedSql = root.path("sql").asText(null);
            if (modelCode == null || !modelCode.equals(currentModelCode)
                    || !snapshotIdentityMatches(modelCode, root.path("tableName").asText(null), release.tableName())
                    || storedSql == null) {
                throw new IllegalStateException("发布快照模型身份或目标表不一致");
            }
            List<DataModelDraftService.FieldDefinition> fields = JSON.readValue(
                    root.path("fields").toString(),
                    new TypeReference<List<DataModelDraftService.FieldDefinition>>() { });
            List<DataModelDraftService.IndexDefinition> indexes = root.has("indexes")
                    ? JSON.readValue(root.path("indexes").toString(),
                            new TypeReference<List<DataModelDraftService.IndexDefinition>>() { }) : List.of();
            List<DataModelDraftService.ModelRelationDefinition> relations = root.has("relations")
                    ? JSON.readValue(root.path("relations").toString(),
                            new TypeReference<List<DataModelDraftService.ModelRelationDefinition>>() { }) : List.of();

            DataModelDraftService.validateFields(fields);
            DataModelDraftService.validateIndexes(fields, indexes);
            Map<Long, String> targetModelCodes = new LinkedHashMap<>();
            for (DataModelDraftService.ModelRelationDefinition relation : relations) {
                if (relation == null || relation.targetModelId() < 1) {
                    throw new IllegalStateException("发布快照包含无效关系目标");
                }
                targetModelCodes.computeIfAbsent(relation.targetModelId(), targetId -> {
                    requireModelWithinCurrentScope(targetId);
                    return jdbc.queryForObject("SELECT model_code FROM duno_data_model WHERE id = ?",
                            String.class, targetId);
                });
            }

            var summary = new DataModelDraftService.ModelSummary(modelId, modelCode,
                    root.path("modelName").asText(""), root.path("description").asText(""),
                    "DRAFT", release.sourceModelVersion(), fields.size(), java.time.Instant.EPOCH);
            List<String> statements = new ArrayList<>(DataModelDraftService.renderCreateTableStatements(
                    summary, fields, indexes));
            statements.addAll(renderRelationStatements(modelCode, relations, targetModelCodes));
            if (!storedSql.equals(String.join("\n", statements))) {
                throw new IllegalStateException("发布快照 SQL 与字段、索引或关系元数据不一致");
            }

            DdlEnvironment environment = jdbc.query("""
                    SELECT current_database() AS database_name,
                           current_schema() AS schema_name,
                           CASE WHEN current_schema() IS NULL THEN FALSE
                                ELSE has_schema_privilege(current_user, current_schema(), 'CREATE') END
                                AS schema_create_privilege
                    """, rs -> rs.next() ? new DdlEnvironment(rs.getString("database_name"),
                    rs.getString("schema_name"), rs.getBoolean("schema_create_privilege")) : null);
            if (environment == null) throw new IllegalStateException("无法识别当前数据库 DDL 环境");
            List<Dependency> dependencies = new ArrayList<>();
            List<String> blockers = new ArrayList<>();
            boolean supportedSchema = isSupportedDdlSchema(environment.schemaName());
            if (!supportedSchema) {
                blockers.add("当前数据库 schema 不存在或属于 PostgreSQL 系统/临时 schema，禁止作为业务表安装目标");
            }
            if (!environment.schemaCreatePrivilege()) {
                blockers.add("当前数据库执行角色缺少目标 schema 的 CREATE 权限");
            }
            boolean releaseCurrent = isReleaseCurrent(modelState.status(), modelState.version(),
                    modelState.publishedVersion(), release.releaseNumber(), release.sourceModelVersion());
            if (!releaseCurrent) blockers.add("当前模型草稿或已发布版本已变化，该发布版本不能作为当前首次安装目标");
            boolean sourceTablePresent = supportedSchema && Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT to_regclass(format('%I.%I', ?, ?)) IS NOT NULL
                    """, Boolean.class, environment.schemaName(), release.tableName()));
            if (sourceTablePresent) blockers.add("目标物理表或同名数据库对象已存在，首次安装必须 fail closed");
            for (DataModelDraftService.IndexDefinition index : indexes) {
                String indexName = DataModelDraftService.physicalIndexName(modelCode, index.indexCode());
                boolean indexNamePresent = supportedSchema && Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT to_regclass(format('%I.%I', ?, ?)) IS NOT NULL
                        """, Boolean.class, environment.schemaName(), indexName));
                if (indexNamePresent) blockers.add("目标索引名称已被当前 schema 中的其他对象占用：" + indexName);
            }
            Map<Long, List<DataModelDraftService.FieldDefinition>> targetFields = new LinkedHashMap<>();
            for (Map.Entry<Long, String> target : targetModelCodes.entrySet()) {
                long targetId = target.getKey();
                String targetTable = DataModelDraftService.physicalTableName(target.getValue());
                Release targetRelease = jdbc.query("""
                        SELECT release_number, source_model_version, table_name, sql_sha256,
                               snapshot::text AS snapshot
                          FROM duno_data_model_release
                         WHERE model_id = ? ORDER BY release_number DESC LIMIT 1
                        """, rs -> rs.next() ? new Release(rs.getInt("release_number"),
                        rs.getInt("source_model_version"), rs.getString("table_name"),
                        rs.getString("sql_sha256"), rs.getString("snapshot")) : null, targetId);
                boolean integrity = verifyTargetReleaseContract(targetId, target.getValue(), targetTable, targetRelease);
                if (integrity) targetFields.put(targetId, readFields(targetRelease.snapshot()));
                boolean providedByPlan = targetId == modelId;
                boolean physicalPresent = providedByPlan || (integrity && supportedSchema
                        && Boolean.TRUE.equals(jdbc.queryForObject("""
                                SELECT to_regclass(format('%I.%I', ?, ?)) IS NOT NULL
                                """, Boolean.class, environment.schemaName(), targetTable)));
                dependencies.add(new Dependency(targetId, targetTable,
                        targetRelease == null ? null : targetRelease.releaseNumber(),
                        integrity, physicalPresent, providedByPlan));
                if (!integrity) blockers.add("关系目标模型 " + targetId + " 缺少有效的已发布结构契约");
                else if (!physicalPresent) blockers.add("关系目标物理表尚未安装：" + targetTable);
            }

            for (DataModelDraftService.ModelRelationDefinition relation : relations) {
                List<DataModelDraftService.FieldDefinition> target = relation.targetModelId() == modelId
                        ? fields : targetFields.get(relation.targetModelId());
                String problem = validateRelation(fields, relation, target);
                if (problem != null) {
                    blockers.add(problem);
                } else if (relation.targetModelId() != modelId) {
                    DataModelDraftService.FieldDefinition targetField = "id".equals(relation.targetFieldCode())
                            ? null : target.stream().filter(field -> field.fieldCode()
                                    .equals(relation.targetFieldCode())).findFirst().orElse(null);
                    String expectedType = expectedPostgresType(relation.targetFieldCode(), targetField);
                    if (supportedSchema) {
                        String physicalProblem = inspectPhysicalTargetField(
                                environment.schemaName(),
                                DataModelDraftService.physicalTableName(targetModelCodes.get(relation.targetModelId())),
                                relation.targetFieldCode(), expectedType);
                        if (physicalProblem != null) blockers.add(physicalProblem + "：" + relation.relationCode());
                    }
                }
            }
            blockers.add("当前平台尚未开放真实 DDL 执行；本接口仅生成只读清单");
            // The digest is verified against the canonical, schema-independent snapshot SQL above.
            // Return an explicitly schema-qualified manifest so a future executor never relies on
            // a mutable search_path or an unqualified object name.
            List<String> installStatements = supportedSchema
                    ? qualifyInstallStatements(environment.schemaName(), statements)
                    : List.copyOf(statements);
            String installManifestSha256 = installManifestSha256(
                    environment.databaseName(), environment.schemaName(), release.sqlSha256(), installStatements);
            return new ReleaseDdlPlan(modelId, release.releaseNumber(), release.tableName(),
                    release.sqlSha256(), installManifestSha256,
                    environment.databaseName(), environment.schemaName(),
                    environment.schemaCreatePrivilege(), true, true, releaseCurrent, sourceTablePresent,
                    installStatements, List.copyOf(dependencies), List.copyOf(blockers), false);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("发布快照中的 DDL 元数据无法读取", invalidSnapshot);
        }
    }

    private static final String EXECUTION_GATE_BLOCKER =
            "当前平台尚未开放真实 DDL 执行；本接口仅生成只读清单";

    @Transactional
    public InstallManifestBinding bindToMigrationTask(long taskId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        TaskInstallTarget target = jdbc.query("""
                SELECT t.id, t.model_id, t.status, t.execution_enabled, t.created_by AS task_created_by,
                       t.plan_sha256 AS task_plan_sha256,
                       t.install_release_number, t.install_release_sha256, t.install_table_name,
                       t.install_manifest_sha256, t.install_database_name, t.install_schema_name,
                       t.install_manifest_snapshot::text AS install_manifest_snapshot,
                       r.plan_sha256 AS record_plan_sha256, r.plan_snapshot::text AS plan_snapshot,
                       r.recorded_by, r.target_draft_version, r.from_release,
                       r.table_name AS record_table_name,
                       a.plan_sha256 AS approval_hash, a.decision, a.expires_at,
                       a.decided_by AS approval_decided_by,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version,
                       ir.sql_sha256 AS current_release_sha256,
                       ir.table_name AS current_release_table_name,
                       ir.snapshot::text AS install_release_snapshot
                  FROM duno_data_model_migration_task t
                  JOIN duno_data_model_migration_record r ON r.id = t.migration_record_id
                  JOIN duno_data_model_migration_approval a ON a.migration_record_id = r.id
                  JOIN duno_data_model m ON m.id = t.model_id
                  LEFT JOIN duno_data_model_release ir
                    ON ir.model_id = t.model_id AND ir.release_number = t.install_release_number
                 WHERE t.id = ?
                 FOR UPDATE OF t, r, a, m
                """, rs -> {
                    if (!rs.next()) return null;
                    String taskDigest = rs.getString("task_plan_sha256");
                    String recordDigest = rs.getString("record_plan_sha256");
                    String planSnapshot = rs.getString("plan_snapshot");
                    int fromRelease = rs.getInt("from_release");
                    int modelVersion = rs.getInt("model_version");
                    int targetDraftVersion = rs.getInt("target_draft_version");
                    int publishedVersion = rs.getInt("published_version");
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    java.time.Instant expiresAt = expiry == null ? null : expiry.toInstant();
                    Long approvalDecider = (Long) rs.getObject("approval_decided_by");
                    boolean integrity = taskDigest != null && taskDigest.equals(recordDigest)
                            && DataModelDraftService.verifyMigrationPlanSnapshot(planSnapshot, recordDigest);
                    boolean approvalIndependent = DataModelDraftService.isMigrationApprovalIndependent(
                            approvalDecider, rs.getLong("recorded_by"));
                    boolean approvalValid = recordDigest != null
                            && recordDigest.equals(rs.getString("approval_hash"))
                            && approvalIndependent
                            && DataModelDraftService.isMigrationApprovalUsable(
                                    rs.getString("decision"), planSnapshot, recordDigest, expiresAt,
                                    rs.getString("model_status"), modelVersion, targetDraftVersion,
                                    publishedVersion, fromRelease, java.time.Instant.now());
                    boolean taskCreatorIndependent = DataModelDraftService.isMigrationTaskCreatorIndependent(
                            rs.getLong("task_created_by"), rs.getLong("recorded_by"),
                            approvalDecider == null ? -1L : approvalDecider);
                    boolean draftCurrent = "DRAFT".equals(rs.getString("model_status"))
                            && modelVersion == targetDraftVersion && publishedVersion == fromRelease;
                    Integer boundRelease = (Integer) rs.getObject("install_release_number");
                    String boundDigest = rs.getString("install_release_sha256");
                    String boundTable = rs.getString("install_table_name");
                    boolean releaseContractValid = DataModelDraftService.isReleaseContractBindingValid(
                            fromRelease, boundRelease, boundDigest, boundTable,
                            rs.getString("current_release_sha256"), rs.getString("current_release_table_name"),
                            rs.getString("install_release_snapshot"))
                            && java.util.Objects.equals(rs.getString("record_table_name"), boundTable);
                    if (!integrity || !approvalValid || !approvalIndependent || !taskCreatorIndependent
                            || !draftCurrent || !releaseContractValid) {
                        throw new IllegalStateException("迁移任务审批、职责分离、版本或发布契约复核失败，已阻止安装清单绑定");
                    }
                    return new TaskInstallTarget(rs.getLong("id"), rs.getLong("model_id"),
                            rs.getString("status"), rs.getBoolean("execution_enabled"),
                            boundRelease, boundDigest, boundTable,
                            rs.getString("install_manifest_sha256"), rs.getString("install_database_name"),
                            rs.getString("install_schema_name"), rs.getString("install_manifest_snapshot"));
                }, taskId);
        if (target == null) throw new IllegalArgumentException("迁移任务不存在");
        requireModelWithinCurrentScope(target.modelId());
        if (!"PREPARED".equals(target.status()) || target.executionEnabled()
                || target.releaseNumber() == null || target.releaseNumber() < 1) {
            throw new IllegalStateException("只有绑定有效发布版本且执行关闭的 PREPARED 任务可以绑定安装清单");
        }

        ReleaseDdlPlan plan = preview(target.modelId(), target.releaseNumber());
        if (!java.util.Objects.equals(target.releaseSha256(), plan.sqlSha256())
                || !java.util.Objects.equals(target.tableName(), plan.tableName())) {
            throw new IllegalStateException("迁移任务绑定的发布契约与当前发布快照不一致");
        }
        if (!hasOnlyExecutionGateBlocker(plan.blockers())
                || !plan.releaseIntegrityVerified() || !plan.canonicalSqlVerified()
                || !plan.releaseCurrent() || plan.sourceTablePresent()
                || !plan.schemaCreatePrivilege() || !isSupportedDdlSchema(plan.targetSchema())) {
            throw new IllegalStateException("DDL 安装预检存在阻断项，不能绑定安装清单");
        }
        String recomputedDigest = installManifestSha256(
                plan.databaseName(), plan.targetSchema(), plan.sqlSha256(), plan.statements());
        if (!recomputedDigest.equals(plan.installManifestSha256())) {
            throw new IllegalStateException("DDL 安装清单摘要复核失败");
        }

        if (target.manifestSha256() != null) {
            boolean persistedManifestValid = verifyInstallManifestSnapshot(
                    target.databaseName(), target.schemaName(), target.releaseSha256(),
                    target.manifestSnapshot(), target.manifestSha256());
            if (target.manifestSha256().equals(recomputedDigest)
                    && target.databaseName().equals(plan.databaseName())
                    && java.util.Objects.equals(target.schemaName(), plan.targetSchema())
                    && persistedManifestValid) {
                return new InstallManifestBinding(target.id(), target.modelId(), target.releaseNumber(),
                        target.manifestSha256(), target.databaseName(), target.schemaName(),
                        plan.statements().size(), true, true, false);
            }
            throw new IllegalStateException("迁移任务已经绑定另一份安装清单，禁止覆盖");
        }

        String snapshot;
        try {
            snapshot = JSON.writeValueAsString(new InstallManifestSnapshot(1, plan.statements()));
        } catch (java.io.IOException invalidManifest) {
            throw new IllegalStateException("DDL 安装清单无法序列化", invalidManifest);
        }
        int changed = jdbc.update("""
                UPDATE duno_data_model_migration_task
                   SET install_manifest_sha256 = ?,
                       install_database_name = ?,
                       install_schema_name = ?,
                       install_manifest_snapshot = CAST(? AS JSONB),
                       install_manifest_bound_at = CURRENT_TIMESTAMP,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'PREPARED' AND execution_enabled = FALSE
                   AND install_manifest_sha256 IS NULL
                   AND install_manifest_snapshot IS NULL
                """, recomputedDigest, plan.databaseName(), plan.targetSchema(), snapshot, taskId);
        if (changed != 1) {
            throw new IllegalStateException("迁移任务状态或安装清单绑定状态已变化");
        }
        long actor = actorId();
        jdbc.update("""
                INSERT INTO duno_data_model_migration_task_event
                    (task_id, event_type, from_status, to_status, actor_user_id, detail)
                VALUES (?, 'TASK_INSTALL_MANIFEST_BOUND', 'PREPARED', 'PREPARED', ?, ?)
                """, taskId, actor,
                "已绑定环境化安装清单 SHA-256 " + recomputedDigest
                        + "；数据库 " + plan.databaseName() + "，schema " + plan.targetSchema()
                        + "，语句数 " + plan.statements().size() + "；未执行 DDL");
        return new InstallManifestBinding(target.id(), target.modelId(), target.releaseNumber(),
                recomputedDigest, plan.databaseName(), plan.targetSchema(),
                plan.statements().size(), true, true, true);
    }

    static boolean hasOnlyExecutionGateBlocker(List<String> blockers) {
        return blockers != null && blockers.size() == 1
                && EXECUTION_GATE_BLOCKER.equals(blockers.get(0));
    }

    static String installManifestSha256(String databaseName, String schemaName,
                                        String releaseSqlSha256, List<String> statements) {
        if (databaseName == null || databaseName.isBlank()
                || releaseSqlSha256 == null || !releaseSqlSha256.matches("[0-9a-f]{64}")
                || statements == null || statements.isEmpty()) {
            throw new IllegalArgumentException("DDL 安装清单摘要输入无效");
        }
        StringBuilder canonical = new StringBuilder("DUNO-INSTALL-MANIFEST-V1");
        appendDigestPart(canonical, databaseName);
        appendNullableDigestPart(canonical, schemaName);
        appendDigestPart(canonical, releaseSqlSha256);
        canonical.append(statements.size()).append(':');
        for (String statement : statements) {
            if (statement == null || statement.isBlank()) {
                throw new IllegalArgumentException("DDL 安装清单包含空语句");
            }
            appendDigestPart(canonical, statement);
        }
        return sha256(canonical.toString());
    }

    static boolean verifyInstallManifestSnapshot(String databaseName, String schemaName,
                                                  String releaseSqlSha256, String snapshot,
                                                  String expectedDigest) {
        if (snapshot == null || expectedDigest == null || !expectedDigest.matches("[0-9a-f]{64}")) {
            return false;
        }
        try {
            var root = JSON.readTree(snapshot);
            if (root.path("formatVersion").asInt(-1) != 1
                    || !root.path("statements").isArray()) return false;
            List<String> statements = JSON.readValue(root.path("statements").toString(),
                    new TypeReference<List<String>>() { });
            return expectedDigest.equals(installManifestSha256(
                    databaseName, schemaName, releaseSqlSha256, statements));
        } catch (java.io.IOException | IllegalArgumentException invalidSnapshot) {
            return false;
        }
    }

    private static void appendNullableDigestPart(StringBuilder target, String value) {
        if (value == null) {
            target.append("-1:");
        } else {
            appendDigestPart(target, value);
        }
    }

    private static void appendDigestPart(StringBuilder target, String value) {
        target.append(value.length()).append(':').append(value);
    }

    static List<String> qualifyInstallStatements(String schemaName, List<String> statements) {
        if (!isSupportedDdlSchema(schemaName)) {
            throw new IllegalArgumentException("DDL 目标 schema 无效");
        }
        String qualifiedSchema = quoteIdentifier(schemaName);
        List<String> qualified = new ArrayList<>(statements.size());
        for (String statement : statements) {
            if (statement == null || statement.isBlank()) {
                throw new IllegalArgumentException("DDL 清单包含空语句");
            }
            if (statement.startsWith("CREATE TABLE ")) {
                qualified.add(qualifyFirstIdentifier(statement, "CREATE TABLE ", qualifiedSchema));
            } else if (statement.startsWith("CREATE INDEX ")
                    || statement.startsWith("CREATE UNIQUE INDEX ")) {
                String prefix = statement.startsWith("CREATE UNIQUE INDEX ")
                        ? "CREATE UNIQUE INDEX " : "CREATE INDEX ";
                // PostgreSQL creates an index in its table's schema; the index name itself
                // must not be schema-qualified in CREATE INDEX syntax.
                int on = statement.indexOf(" ON ");
                if (on < prefix.length()) throw new IllegalArgumentException("索引 DDL 格式无效");
                String indexName = statement.substring(prefix.length(), on);
                if (!isQuotedIdentifier(indexName)) throw new IllegalArgumentException("索引名称必须使用双引号");
                qualified.add(statement.substring(0, on + 4)
                        + qualifyIdentifierAfter(statement, on + 4, qualifiedSchema));
            } else if (statement.startsWith("ALTER TABLE ")) {
                String sourceQualified = qualifyFirstIdentifier(statement, "ALTER TABLE ", qualifiedSchema);
                int references = sourceQualified.indexOf(" REFERENCES ");
                if (references < 0) throw new IllegalArgumentException("外键 DDL 格式无效");
                qualified.add(qualifyIdentifierAfter(sourceQualified, references + " REFERENCES ".length(),
                        qualifiedSchema));
            } else {
                throw new IllegalArgumentException("DDL 清单包含不支持的语句类型");
            }
        }
        return List.copyOf(qualified);
    }

    private static String qualifyFirstIdentifier(String statement, String prefix, String schema) {
        if (!statement.startsWith(prefix)) throw new IllegalArgumentException("DDL 标识符前缀无效");
        return qualifyIdentifierAfter(statement, prefix.length(), schema);
    }

    private static boolean isQuotedIdentifier(String value) {
        return value.length() >= 2 && value.charAt(0) == '"'
                && value.charAt(value.length() - 1) == '"'
                && value.substring(1, value.length() - 1).indexOf('"') < 0;
    }

    private static String qualifyIdentifierAfter(String statement, int offset, String schema) {
        if (offset >= statement.length() || statement.charAt(offset) != '"') {
            throw new IllegalArgumentException("DDL 必须使用双引号包围标识符");
        }
        int end = statement.indexOf('"', offset + 1);
        if (end < 0) throw new IllegalArgumentException("DDL 标识符未闭合");
        String identifier = statement.substring(offset + 1, end);
        if (identifier.isBlank() || identifier.indexOf('"') >= 0 || identifier.indexOf((char) 0) >= 0) {
            throw new IllegalArgumentException("DDL 标识符无效");
        }
        return statement.substring(0, offset) + schema + "." + quoteIdentifier(identifier)
                + statement.substring(end + 1);
    }

    private static String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank() || identifier.length() > 63
                || identifier.indexOf('"') >= 0 || identifier.indexOf((char) 0) >= 0) {
            throw new IllegalArgumentException("PostgreSQL 标识符无效");
        }
        return "\"" + identifier + "\"";
    }

    static boolean isSupportedDdlSchema(String schemaName) {
        return schemaName != null && !schemaName.isBlank()
                && !schemaName.equals("pg_catalog")
                && !schemaName.equals("information_schema")
                && !schemaName.startsWith("pg_");
    }

    static String expectedPostgresType(String fieldCode,
                                        DataModelDraftService.FieldDefinition field) {
        if ("id".equals(fieldCode)) return "bigint";
        if (field == null) throw new IllegalArgumentException("外键目标字段不存在");
        return switch (field.fieldType()) {
            case "STRING" -> "character varying(" + (field.lengthLimit() == null ? 255 : field.lengthLimit()) + ")";
            case "TEXT" -> "text";
            case "INTEGER" -> "integer";
            case "DECIMAL" -> "numeric(18,4)";
            case "BOOLEAN" -> "boolean";
            case "DATE" -> "date";
            case "DATETIME" -> "timestamp with time zone";
            default -> throw new IllegalArgumentException("不支持的外键目标字段类型");
        };
    }

    private String inspectPhysicalTargetField(String schemaName, String tableName, String fieldCode, String expectedType) {
        PhysicalTargetField actual = jdbc.query("""
                SELECT format_type(a.atttypid, a.atttypmod) AS physical_type,
                       EXISTS (
                           SELECT 1
                             FROM pg_index i
                            WHERE i.indrelid = c.oid
                              AND i.indisunique AND i.indisvalid AND i.indisready AND i.indislive
                              AND i.indpred IS NULL AND i.indexprs IS NULL
                              AND i.indnkeyatts = 1 AND i.indkey[0] = a.attnum
                       ) AS single_column_unique
                  FROM pg_class c
                  JOIN pg_namespace n ON n.oid = c.relnamespace
                  JOIN pg_attribute a ON a.attrelid = c.oid
                 WHERE n.nspname = ?
                   AND c.relname = ? AND c.relkind IN ('r', 'p')
                   AND a.attname = ? AND a.attnum > 0 AND NOT a.attisdropped
                """, rs -> rs.next() ? new PhysicalTargetField(
                        rs.getString("physical_type"), rs.getBoolean("single_column_unique")) : null,
                schemaName, tableName, fieldCode);
        if (actual == null) return "外键目标物理字段不存在";
        if (!expectedType.equals(actual.type())) return "外键目标物理字段类型与发布快照不一致";
        if (!actual.singleColumnUnique()) return "外键目标物理字段缺少有效的单列唯一索引";
        return null;
    }

    static boolean snapshotIdentityMatches(String modelCode, String snapshotTableName,
                                            String releaseTableName) {
        return modelCode != null && snapshotTableName != null && releaseTableName != null
                && snapshotTableName.equals(releaseTableName)
                && releaseTableName.equals(DataModelDraftService.physicalTableName(modelCode));
    }

    static boolean isReleaseCurrent(String status, int modelVersion, int publishedVersion,
                                    int releaseNumber, int sourceModelVersion) {
        return "DRAFT".equals(status) && modelVersion == sourceModelVersion + 1
                && publishedVersion == releaseNumber;
    }

    private boolean verifyTargetReleaseContract(long modelId, String modelCode,
                                                 String expectedTable, Release release) {
        if (release == null || !expectedTable.equals(release.tableName())
                || !DataModelDraftService.verifyReleaseSnapshot(
                        release.tableName(), release.sqlSha256(), release.snapshot())) return false;
        ModelState targetState = jdbc.query("""
                SELECT model_code, status, version, published_version
                  FROM duno_data_model WHERE id = ?
                """, rs -> rs.next() ? new ModelState(rs.getString("model_code"),
                rs.getString("status"), rs.getInt("version"), rs.getInt("published_version")) : null,
                modelId);
        if (targetState == null || !modelCode.equals(targetState.modelCode())
                || !isReleaseCurrent(targetState.status(), targetState.version(),
                        targetState.publishedVersion(), release.releaseNumber(),
                        release.sourceModelVersion())) return false;
        try {
            var root = JSON.readTree(release.snapshot());
            if (!modelCode.equals(root.path("modelCode").asText(null))
                    || !snapshotIdentityMatches(modelCode, root.path("tableName").asText(null), expectedTable)) return false;
            List<DataModelDraftService.FieldDefinition> fields = readFields(release.snapshot());
            List<DataModelDraftService.IndexDefinition> indexes = root.has("indexes")
                    ? JSON.readValue(root.path("indexes").toString(),
                            new TypeReference<List<DataModelDraftService.IndexDefinition>>() { }) : List.of();
            List<DataModelDraftService.ModelRelationDefinition> relations = root.has("relations")
                    ? JSON.readValue(root.path("relations").toString(),
                            new TypeReference<List<DataModelDraftService.ModelRelationDefinition>>() { }) : List.of();
            DataModelDraftService.validateIndexes(fields, indexes);
            Map<Long, String> targetCodes = new LinkedHashMap<>();
            for (var relation : relations) {
                if (relation == null || relation.targetModelId() < 1) return false;
                targetCodes.computeIfAbsent(relation.targetModelId(), targetId -> {
                    requireModelWithinCurrentScope(targetId);
                    return jdbc.queryForObject("SELECT model_code FROM duno_data_model WHERE id = ?",
                            String.class, targetId);
                });
            }
            var summary = new DataModelDraftService.ModelSummary(modelId, modelCode,
                    root.path("modelName").asText(""), root.path("description").asText(""),
                    "DRAFT", release.sourceModelVersion(), fields.size(), java.time.Instant.EPOCH);
            List<String> statements = new ArrayList<>(
                    DataModelDraftService.renderCreateTableStatements(summary, fields, indexes));
            statements.addAll(renderRelationStatements(modelCode, relations, targetCodes));
            return root.path("sql").asText("").equals(String.join("\n", statements));
        } catch (java.io.IOException | IllegalArgumentException invalidContract) {
            return false;
        }
    }

    private static List<DataModelDraftService.FieldDefinition> readFields(String snapshot) {
        try {
            var root = JSON.readTree(snapshot);
            List<DataModelDraftService.FieldDefinition> fields = root.has("fields")
                    ? JSON.readValue(root.path("fields").toString(),
                            new TypeReference<List<DataModelDraftService.FieldDefinition>>() { }) : List.of();
            DataModelDraftService.validateFields(fields);
            return fields;
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("关系目标发布字段无法读取", invalidSnapshot);
        }
    }

    static String validateRelation(List<DataModelDraftService.FieldDefinition> sourceFields,
                                  DataModelDraftService.ModelRelationDefinition relation,
                                  List<DataModelDraftService.FieldDefinition> targetFields) {
        if (relation == null || sourceFields == null || targetFields == null
                || relation.relationCode() == null
                || !relation.relationCode().matches("[a-z][a-z0-9_]{0,47}")
                || relation.sourceFieldCode() == null
                || !relation.sourceFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                || relation.targetFieldCode() == null
                || !relation.targetFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                || relation.onDelete() == null || relation.onUpdate() == null
                || !ACTIONS.contains(relation.onDelete()) || !ACTIONS.contains(relation.onUpdate())) {
            return "发布快照包含无效的外键关系定义";
        }
        RelationField source = field(sourceFields, relation.sourceFieldCode());
        RelationField target = field(targetFields, relation.targetFieldCode());
        if (source == null || target == null) return "外键关系引用了发布快照中不存在的字段：" + relation.relationCode();
        if (!target.unique()) return "外键目标字段不再具备单列唯一性：" + relation.relationCode();
        if (("SET NULL".equals(relation.onDelete()) || "SET NULL".equals(relation.onUpdate()))
                && source.required()) {
            return "必填外键源字段不能配置 SET NULL：" + relation.relationCode();
        }
        if (!source.type().equals(target.type()) || !java.util.Objects.equals(source.length(), target.length())) {
            return "外键源/目标字段类型或长度不兼容：" + relation.relationCode();
        }
        return null;
    }

    private static RelationField field(List<DataModelDraftService.FieldDefinition> fields, String code) {
        if ("id".equals(code)) return new RelationField("BIGINT", null, true, true);
        return fields.stream().filter(item -> item.fieldCode().equals(code))
                .map(item -> new RelationField(item.fieldType(), item.lengthLimit(),
                        item.uniqueValue(), item.required()))
                .findFirst().orElse(null);
    }

    static List<String> renderRelationStatements(String sourceModelCode,
            List<DataModelDraftService.ModelRelationDefinition> relations, Map<Long, String> targetModelCodes) {
        if (sourceModelCode == null || relations == null || targetModelCodes == null) {
            throw new IllegalArgumentException("模型关系 SQL 输入不能为空");
        }
        String sourceTable = DataModelDraftService.physicalTableName(sourceModelCode);
        List<String> statements = new ArrayList<>();
        for (var relation : relations) {
            if (relation == null || !targetModelCodes.containsKey(relation.targetModelId())
                    || relation.onDelete() == null || relation.onUpdate() == null
                    || !ACTIONS.contains(relation.onDelete()) || !ACTIONS.contains(relation.onUpdate())
                    || relation.relationCode() == null
                    || !relation.relationCode().matches("[a-z][a-z0-9_]{0,47}")
                    || relation.sourceFieldCode() == null
                    || !relation.sourceFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || relation.targetFieldCode() == null
                    || !relation.targetFieldCode().matches("[a-z][a-z0-9_]{0,62}")) {
                throw new IllegalArgumentException("模型关系定义或目标模型编码无效");
            }
            String targetTable = DataModelDraftService.physicalTableName(targetModelCodes.get(relation.targetModelId()));
            String constraint = "duno_fk_" + sha256(sourceModelCode + ":" + relation.relationCode()).substring(0, 24);
            statements.add("ALTER TABLE \"" + sourceTable + "\" ADD CONSTRAINT \"" + constraint
                    + "\" FOREIGN KEY (\"" + relation.sourceFieldCode() + "\") REFERENCES \""
                    + targetTable + "\" (\"" + relation.targetFieldCode() + "\") ON DELETE "
                    + relation.onDelete() + " ON UPDATE " + relation.onUpdate() + ";");
        }
        return List.copyOf(statements);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new io.duno.server.identity.IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new io.duno.server.identity.IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new io.duno.server.identity.IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private void requireModelWithinCurrentScope(long modelId) {
        Long creatorId = jdbc.queryForObject(
                "SELECT created_by FROM duno_data_model WHERE id = ?", Long.class, modelId);
        if (creatorId == null) {
            if (dataScopes.currentUserScope().all()) return;
            throw new io.duno.server.identity.IdentityAccessDeniedException(
                    "数据模型缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private record TaskInstallTarget(long id, long modelId, String status, boolean executionEnabled,
                                     Integer releaseNumber, String releaseSha256, String tableName,
                                     String manifestSha256, String databaseName, String schemaName,
                                     String manifestSnapshot) { }
    private record InstallManifestSnapshot(int formatVersion, List<String> statements) { }
    private record ModelState(String modelCode, String status, int version, int publishedVersion) { }
    private record DdlEnvironment(String databaseName, String schemaName,
                                  boolean schemaCreatePrivilege) { }
    private record PhysicalTargetField(String type, boolean singleColumnUnique) { }
    private record RelationField(String type, Integer length, boolean unique, boolean required) { }
    private record Release(int releaseNumber, int sourceModelVersion, String tableName,
                           String sqlSha256, String snapshot) { }

    public record InstallManifestBinding(long taskId, long modelId, int releaseNumber,
                                         String installManifestSha256, String databaseName,
                                         String targetSchema, int statementCount,
                                         boolean integrityVerified, boolean executionAvailable, boolean newlyBound) { }

    public record Dependency(long targetModelId, String targetTable, Integer targetReleaseNumber,
                             boolean releaseIntegrityVerified, boolean physicalTablePresent,
                             boolean providedByThisPlan) { }

    public record ReleaseDdlPlan(long modelId, int releaseNumber, String tableName,
                                 String sqlSha256, String installManifestSha256,
                                 String databaseName, String targetSchema, boolean schemaCreatePrivilege,
                                 boolean releaseIntegrityVerified, boolean canonicalSqlVerified,
                                 boolean releaseCurrent, boolean sourceTablePresent, List<String> statements,
                                 List<Dependency> dependencies, List<String> blockers,
                                 boolean executionAvailable) { }
}
