package io.duno.server.developer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

/**
 * Declarative model relationship catalog. SQL is rendered for review only;
 * this service never executes DDL or changes physical database schemas.
 */
@Service
public class DataModelRelationService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ACTIONS = Set.of("NO ACTION", "RESTRICT", "CASCADE", "SET NULL");
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public DataModelRelationService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                    UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public List<RelationDefinition> list(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireModel(modelId);
        List<RelationDefinition> relations = load(modelId);
        relations.forEach(relation -> requireModel(relation.targetModelId()));
        return relations;
    }

    @Transactional
    public List<RelationDefinition> replace(long modelId, int expectedVersion, List<RelationDefinition> relations) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        requireModel(modelId);
        if (relations == null || relations.size() > 50) {
            throw new IllegalArgumentException("模型关系数量必须在0到50之间");
        }
        Integer currentVersion = jdbc.queryForObject(
                "SELECT version FROM duno_data_model WHERE id = ? AND status = 'DRAFT' FOR UPDATE",
                Integer.class, modelId);
        if (currentVersion == null || currentVersion != expectedVersion) {
            throw new IllegalStateException("模型版本已变化，请刷新后重试");
        }
        validate(modelId, relations);
        jdbc.update("DELETE FROM duno_data_model_relation WHERE source_model_id = ?", modelId);
        for (RelationDefinition relation : relations) {
            jdbc.update("""
                    INSERT INTO duno_data_model_relation
                        (source_model_id, target_model_id, relation_code, source_field_code,
                         target_field_code, on_delete, on_update, sort_order)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, modelId, relation.targetModelId(), relation.relationCode(),
                    relation.sourceFieldCode(), relation.targetFieldCode(),
                    relation.onDelete(), relation.onUpdate(), relation.sortOrder());
        }
        jdbc.update("UPDATE duno_data_model SET version = version + 1, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                modelId);
        return load(modelId);
    }

    @Transactional(readOnly = true)
    public RelationSqlPreview preview(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        String sourceCode = requireModel(modelId);
        List<RelationDefinition> relations = load(modelId);
        List<String> statements = new ArrayList<>();
        for (RelationDefinition relation : relations) {
            String targetCode = requireModel(relation.targetModelId());
            String sourceTable = physicalTableName(sourceCode);
            String targetTable = physicalTableName(targetCode);
            String constraint = physicalConstraintName(sourceCode, relation.relationCode());
            statements.add("ALTER TABLE " + sourceTable + " ADD CONSTRAINT " + constraint
                    + " FOREIGN KEY (" + relation.sourceFieldCode() + ") REFERENCES "
                    + targetTable + " (" + relation.targetFieldCode() + ") ON DELETE "
                    + relation.onDelete() + " ON UPDATE " + relation.onUpdate() + ";");
        }
        return new RelationSqlPreview(List.copyOf(statements), relationPreviewNotes());
    }

    @Transactional(readOnly = true)
    public RelationSchemaDrift schemaDrift(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        String sourceCode = requireModel(modelId);
        String sourceTable = physicalTableName(sourceCode);
        ReleaseContract release = jdbc.query("""
                SELECT table_name, sql_sha256, snapshot::text AS snapshot
                  FROM duno_data_model_release
                 WHERE model_id = ? ORDER BY release_number DESC LIMIT 1
                """, rs -> {
            if (!rs.next()) return null;
            String table = rs.getString("table_name");
            String digest = rs.getString("sql_sha256");
            String snapshot = rs.getString("snapshot");
            if (!DataModelDraftService.verifyReleaseSnapshot(table, digest, snapshot)) {
                throw new IllegalStateException("已发布模型快照完整性校验失败，已阻止外键漂移检查");
            }
            try {
                var root = JSON.readTree(snapshot);
                List<RelationDefinition> expected = root.has("relations")
                        ? JSON.convertValue(root.path("relations"), new TypeReference<List<RelationDefinition>>() { })
                        : List.of();
                return new ReleaseContract(table, expected);
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("发布快照中的关系定义无法读取", invalid);
            }
        }, modelId);
        if (release == null) {
            return new RelationSchemaDrift(modelId, "NOT_PUBLISHED", false, List.of(),
                    List.of("模型尚无已发布版本，暂无外键物理结构契约。"));
        }
        List<ActualForeignKey> actual = jdbc.query("""
                SELECT con.conname AS constraint_name,
                       src.relname AS source_table, dst.relname AS target_table,
                       (SELECT string_agg(att.attname, ',' ORDER BY key_column.ordinality)
                          FROM unnest(con.conkey) WITH ORDINALITY key_column(attnum, ordinality)
                          JOIN pg_attribute att ON att.attrelid = con.conrelid
                                               AND att.attnum = key_column.attnum) AS source_fields,
                       (SELECT string_agg(att.attname, ',' ORDER BY key_column.ordinality)
                          FROM unnest(con.confkey) WITH ORDINALITY key_column(attnum, ordinality)
                          JOIN pg_attribute att ON att.attrelid = con.confrelid
                                               AND att.attnum = key_column.attnum) AS target_fields,
                       CASE con.confdeltype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT'
                            WHEN 'c' THEN 'CASCADE' WHEN 'n' THEN 'SET NULL' ELSE 'SET DEFAULT' END AS on_delete,
                       CASE con.confupdtype WHEN 'a' THEN 'NO ACTION' WHEN 'r' THEN 'RESTRICT'
                            WHEN 'c' THEN 'CASCADE' WHEN 'n' THEN 'SET NULL' ELSE 'SET DEFAULT' END AS on_update,
                       con.convalidated AS validated
                  FROM pg_constraint con
                  JOIN pg_class src ON src.oid = con.conrelid
                  JOIN pg_namespace ns ON ns.oid = src.relnamespace
                  JOIN pg_class dst ON dst.oid = con.confrelid
                  JOIN pg_namespace dstns ON dstns.oid = dst.relnamespace
                 WHERE con.contype = 'f' AND ns.nspname = current_schema()
                   AND dstns.nspname = current_schema()
                   AND src.relname = ?
                """, (rs, rowNum) -> new ActualForeignKey(rs.getString("constraint_name"),
                rs.getString("source_table"), rs.getString("target_table"),
                rs.getString("source_fields"), rs.getString("target_fields"),
                rs.getString("on_delete"), rs.getString("on_update"), rs.getBoolean("validated")),
                sourceTable);
        List<ExpectedForeignKey> expected = new ArrayList<>();
        for (RelationDefinition relation : release.relations()) {
            String targetCode = requireModel(relation.targetModelId());
            expected.add(new ExpectedForeignKey(physicalConstraintName(sourceCode, relation.relationCode()),
                    sourceTable, physicalTableName(targetCode), relation.sourceFieldCode(),
                    relation.targetFieldCode(), relation.onDelete(), relation.onUpdate()));
        }
        List<RelationDrift> differences = comparePhysicalRelations(expected, actual);
        return new RelationSchemaDrift(modelId, differences.isEmpty() ? "IN_SYNC" : "DRIFTED",
                true, differences, List.of("仅检查发布快照中声明的单列外键、目标表/字段、引用动作和 validated 状态。",
                        "本检查只读；不创建、删除或修复外键。额外外键会报告为 UNEXPECTED。"));
    }

    static List<RelationDrift> comparePhysicalRelations(
            List<ExpectedForeignKey> expected, List<ActualForeignKey> actual) {
        if (expected == null || actual == null) throw new IllegalArgumentException("外键比对输入不能为空");
        java.util.Map<String, ActualForeignKey> actualByName = new java.util.LinkedHashMap<>();
        for (ActualForeignKey key : actual) {
            if (key == null || key.constraintName() == null
                    || actualByName.put(key.constraintName(), key) != null) {
                throw new IllegalArgumentException("物理外键名称为空或重复");
            }
        }
        List<RelationDrift> differences = new ArrayList<>();
        for (ExpectedForeignKey key : expected) {
            ActualForeignKey found = actualByName.remove(key.constraintName());
            if (found == null) {
                differences.add(new RelationDrift(key.constraintName(), "MISSING",
                        key.sourceTable(), null, key.targetTable(), null,
                        key.sourceField(), null, key.targetField(), null,
                        key.onDelete(), null, key.onUpdate(), null));
                continue;
            }
            boolean match = key.sourceTable().equals(found.sourceTable())
                    && key.targetTable().equals(found.targetTable())
                    && key.sourceField().equals(found.sourceFields())
                    && key.targetField().equals(found.targetFields())
                    && key.onDelete().equals(found.onDelete())
                    && key.onUpdate().equals(found.onUpdate()) && found.validated();
            if (!match) {
                differences.add(new RelationDrift(key.constraintName(), "MISMATCH",
                        key.sourceTable(), found.sourceTable(), key.targetTable(), found.targetTable(),
                        key.sourceField(), found.sourceFields(), key.targetField(), found.targetFields(),
                        key.onDelete(), found.onDelete(), key.onUpdate(), found.onUpdate()));
            }
        }
        for (ActualForeignKey key : actualByName.values()) {
            differences.add(new RelationDrift(key.constraintName(), "UNEXPECTED",
                    null, key.sourceTable(), null, key.targetTable(),
                    null, key.sourceFields(), null, key.targetFields(),
                    null, key.onDelete(), null, key.onUpdate()));
        }
        return List.copyOf(differences);
    }

    static void validateSetNullCompatibility(boolean sourceFieldRequired, String onDelete, String onUpdate) {
        if (sourceFieldRequired && ("SET NULL".equals(onDelete) || "SET NULL".equals(onUpdate))) {
            throw new IllegalArgumentException("必填源字段不能配置 SET NULL");
        }
    }

    static List<String> relationPreviewNotes() {
        return List.of(
                "仅生成供审查的 PostgreSQL 外键 SQL，不执行任何 DDL。",
                "ON DELETE / ON UPDATE 描述物理外键动作，不代表平台记录软删除或恢复已实现相同级联行为。",
                "目标字段必须是平台 id 或单列唯一字段；目标模型必须已有发布版本。",
                "外键新增/变更可能扫描数据并持有锁，实际执行前必须进行独立审批和数据校验。");
    }

    static boolean hasUniqueRelationSourceFields(List<RelationDefinition> relations) {
        if (relations == null) return false;
        Set<String> sourceFields = new HashSet<>();
        for (RelationDefinition relation : relations) {
            if (relation == null || relation.sourceFieldCode() == null
                    || !sourceFields.add(relation.sourceFieldCode())) return false;
        }
        return true;
    }

    private void validate(long sourceModelId, List<RelationDefinition> relations) {
        if (!hasUniqueRelationSourceFields(relations)) {
            throw new IllegalArgumentException("一个关联源字段只能指向一个目标字段");
        }
        Set<String> codes = new HashSet<>();
        Set<String> pairs = new HashSet<>();
        for (RelationDefinition relation : relations) {
            if (relation == null || relation.relationCode() == null
                    || !relation.relationCode().matches("[a-z][a-z0-9_]{0,47}")
                    || relation.sourceFieldCode() == null
                    || !relation.sourceFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || relation.targetFieldCode() == null
                    || !relation.targetFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || relation.targetModelId() < 1 || relation.sortOrder() < 0
                    || !ACTIONS.contains(relation.onDelete()) || !ACTIONS.contains(relation.onUpdate())) {
                throw new IllegalArgumentException("模型关系定义无效");
            }
            if (!codes.add(relation.relationCode())
                    || !pairs.add(relation.targetModelId() + ":" + relation.sourceFieldCode()
                    + ":" + relation.targetFieldCode())) {
                throw new IllegalArgumentException("模型关系编码或字段映射重复");
            }
            boolean sourceFieldRequired = "id".equals(relation.sourceFieldCode())
                    || fieldRequired(sourceModelId, relation.sourceFieldCode());
            validateSetNullCompatibility(sourceFieldRequired, relation.onDelete(), relation.onUpdate());
            FieldShape source = field(sourceModelId, relation.sourceFieldCode(), false);
            FieldShape target = field(relation.targetModelId(), relation.targetFieldCode(), true);
            if (!compatibleFieldShapes(source.type(), source.length(), target.type(), target.length())) {
                throw new IllegalArgumentException("外键源字段与目标字段类型或长度不兼容");
            }
            Integer published = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM duno_data_model_release WHERE model_id = ?",
                    Integer.class, relation.targetModelId());
            if (published == null || published == 0) {
                throw new IllegalArgumentException("外键目标模型必须至少有一个已发布版本");
            }
        }
    }

    static boolean compatibleFieldShapes(String sourceType, Integer sourceLength,
                                          String targetType, Integer targetLength) {
        boolean sameType = sourceType.equals(targetType);
        // PostgreSQL supports integer-to-bigint foreign-key equality; the model's platform id is BIGINT.
        boolean integerToId = "INTEGER".equals(sourceType) && "BIGINT".equals(targetType);
        boolean sameLength = java.util.Objects.equals(sourceLength, targetLength);
        return (sameType || integerToId) && sameLength;
    }

    private FieldShape field(long modelId, String code, boolean target) {
        if ("id".equals(code)) return new FieldShape("BIGINT", null);
        if (target) return publishedTargetField(modelId, code);
        return jdbc.query("""
                SELECT field_type, length_limit
                  FROM duno_data_model_field WHERE model_id = ? AND field_code = ?
                """, rs -> {
            if (!rs.next()) throw new IllegalArgumentException("模型关系引用了不存在的字段: " + code);
            return new FieldShape(rs.getString("field_type"), (Integer) rs.getObject("length_limit"));
        }, modelId, code);
    }

    private FieldShape publishedTargetField(long modelId, String code) {
        Map<String, Object> model = jdbc.query("""
                SELECT model_code, status, published_version
                  FROM duno_data_model WHERE id = ? FOR SHARE
                """, rs -> rs.next() ? java.util.Map.of(
                "modelCode", rs.getString("model_code"),
                "status", rs.getString("status"),
                "releaseNumber", rs.getInt("published_version")) : null, modelId);
        if (model == null || "ARCHIVED".equals(model.get("status"))) {
            throw new IllegalArgumentException("外键目标模型不存在或已归档");
        }
        if (!(model.get("releaseNumber") instanceof Number releaseNumber)
                || releaseNumber.intValue() < 1) {
            throw new IllegalArgumentException("外键目标模型必须有有效的已发布版本");
        }
        Map<String, Object> release = jdbc.query("""
                SELECT table_name, sql_sha256, snapshot::text AS snapshot
                  FROM duno_data_model_release WHERE model_id = ? AND release_number = ?
                """, rs -> rs.next() ? java.util.Map.of(
                "tableName", rs.getString("table_name"),
                "digest", rs.getString("sql_sha256"),
                "snapshot", rs.getString("snapshot")) : null,
                modelId, releaseNumber.intValue());
        if (release == null) throw new IllegalArgumentException("外键目标模型发布版本记录不存在");
        String tableName = (String) release.get("tableName");
        String digest = (String) release.get("digest");
        String snapshot = (String) release.get("snapshot");
        String modelCode = (String) model.get("modelCode");
        if (!DataModelDraftService.verifyReleaseSnapshot(tableName, digest, snapshot)
                || !DataModelDraftService.physicalTableName(modelCode).equals(tableName)) {
            throw new IllegalStateException("外键目标模型发布快照完整性校验失败");
        }
        try {
            var root = JSON.readTree(snapshot);
            if (!modelCode.equals(root.path("modelCode").asText(null))
                    || !tableName.equals(root.path("tableName").asText(null))) {
                throw new IllegalStateException("外键目标模型发布快照身份不一致");
            }
            List<DataModelDraftService.FieldDefinition> fields = JSON.readValue(
                    root.path("fields").toString(),
                    new TypeReference<List<DataModelDraftService.FieldDefinition>>() { });
            return publishedTargetFieldShape(fields, code);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("外键目标模型发布字段快照无法读取", invalidSnapshot);
        }
    }

    static FieldShape publishedTargetFieldShape(
            List<DataModelDraftService.FieldDefinition> fields, String code) {
        if (fields == null || code == null) {
            throw new IllegalArgumentException("外键目标字段发布定义无效");
        }
        DataModelDraftService.FieldDefinition field = fields.stream()
                .filter(candidate -> code.equals(candidate.fieldCode()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException(
                        "外键目标字段不存在于当前已发布版本: " + code));
        if (!field.uniqueValue()) {
            throw new IllegalArgumentException("外键目标字段必须是已发布版本中的单列唯一字段或平台 id");
        }
        return new FieldShape(field.fieldType(), field.lengthLimit());
    }

    private Boolean fieldRequired(long modelId, String code) {
        return jdbc.queryForObject("""
                SELECT required FROM duno_data_model_field
                 WHERE model_id = ? AND field_code = ?
                """, Boolean.class, modelId, code);
    }

    private String requireModel(long id) {
        if (id < 1) throw new IllegalArgumentException("模型ID必须大于0");
        ModelOwner model = jdbc.query("""
                SELECT model_code, created_by FROM duno_data_model WHERE id = ?
                """, rs -> rs.next() ? new ModelOwner(rs.getString("model_code"),
                (Long) rs.getObject("created_by")) : null, id);
        if (model == null) throw new IllegalArgumentException("数据模型不存在");
        if (model.creatorId() == null) {
            if (!dataScopes.currentUserScope().all()) {
                throw new io.duno.server.identity.IdentityAccessDeniedException(
                        "数据模型缺少有效创建者，已拒绝访问");
            }
        } else {
            dataScopes.requireUserWithinCurrentScope(model.creatorId());
        }
        return model.modelCode();
    }

    private record ModelOwner(String modelCode, Long creatorId) { }

    private List<RelationDefinition> load(long modelId) {
        return jdbc.query("""
                SELECT relation_code, target_model_id, source_field_code, target_field_code,
                       on_delete, on_update, sort_order
                  FROM duno_data_model_relation WHERE source_model_id = ?
                 ORDER BY sort_order, id
                """, (rs, n) -> new RelationDefinition(rs.getString("relation_code"),
                rs.getLong("target_model_id"), rs.getString("source_field_code"),
                rs.getString("target_field_code"), rs.getString("on_delete"),
                rs.getString("on_update"), rs.getInt("sort_order")), modelId);
    }

    private static String physicalTableName(String code) {
        return "duno_biz_" + code.substring(0, Math.min(code.length(), 42)) + "_" + digest(code).substring(0, 8);
    }

    private static String physicalConstraintName(String modelCode, String relationCode) {
        return "duno_fk_" + digest(modelCode + ":" + relationCode).substring(0, 24);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record ReleaseContract(String tableName, List<RelationDefinition> relations) { }
    record ExpectedForeignKey(String constraintName, String sourceTable, String targetTable,
                               String sourceField, String targetField, String onDelete, String onUpdate) { }
    record ActualForeignKey(String constraintName, String sourceTable, String targetTable,
                            String sourceFields, String targetFields, String onDelete,
                            String onUpdate, boolean validated) { }
    public record RelationDrift(String constraintName, String status,
                                String expectedSourceTable, String actualSourceTable,
                                String expectedTargetTable, String actualTargetTable,
                                String expectedSourceField, String actualSourceField,
                                String expectedTargetField, String actualTargetField,
                                String expectedOnDelete, String actualOnDelete,
                                String expectedOnUpdate, String actualOnUpdate) { }
    public record RelationSchemaDrift(long modelId, String status, boolean releaseIntegrityVerified,
                                      List<RelationDrift> differences, List<String> notes) { }
    record FieldShape(String type, Integer length) { }
    public record RelationDefinition(String relationCode, long targetModelId, String sourceFieldCode,
                                     String targetFieldCode, String onDelete, String onUpdate, int sortOrder) { }
    public record RelationSqlPreview(List<String> statements, List<String> notes) { }
}
