package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Declarative model relationship catalog. SQL is rendered for review only;
 * this service never executes DDL or changes physical database schemas.
 */
@Service
public class DataModelRelationService {
    private static final Set<String> ACTIONS = Set.of("NO ACTION", "RESTRICT", "CASCADE", "SET NULL");
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;

    public DataModelRelationService(JdbcTemplate jdbc, PermissionAuthorizationService authorization) {
        this.jdbc = jdbc;
        this.authorization = authorization;
    }

    @Transactional(readOnly = true)
    public List<RelationDefinition> list(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireModel(modelId);
        return load(modelId);
    }

    @Transactional
    public List<RelationDefinition> replace(long modelId, int expectedVersion, List<RelationDefinition> relations) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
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
        return new RelationSqlPreview(List.copyOf(statements),
                List.of("仅生成供审查的 PostgreSQL 外键 SQL，不执行任何 DDL。",
                        "目标字段必须是平台 id 或单列唯一字段；目标模型必须已有发布版本。",
                        "外键新增/变更可能扫描数据并持有锁，实际执行前必须进行独立审批和数据校验。"));
    }

    private void validate(long sourceModelId, List<RelationDefinition> relations) {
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
            if ("SET NULL".equals(relation.onDelete()) || "SET NULL".equals(relation.onUpdate())) {
                Boolean required = "id".equals(relation.sourceFieldCode()) || fieldRequired(sourceModelId, relation.sourceFieldCode());
                if (required) throw new IllegalArgumentException("必填源字段不能配置 SET NULL");
            }
            FieldShape source = field(sourceModelId, relation.sourceFieldCode(), false);
            FieldShape target = field(relation.targetModelId(), relation.targetFieldCode(), true);
            if (!source.type().equals(target.type()) || !java.util.Objects.equals(source.length(), target.length())) {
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

    private FieldShape field(long modelId, String code, boolean target) {
        if ("id".equals(code)) return new FieldShape("BIGINT", null);
        return jdbc.query("""
                SELECT field_type, length_limit, unique_value
                  FROM duno_data_model_field WHERE model_id = ? AND field_code = ?
                """, rs -> {
            if (!rs.next()) throw new IllegalArgumentException("模型关系引用了不存在的字段: " + code);
            if (target && !rs.getBoolean("unique_value")) {
                throw new IllegalArgumentException("外键目标字段必须是单列唯一字段或平台 id");
            }
            return new FieldShape(rs.getString("field_type"), (Integer) rs.getObject("length_limit"));
        }, modelId, code);
    }

    private Boolean fieldRequired(long modelId, String code) {
        return jdbc.queryForObject("""
                SELECT required FROM duno_data_model_field
                 WHERE model_id = ? AND field_code = ?
                """, Boolean.class, modelId, code);
    }

    private String requireModel(long id) {
        return jdbc.queryForObject("SELECT model_code FROM duno_data_model WHERE id = ?", String.class, id);
    }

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

    private record FieldShape(String type, Integer length) { }
    public record RelationDefinition(String relationCode, long targetModelId, String sourceFieldCode,
                                     String targetFieldCode, String onDelete, String onUpdate, int sortOrder) { }
    public record RelationSqlPreview(List<String> statements, List<String> notes) { }
}
