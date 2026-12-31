package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Set;
import java.time.Instant;

/**
 * Manages safe, metadata-only data-model drafts. This service intentionally does not
 * execute DDL; publishing physical tables will be a separate reviewed capability.
 */
@Service
public class DataModelDraftService {
    private static final int MAX_FIELDS = 100;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> RESERVED_FIELD_CODES = Set.of(
            "id", "created_at", "updated_at", "created_by", "updated_by",
            "deleted_at", "tenant_id", "version");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public DataModelDraftService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                 UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public List<ModelSummary> list() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        return jdbc.query("""
                WITH RECURSIVE actor_department_tree(id) AS (
                    SELECT id FROM duno_department WHERE id = ?
                    UNION
                    SELECT child.id FROM duno_department child
                    JOIN actor_department_tree parent ON child.parent_id = parent.id
                    WHERE child.status = 'ACTIVE'
                )
                SELECT m.id, m.model_code, m.model_name, m.description, m.status,
                       m.version, COUNT(f.id) AS field_count, m.updated_at
                  FROM duno_data_model m
                  LEFT JOIN duno_user creator_user ON creator_user.id = m.created_by
                  LEFT JOIN duno_data_model_field f ON f.model_id = m.id
                 WHERE (? = TRUE OR m.created_by = ?
                        OR (? = TRUE AND creator_user.department_id = ?)
                        OR (? = TRUE AND creator_user.department_id IN (SELECT id FROM actor_department_tree)))
                 GROUP BY m.id
                 ORDER BY m.updated_at DESC, m.id DESC
                """, (rs, rowNum) -> new ModelSummary(
                rs.getLong("id"), rs.getString("model_code"), rs.getString("model_name"),
                rs.getString("description"), rs.getString("status"), rs.getInt("version"),
                rs.getInt("field_count"), rs.getTimestamp("updated_at").toInstant()),
                scope.departmentId(), scope.all(), scope.actorId(), scope.department(),
                scope.departmentId(), scope.departmentTree());
    }

    @Transactional(readOnly = true)
    public ModelDetail get(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        return findDetail(modelId);
    }

    private ModelDetail findDetail(long modelId) {
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
        ModelSummary model = findSummary(modelId);
        List<FieldDefinition> fields = jdbc.query("""
                SELECT field_code, field_name, field_type, required, unique_value, length_limit, sort_order, sensitive
                  FROM duno_data_model_field
                 WHERE model_id = ?
                 ORDER BY sort_order, id
                """, (rs, rowNum) -> new FieldDefinition(
                rs.getString("field_code"), rs.getString("field_name"), rs.getString("field_type"),
                rs.getBoolean("required"), rs.getBoolean("unique_value"),
                (Integer) rs.getObject("length_limit"), rs.getInt("sort_order"), rs.getBoolean("sensitive")), modelId);
        List<IndexDefinition> indexes = jdbc.query("""
                SELECT index_code, field_codes::text AS field_codes, unique_value, sort_order
                  FROM duno_data_model_index
                 WHERE model_id = ?
                 ORDER BY sort_order, id
                """, (rs, rowNum) -> {
            try {
                return new IndexDefinition(rs.getString("index_code"),
                        JSON.readValue(rs.getString("field_codes"), new TypeReference<List<String>>() { }),
                        rs.getBoolean("unique_value"), rs.getInt("sort_order"));
            } catch (java.io.IOException invalidMetadata) {
                throw new IllegalStateException("模型索引元数据无法读取", invalidMetadata);
            }
        }, modelId);
        return new ModelDetail(model, fields, indexes);
    }

    /**
     * Compares the latest immutable release contract with the physical PostgreSQL table.
     * This is read-only: it never repairs or executes DDL.
     */
    @Transactional(readOnly = true)
    public ModelSchemaDrift schemaDrift(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        ModelSummary model = findSummary(modelId);
        return jdbc.query("""
                SELECT table_name, sql_sha256, snapshot::text AS snapshot
                  FROM duno_data_model_release
                 WHERE model_id = ? ORDER BY release_number DESC LIMIT 1
                """, rs -> {
            if (!rs.next()) {
                return new ModelSchemaDrift(modelId, null, "NOT_PUBLISHED", false, List.of(), List.of(),
                        List.of("模型尚无已发布版本，暂时没有物理结构契约可供比对。"));
            }
            String table = rs.getString("table_name");
            String digest = rs.getString("sql_sha256");
            String snapshot = rs.getString("snapshot");
            if (!verifyReleaseSnapshot(table, digest, snapshot)) {
                throw new IllegalStateException("已发布模型快照完整性校验失败，已阻止物理结构比对");
            }
            Integer tableCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.tables
                     WHERE table_schema = current_schema() AND table_name = ?
                       AND table_type = 'BASE TABLE'
                    """, Integer.class, table);
            if (tableCount == null || tableCount == 0) {
                return new ModelSchemaDrift(modelId, table, "TABLE_MISSING", true, List.of(), List.of(),
                        List.of("已发布表在当前 schema 中不存在；本检查不会自动创建表。"));
            }
            java.util.Set<String> uniqueColumns = new java.util.HashSet<>(jdbc.query("""
                    SELECT kcu.column_name
                      FROM information_schema.table_constraints tc
                      JOIN information_schema.key_column_usage kcu
                        ON kcu.constraint_catalog = tc.constraint_catalog
                       AND kcu.constraint_schema = tc.constraint_schema
                       AND kcu.constraint_name = tc.constraint_name
                       AND kcu.table_schema = tc.table_schema
                       AND kcu.table_name = tc.table_name
                     WHERE tc.constraint_type = 'UNIQUE'
                       AND tc.table_schema = current_schema() AND tc.table_name = ?
                       AND (SELECT COUNT(*) FROM information_schema.key_column_usage k2
                             WHERE k2.constraint_catalog = tc.constraint_catalog
                               AND k2.constraint_schema = tc.constraint_schema
                               AND k2.constraint_name = tc.constraint_name
                               AND k2.table_schema = tc.table_schema
                               AND k2.table_name = tc.table_name) = 1
                    """, (rs2, rowNum) -> rs2.getString("column_name"), table));
            java.util.Set<String> primaryKeyColumns = new java.util.HashSet<>(jdbc.query("""
                    SELECT kcu.column_name
                      FROM information_schema.table_constraints tc
                      JOIN information_schema.key_column_usage kcu
                        ON kcu.constraint_catalog = tc.constraint_catalog
                       AND kcu.constraint_schema = tc.constraint_schema
                       AND kcu.constraint_name = tc.constraint_name
                       AND kcu.table_schema = tc.table_schema
                       AND kcu.table_name = tc.table_name
                     WHERE tc.constraint_type = 'PRIMARY KEY'
                       AND tc.table_schema = current_schema() AND tc.table_name = ?
                       AND (SELECT COUNT(*) FROM information_schema.key_column_usage k2
                             WHERE k2.constraint_catalog = tc.constraint_catalog
                               AND k2.constraint_schema = tc.constraint_schema
                               AND k2.constraint_name = tc.constraint_name
                               AND k2.table_schema = tc.table_schema
                               AND k2.table_name = tc.table_name) = 1
                    """, (rs2, rowNum) -> rs2.getString("column_name"), table));
            List<ActualColumn> actual = jdbc.query("""
                    SELECT column_name, data_type, udt_name, is_nullable,
                           character_maximum_length, numeric_precision, numeric_scale
                      FROM information_schema.columns
                     WHERE table_schema = current_schema() AND table_name = ?
                     ORDER BY ordinal_position
                    """, (rs2, rowNum) -> new ActualColumn(
                    rs2.getString("column_name"), rs2.getString("data_type"),
                    rs2.getString("udt_name"), "YES".equals(rs2.getString("is_nullable")),
                    (Integer) rs2.getObject("character_maximum_length"),
                    (Integer) rs2.getObject("numeric_precision"),
                    (Integer) rs2.getObject("numeric_scale"),
                    uniqueColumns.contains(rs2.getString("column_name")),
                    primaryKeyColumns.contains(rs2.getString("column_name"))), table);
            List<ActualIndex> actualIndexes = jdbc.query("""
                    SELECT idx.relname AS index_name,
                           ix.indisunique AS unique_value,
                           ix.indisvalid AS valid_value,
                           ix.indisready AS ready_value,
                           ix.indislive AS live_value,
                           bool_or(ix.indpred IS NOT NULL) AS has_predicate,
                           bool_or(ix.indexprs IS NOT NULL) AS has_expression,
                           ix.indnatts <> ix.indnkeyatts AS has_include_columns,
                           string_agg(att.attname, ',' ORDER BY key_column.ordinality)
                               FILTER (WHERE key_column.ordinality <= ix.indnkeyatts) AS field_codes
                      FROM pg_index ix
                      JOIN pg_class tbl ON tbl.oid = ix.indrelid
                      JOIN pg_namespace ns ON ns.oid = tbl.relnamespace
                      JOIN pg_class idx ON idx.oid = ix.indexrelid
                      LEFT JOIN LATERAL unnest(ix.indkey) WITH ORDINALITY
                           AS key_column(attnum, ordinality) ON TRUE
                      LEFT JOIN pg_attribute att
                           ON att.attrelid = tbl.oid AND att.attnum = key_column.attnum
                     WHERE ns.nspname = current_schema() AND tbl.relname = ?
                       AND NOT ix.indisprimary
                       AND NOT EXISTS (SELECT 1 FROM pg_constraint con
                                        WHERE con.conindid = ix.indexrelid)
                     GROUP BY idx.relname, ix.indisunique, ix.indisvalid,
                              ix.indisready, ix.indislive, ix.indnatts, ix.indnkeyatts
                    """, (rs2, rowNum) -> {
                String codes = rs2.getString("field_codes");
                return new ActualIndex(rs2.getString("index_name"),
                        codes == null || codes.isBlank() ? List.of() : List.of(codes.split(",", -1)),
                        rs2.getBoolean("unique_value"), rs2.getBoolean("valid_value"),
                        rs2.getBoolean("ready_value"), rs2.getBoolean("live_value"),
                        rs2.getBoolean("has_predicate"), rs2.getBoolean("has_expression"),
                        rs2.getBoolean("has_include_columns"));
            }, table);
            try {
                var root = JSON.readTree(snapshot);
                List<FieldDefinition> fields = JSON.convertValue(root.path("fields"),
                        new TypeReference<List<FieldDefinition>>() { });
                List<IndexDefinition> indexes = root.has("indexes")
                        ? JSON.convertValue(root.path("indexes"),
                                new TypeReference<List<IndexDefinition>>() { })
                        : List.of();
                List<SchemaColumnDrift> differences = comparePhysicalColumns(fields, actual);
                List<SchemaIndexDrift> indexDifferences =
                        comparePhysicalIndexes(model.modelCode(), indexes, actualIndexes);
                boolean inSync = differences.isEmpty() && indexDifferences.isEmpty();
                return new ModelSchemaDrift(modelId, table,
                        inSync ? "IN_SYNC" : "DRIFTED", true, differences, indexDifferences,
                        List.of("列检查覆盖列名、类型、STRING 长度、NULL 约束、单列 UNIQUE 约束、DECIMAL 精度/小数位数及单列主键归属。",
                                "索引检查覆盖声明式索引的物理名称、键字段及顺序、唯一性和 PostgreSQL valid/ready/live 状态；表达式、部分索引、INCLUDE 列或无效、未就绪、已脱离索引不会被视为匹配。",
                                "未由约束拥有的额外普通索引会报告为 UNEXPECTED；外键及数据内容仍不在检查范围内。",
                                "IN_SYNC 仅代表上述已覆盖维度一致；本接口只读，不执行 DDL，也不会自动修复结构漂移。"));
            } catch (java.io.IOException | IllegalArgumentException invalidSnapshot) {
                throw new IllegalStateException("已发布模型字段快照无法读取，已阻止物理结构比对",
                        invalidSnapshot);
            }
        }, modelId);
    }

    static List<SchemaIndexDrift> comparePhysicalIndexes(
            String modelCode, List<IndexDefinition> expectedIndexes, List<ActualIndex> actualIndexes) {
        if (modelCode == null || expectedIndexes == null || actualIndexes == null) {
            throw new IllegalArgumentException("索引结构比对输入不能为空");
        }
        java.util.Map<String, ActualIndex> actualByName = new java.util.LinkedHashMap<>();
        for (ActualIndex index : actualIndexes) {
            if (index == null || index.name() == null || actualByName.put(index.name(), index) != null) {
                throw new IllegalArgumentException("物理索引名称为空或重复");
            }
        }
        List<SchemaIndexDrift> differences = new ArrayList<>();
        for (IndexDefinition expected : expectedIndexes) {
            if (expected == null) throw new IllegalArgumentException("声明式索引不能为空");
            String physicalName = physicalIndexName(modelCode, expected.indexCode());
            ActualIndex actualIndex = actualByName.remove(physicalName);
            if (actualIndex == null) {
                differences.add(new SchemaIndexDrift(expected.indexCode(), physicalName, "MISSING",
                        expected.fieldCodes(), null, expected.uniqueValue(), null));
                continue;
            }
            boolean supportedShape = actualIndex.valid() && actualIndex.ready() && actualIndex.live()
                    && !actualIndex.hasPredicate()
                    && !actualIndex.hasExpression() && !actualIndex.hasIncludeColumns();
            boolean matches = supportedShape
                    && expected.fieldCodes().equals(actualIndex.fieldCodes())
                    && expected.uniqueValue() == actualIndex.unique();
            if (!matches) {
                differences.add(new SchemaIndexDrift(expected.indexCode(), physicalName, "MISMATCH",
                        expected.fieldCodes(), actualIndex.fieldCodes(),
                        expected.uniqueValue(), actualIndex.unique()));
            }
        }
        for (ActualIndex unexpected : actualByName.values()) {
            differences.add(new SchemaIndexDrift(null, unexpected.name(), "UNEXPECTED",
                    null, unexpected.fieldCodes(), null, unexpected.unique()));
        }
        return List.copyOf(differences);
    }

    static List<SchemaColumnDrift> comparePhysicalColumns(
            List<FieldDefinition> expectedFields, List<ActualColumn> actualColumns) {
        if (expectedFields == null || actualColumns == null) {
            throw new IllegalArgumentException("结构比对输入不能为空");
        }
        validateFields(expectedFields);
        java.util.Map<String, ActualColumn> actual = new java.util.LinkedHashMap<>();
        for (ActualColumn column : actualColumns) actual.put(column.name(), column);
        java.util.Map<String, ExpectedColumn> expected = new java.util.LinkedHashMap<>();
        expected.put("id", new ExpectedColumn("bigint", null, false, null, null, false, true));
        expected.put("created_by", new ExpectedColumn("bigint", null, false, null, null, false, false));
        expected.put("updated_by", new ExpectedColumn("bigint", null, false, null, null, false, false));
        expected.put("version", new ExpectedColumn("bigint", null, false, null, null, false, false));
        expected.put("created_at", new ExpectedColumn("timestamp with time zone", null, false, null, null, false, false));
        expected.put("updated_at", new ExpectedColumn("timestamp with time zone", null, false, null, null, false, false));
        for (FieldDefinition field : expectedFields) {
            expected.put(field.fieldCode(), new ExpectedColumn(expectedSqlType(field),
                    "STRING".equals(field.fieldType())
                            ? (field.lengthLimit() == null ? 255 : field.lengthLimit()) : null,
                    !field.required(),
                    "DECIMAL".equals(field.fieldType()) ? 18 : null,
                    "DECIMAL".equals(field.fieldType()) ? 4 : null,
                    field.uniqueValue(), false));
        }
        List<SchemaColumnDrift> differences = new ArrayList<>();
        for (var entry : expected.entrySet()) {
            String name = entry.getKey();
            ExpectedColumn contract = entry.getValue();
            ActualColumn found = actual.remove(name);
            if (found == null) {
                differences.add(new SchemaColumnDrift(name, "MISSING", contract.type(), null,
                        contract.nullable(), null, contract.length(), null,
                        contract.unique(), null, contract.precision(), null,
                        contract.scale(), null, contract.primaryKey(), null));
                continue;
            }
            String actualType = found.dataType();
            boolean typeMatches = contract.type().equals(actualType);
            boolean lengthMatches = contract.length() == null
                    || contract.length().equals(found.length());
            boolean nullableMatches = contract.nullable() == found.nullable();
            boolean uniqueMatches = contract.unique() == found.unique();
            boolean primaryKeyMatches = contract.primaryKey() == found.primaryKey();
            boolean precisionMatches = contract.precision() == null
                    || contract.precision().equals(found.precision());
            boolean scaleMatches = contract.scale() == null
                    || contract.scale().equals(found.scale());
            if (!typeMatches || !lengthMatches || !nullableMatches || !uniqueMatches
                    || !precisionMatches || !scaleMatches || !primaryKeyMatches) {
                differences.add(new SchemaColumnDrift(name, "MISMATCH", contract.type(),
                        actualType, contract.nullable(), found.nullable(),
                        contract.length(), found.length(), contract.unique(), found.unique(),
                        contract.precision(), found.precision(), contract.scale(), found.scale(),
                        contract.primaryKey(), found.primaryKey()));
            }
        }
        for (ActualColumn unexpected : actual.values()) {
            differences.add(new SchemaColumnDrift(unexpected.name(), "UNEXPECTED", null,
                    unexpected.dataType(), null, unexpected.nullable(), null, unexpected.length(),
                    null, unexpected.unique(), null, unexpected.precision(), null, unexpected.scale(),
                    null, unexpected.primaryKey()));
        }
        return List.copyOf(differences);
    }

    private static String expectedSqlType(FieldDefinition field) {
        return switch (FieldType.valueOf(field.fieldType())) {
            case STRING -> "character varying";
            case TEXT -> "text";
            case INTEGER -> "integer";
            case DECIMAL -> "numeric";
            case BOOLEAN -> "boolean";
            case DATE -> "date";
            case DATETIME -> "timestamp with time zone";
        };
    }

    @Transactional(readOnly = true)
    public List<ModelRelease> listReleases(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        findSummary(modelId);
        return jdbc.query("""
                SELECT release_number, source_model_version, table_name, sql_sha256,
                       snapshot::text AS snapshot, released_at
                  FROM duno_data_model_release
                 WHERE model_id = ?
                 ORDER BY release_number DESC
                """, (rs, rowNum) -> new ModelRelease(
                rs.getInt("release_number"), rs.getInt("source_model_version"),
                rs.getString("table_name"), rs.getString("sql_sha256"),
                rs.getString("snapshot"), rs.getTimestamp("released_at").toInstant(),
                verifyReleaseSnapshot(rs.getString("table_name"), rs.getString("sql_sha256"),
                        rs.getString("snapshot"))), modelId);
    }

    /**
     * Builds a read-only CRUD API contract from an integrity-verified immutable release.
     * This describes future generated endpoints; it does not register routes or execute SQL.
     */
    @Transactional(readOnly = true)
    public CrudContract crudContract(long modelId, int releaseNumber) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (releaseNumber < 1) throw new IllegalArgumentException("发布版本必须大于0");
        ModelSummary model = findSummary(modelId);
        ReleaseSnapshot release = jdbc.query("""
                SELECT table_name, sql_sha256, snapshot::text AS snapshot
                  FROM duno_data_model_release
                 WHERE model_id = ? AND release_number = ?
                """, rs -> rs.next() ? new ReleaseSnapshot(rs.getString("table_name"),
                        rs.getString("sql_sha256"), rs.getString("snapshot")) : null,
                modelId, releaseNumber);
        if (release == null) throw new IllegalArgumentException("指定模型发布版本不存在");
        try {
            String snapshot = release.snapshot();
            var root = JSON.readTree(snapshot);
            String tableName = release.tableName();
            String sqlSha256 = release.sqlSha256();
            if (tableName == null || tableName.isBlank() || sqlSha256 == null || sqlSha256.isBlank()
                    || !verifyReleaseSnapshot(tableName, sqlSha256, snapshot)) {
                throw new IllegalStateException("发布快照完整性校验失败，已阻止生成 CRUD 契约");
            }
            List<FieldDefinition> fields = JSON.readValue(root.path("fields").toString(),
                    new TypeReference<List<FieldDefinition>>() { });
            List<ModelRelationDefinition> relations = root.has("relations")
                    ? JSON.readValue(root.path("relations").toString(),
                            new TypeReference<List<ModelRelationDefinition>>() { })
                    : List.of();
            return buildCrudContract(model, releaseNumber, tableName, sqlSha256, fields, relations);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("发布快照无法解析，已阻止生成 CRUD 契约", invalidSnapshot);
        }
    }

    /**
     * Exports an OpenAPI 3.1 document from the integrity-verified immutable release contract.
     */
    @Transactional(readOnly = true)
    public OpenApiPreview openApiPreview(long modelId, int releaseNumber) {
        return buildOpenApiPreview(crudContract(modelId, releaseNumber));
    }

    static OpenApiPreview buildOpenApiPreview(CrudContract contract) {
        if (contract == null || contract.modelCode() == null
                || !contract.modelCode().matches("[a-z][a-z0-9_]{1,62}")
                || contract.operations() == null || contract.fields() == null) {
            throw new IllegalArgumentException("OpenAPI 导出输入无效");
        }
        var root = JSON.createObjectNode();
        root.put("openapi", "3.1.0");
        var info = root.putObject("info");
        info.put("title", contract.modelName() + " API");
        info.put("version", "release-" + contract.releaseNumber());
        info.put("description", "Generated from integrity-verified Duno model release "
                + contract.releaseNumber() + ". Contract preview only; no runtime API is implied.");
        var paths = root.putObject("paths");
        for (CrudOperationContract operation : contract.operations()) {
            com.fasterxml.jackson.databind.node.ObjectNode path = paths.has(operation.path())
                    ? (com.fasterxml.jackson.databind.node.ObjectNode) paths.get(operation.path()).deepCopy()
                    : JSON.createObjectNode();
            var method = path.putObject(operation.method().toLowerCase(Locale.ROOT));
            method.put("operationId", contract.modelCode() + operation.operation());
            method.put("summary", operation.behavior());
            method.put("x-duno-required-permission", operation.requiredPermission());
            method.put("x-duno-row-data-scope", true);
            method.put("x-duno-release", contract.releaseNumber());
            if (operation.operation().equals("LIST")) {
                var parameters = method.putArray("parameters");
                addQueryParameter(parameters, "page", "zero-based page index", 0, 0, 0);
                addQueryParameter(parameters, "size", "page size (maximum 200)", 20, 1, 200);
                addJsonResponse(method, "200", "Page of records", "RecordPage");
            } else {
                if (operation.operation().equals("READ") || operation.operation().equals("UPDATE")) {
                    var parameters = method.putArray("parameters");
                    var id = parameters.addObject();
                    id.put("name", "id").put("in", "path").put("required", true);
                    id.putObject("schema").put("type", "integer").put("format", "int64");
                }
                if (operation.operation().equals("READ")) {
                    addJsonResponse(method, "200", "Record", "Record");
                } else if (operation.operation().equals("CREATE")) {
                    addRequestBody(method, "CreateRecord");
                    addJsonResponse(method, "201", "Created record", "Record");
                } else if (operation.operation().equals("UPDATE")) {
                    addRequestBody(method, "UpdateRecord");
                    addJsonResponse(method, "200", "Updated record", "Record");
                }
            }
            addErrorResponses(method);
            paths.set(operation.path(), path);
        }
        var schemas = root.putObject("components").putObject("schemas");
        var record = schemas.putObject("Record");
        record.put("type", "object");
        var properties = record.putObject("properties");
        properties.putObject("id").put("type", "integer").put("format", "int64");
        properties.putObject("version").put("type", "integer").put("minimum", 0);
        for (CrudFieldContract field : contract.fields()) {
            var property = properties.putObject(field.fieldCode());
            property.put("type", field.jsonType());
            if (field.maxLength() != null && field.jsonType().equals("string")) {
                property.put("maxLength", field.maxLength());
            }
            if (field.format() != null) property.put("format", field.format());
            property.put("x-duno-unique", field.unique());
            property.put("x-duno-source-type", field.sourceType());
            addFieldSecurityMetadata(property, field);
        }
        record.putArray("required").add("id").add("version");
        var create = schemas.putObject("CreateRecord");
        create.put("type", "object");
        var createProps = create.putObject("properties");
        var required = create.putArray("required");
        for (CrudFieldContract field : contract.fields()) {
            var property = createProps.putObject(field.fieldCode());
            property.put("type", field.jsonType());
            if (field.maxLength() != null && field.jsonType().equals("string")) {
                property.put("maxLength", field.maxLength());
            }
            if (field.format() != null) property.put("format", field.format());
            property.put("x-duno-unique", field.unique());
            addFieldSecurityMetadata(property, field);
            if (field.requiredOnCreate()) required.add(field.fieldCode());
        }
        create.put("additionalProperties", false);
        var update = schemas.putObject("UpdateRecord");
        update.put("type", "object");
        var updateProps = update.putObject("properties");
        for (CrudFieldContract field : contract.fields()) {
            var property = updateProps.putObject(field.fieldCode());
            property.put("type", field.jsonType());
            if (field.maxLength() != null && field.jsonType().equals("string")) {
                property.put("maxLength", field.maxLength());
            }
            if (field.format() != null) property.put("format", field.format());
            property.put("x-duno-unique", field.unique());
            addFieldSecurityMetadata(property, field);
        }
        update.put("minProperties", 1).put("additionalProperties", false);
        var page = schemas.putObject("RecordPage");
        page.put("type", "object");
        var pageProps = page.putObject("properties");
        pageProps.putObject("items").put("type", "array")
                .putObject("items").put("$ref", "#/components/schemas/Record");
        pageProps.putObject("page").put("type", "integer").put("minimum", 0);
        pageProps.putObject("size").put("type", "integer").put("minimum", 1).put("maximum", 200);
        pageProps.putObject("total").put("type", "integer").put("minimum", 0);
        pageProps.putObject("redactedFields").put("type", "array")
                .putObject("items").put("type", "string");
        page.putArray("required").add("items").add("page").add("size").add("total").add("redactedFields");
        root.putObject("x-duno-release").put("modelId", contract.modelId())
                .put("modelCode", contract.modelCode()).put("releaseNumber", contract.releaseNumber())
                .put("releaseSha256", contract.releaseSha256());
        try {
            String document = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root);
            return new OpenApiPreview(contract.modelId(), contract.modelCode(), contract.releaseNumber(),
                    contract.releaseSha256(), sha256(document), document,
                    List.of("OpenAPI 3.1.0 文档由不可变发布快照生成；不代表运行时 API 已注册。",
                            "扩展字段 x-duno-required-permission、x-duno-row-data-scope、x-duno-sensitive 和字段级 read/write permission 描述服务端授权要求；LIST 的 redactedFields 标识被隐藏的敏感字段。",
                            "关联关系保留在 CRUD 契约中；此版本尚未生成关联对象展开/嵌套写入 schema。",
                            "DELETE 未生成；未定义软删除和保留策略。"));
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("OpenAPI 文档序列化失败", impossible);
        }
    }

    private static void addFieldSecurityMetadata(
            com.fasterxml.jackson.databind.node.ObjectNode property, CrudFieldContract field) {
        if (!field.sensitive()) return;
        property.put("x-duno-sensitive", true);
        property.put("x-duno-read-permission", field.readPermission());
        property.put("x-duno-write-permission", field.writePermission());
    }

    private static void addQueryParameter(com.fasterxml.jackson.databind.node.ArrayNode parameters,
                                          String name, String description, int defaultValue,
                                          int minimum, int maximum) {
        var parameter = parameters.addObject();
        parameter.put("name", name).put("in", "query").put("description", description);
        parameter.put("required", false);
        var schema = parameter.putObject("schema");
        schema.put("type", "integer").put("default", defaultValue).put("minimum", minimum);
        if (maximum > 0) schema.put("maximum", maximum);
    }

    private static void addRequestBody(com.fasterxml.jackson.databind.node.ObjectNode operation,
                                       String schemaName) {
        var body = operation.putObject("requestBody");
        body.put("required", true);
        body.putObject("content").putObject("application/json")
                .putObject("schema").put("$ref", "#/components/schemas/" + schemaName);
    }

    private static void addJsonResponse(com.fasterxml.jackson.databind.node.ObjectNode operation,
                                        String status, String description, String schemaName) {
        operation.putObject("responses").putObject(status).put("description", description)
                .putObject("content").putObject("application/json")
                .putObject("schema").put("$ref", "#/components/schemas/" + schemaName);
    }

    private static void addErrorResponses(com.fasterxml.jackson.databind.node.ObjectNode operation) {
        var responses = operation.with("responses");
        for (String status : List.of("400", "401", "403", "404", "409")) {
            responses.putObject(status).put("description", switch (status) {
                case "400" -> "Invalid request";
                case "401" -> "Authentication required";
                case "403" -> "Permission or data-scope denied";
                case "404" -> "Record not found or outside current data scope";
                default -> "Version conflict";
            });
        }
    }

    /**
     * Generates deterministic source scaffolds from an integrity-verified immutable release.
     * Generated files are previews only; they are not written into the application classpath.
     */
    @Transactional(readOnly = true)
    public CrudSourcePreview crudSourcePreview(long modelId, int releaseNumber) {
        CrudContract contract = crudContract(modelId, releaseNumber);
        return buildCrudSourcePreview(contract);
    }

    static CrudSourcePreview buildCrudSourcePreview(CrudContract contract) {
        if (contract == null || contract.modelCode() == null
                || !contract.modelCode().matches("[a-z][a-z0-9_]{1,62}")) {
            throw new IllegalArgumentException("CRUD 源码生成输入无效");
        }
        String pascal = toPascalCase(contract.modelCode());
        StringBuilder java = new StringBuilder();
        java.append("package io.duno.generated.").append(contract.modelCode()).append(";\n\n")
                .append("import java.math.BigDecimal;\n")
                .append("import java.time.LocalDate;\n")
                .append("import java.time.LocalDateTime;\n\n")
                .append("/** Generated from immutable model release v").append(contract.releaseNumber())
                .append("; review before integrating. */\n")
                .append("public record ").append(pascal).append("Record(\n");
        for (int i = 0; i < contract.fields().size(); i++) {
            CrudFieldContract field = contract.fields().get(i);
            java.append("    ").append(javaType(field.sourceType())).append(" ")
                    .append(field.fieldCode());
            java.append(i + 1 == contract.fields().size() ? "\n" : ",\n");
        }
        java.append(") { }\n");

        StringBuilder typescript = new StringBuilder();
        typescript.append("/** Generated from immutable model release v")
                .append(contract.releaseNumber()).append(". */\n")
                .append("export interface ").append(pascal).append("Record {\n")
                .append("  id: number\n  version: number\n");
        for (CrudFieldContract field : contract.fields()) {
            typescript.append("  ").append(field.fieldCode())
                    .append(field.requiredOnCreate() && !field.sensitive() ? "" : "?")
                    .append(": ").append(field.jsonType()).append("\n");
        }
        typescript.append("}\n\n")
                .append("export interface ").append(pascal).append("Page {\n")
                .append("  items: ").append(pascal).append("Record[]\n")
                .append("  page: number\n  size: number\n  total: number\n")
                .append("  redactedFields: string[]\n}\n\n")
                .append("export interface ").append(pascal).append("Api {\n")
                .append("  list(params: { page: number; size: number }): Promise<")
                .append(pascal).append("Page>\n")
                .append("  read(id: number): Promise<").append(pascal).append("Record>\n")
                .append("  create(payload: Partial<").append(pascal).append("Record>): Promise<")
                .append(pascal).append("Record>\n")
                .append("  update(id: number, payload: Partial<").append(pascal).append("Record>): Promise<")
                .append(pascal).append("Record>\n}\n");

        StringBuilder vue = new StringBuilder();
        vue.append("<script setup lang=\"ts\">\n")
                .append("import { onMounted, ref } from 'vue'\n")
                .append("import type { ").append(pascal).append("Api, ")
                .append(pascal).append("Record } from './").append(pascal).append("Api'\n\n")
                .append("const props = defineProps<{ api: ").append(pascal).append("Api }>()\n")
                .append("const rows = ref<").append(pascal).append("Record[]>([])\n")
                .append("const page = ref(0)\nconst size = ref(20)\nconst total = ref(0)\n")
                .append("const loading = ref(false)\nconst error = ref('')\n\n")
                .append("async function load() {\n  loading.value = true\n  error.value = ''\n")
                .append("  try {\n    const result = await props.api.list({ page: page.value, size: size.value })\n")
                .append("    rows.value = result.items\n    total.value = result.total\n")
                .append("  } catch (cause) { error.value = cause instanceof Error ? cause.message : '加载失败' }\n")
                .append("  finally { loading.value = false }\n}\n")
                .append("onMounted(load)\n</script>\n\n<template>\n")
                .append("  <section class=\"generated-").append(contract.modelCode()).append("\">\n")
                .append("    <h1>").append(pascal).append(" 管理</h1>\n")
                .append("    <p v-if=\"error\" role=\"alert\">{{ error }}</p>\n")
                .append("    <p v-if=\"loading\">加载中…</p>\n")
                .append("    <table v-else><thead><tr><th>ID</th>");
        for (CrudFieldContract field : contract.fields()) {
            if (!field.sensitive()) vue.append("<th>").append(field.fieldCode()).append("</th>");
        }
        vue.append("</tr></thead><tbody><tr v-for=\"row in rows\" :key=\"row.id\">")
                .append("<td>{{ row.id }}</td>");
        for (CrudFieldContract field : contract.fields()) {
            if (!field.sensitive()) vue.append("<td>{{ row.").append(field.fieldCode()).append(" }}</td>");
        }
        vue.append("</tr></tbody></table>\n")
                .append("    <button type=\"button\" :disabled=\"page === 0 || loading\" ")
                .append("@click=\"page--; load()\">上一页</button>\n")
                .append("    <button type=\"button\" :disabled=\"(page + 1) * size >= total || loading\" ")
                .append("@click=\"page++; load()\">下一页</button>\n")
                .append("    <span>{{ total }} 条记录</span>\n  </section>\n</template>\n");

        List<GeneratedSourceFile> files = List.of(
                generatedFile(pascal + "Record.java", "java", java.toString()),
                generatedFile(pascal + "Api.ts", "typescript", typescript.toString()),
                generatedFile(pascal + "List.vue", "vue", vue.toString()));
        return new CrudSourcePreview(contract.modelId(), contract.modelCode(), contract.releaseNumber(),
                contract.releaseSha256(), files,
                List.of("源码由不可变发布快照确定性生成；每次预览都会重新校验发布摘要。",
                        "这些文件是可审阅的脚手架预览，不会写入仓库、编译进应用或注册运行时路由。",
                        "Vue 页面通过注入的 API adapter 读取数据；敏感字段默认不出现在生成的列表列中，且 TypeScript 中按可缺失字段处理；真实 API、写入表单、服务端权限和行级数据范围仍需实现并验收。",
                        "集成前必须审查包名、字段类型、校验、关联范围、并发控制及审计策略。"));
    }

    private static GeneratedSourceFile generatedFile(String fileName, String language, String content) {
        return new GeneratedSourceFile(fileName, language, sha256(content), content);
    }

    private static String javaType(String sourceType) {
        return switch (sourceType) {
            case "STRING", "TEXT" -> "String";
            case "INTEGER" -> "Integer";
            case "LONG" -> "Long";
            case "DECIMAL" -> "BigDecimal";
            case "BOOLEAN" -> "Boolean";
            case "DATE" -> "LocalDate";
            case "DATETIME" -> "LocalDateTime";
            default -> throw new IllegalArgumentException("不支持生成的字段类型：" + sourceType);
        };
    }

    private static String toPascalCase(String modelCode) {
        StringBuilder result = new StringBuilder();
        for (String part : modelCode.split("_")) {
            result.append(part.substring(0, 1).toUpperCase(Locale.ROOT)).append(part.substring(1));
        }
        return result.toString();
    }

    static CrudContract buildCrudContract(ModelSummary model, int releaseNumber, String tableName,
                                          String sqlSha256, List<FieldDefinition> fields,
                                          List<ModelRelationDefinition> relations) {
        if (model == null || releaseNumber < 1 || tableName == null || tableName.isBlank()
                || sqlSha256 == null || !sqlSha256.matches("[a-f0-9]{64}")
                || fields == null || relations == null) {
            throw new IllegalArgumentException("CRUD 契约输入无效");
        }
        List<CrudFieldContract> fieldContracts = fields.stream().map(field -> {
            if (field == null || field.fieldCode() == null
                    || !field.fieldCode().matches("[a-z][a-z0-9_]{0,62}")) {
                throw new IllegalArgumentException("发布字段编码无效");
            }
            String type = switch (field.fieldType()) {
                case "STRING", "TEXT" -> "string";
                case "INTEGER", "LONG" -> "integer";
                case "DECIMAL" -> "number";
                case "BOOLEAN" -> "boolean";
                case "DATE", "DATETIME" -> "string";
                default -> throw new IllegalArgumentException("发布字段类型不受支持：" + field.fieldType());
            };
            return new CrudFieldContract(field.fieldCode(), field.fieldName(), field.fieldType(),
                    type, field.required(), field.lengthLimit(), field.uniqueValue(),
                    field.fieldType().equals("DATE") ? "date" :
                            field.fieldType().equals("DATETIME") ? "date-time" : null,
                    field.sensitive(),
                    field.sensitive() ? PermissionCodes.DataModel.fieldReadPermissionCode(
                            model.modelCode(), field.fieldCode()) : null,
                    field.sensitive() ? PermissionCodes.DataModel.fieldWritePermissionCode(
                            model.modelCode(), field.fieldCode()) : null);
        }).toList();
        List<CrudRelationContract> relationContracts = relations.stream().map(relation ->
                new CrudRelationContract(relation.relationCode(), relation.targetModelId(),
                        relation.sourceFieldCode(), relation.targetFieldCode(),
                        relation.onDelete(), relation.onUpdate())).toList();
        String base = "/api/v1/data/" + model.modelCode();
        List<CrudOperationContract> operations = List.of(
                new CrudOperationContract("LIST", "GET", base,
                        "分页查询记录；默认 page=0、size=20，size 最大 200",
                        PermissionCodes.DataModel.permissionCode(model.modelCode(), PermissionCodes.DataModel.Action.READ)),
                new CrudOperationContract("READ", "GET", base + "/{id}",
                        "读取单条记录；必须应用当前用户数据范围",
                        PermissionCodes.DataModel.permissionCode(model.modelCode(), PermissionCodes.DataModel.Action.READ)),
                new CrudOperationContract("CREATE", "POST", base,
                        "创建记录；服务端校验必填、长度、唯一性和关联目标",
                        PermissionCodes.DataModel.permissionCode(model.modelCode(), PermissionCodes.DataModel.Action.CREATE)),
                new CrudOperationContract("UPDATE", "PATCH", base + "/{id}",
                        "局部更新记录；服务端校验字段白名单、版本冲突和数据范围",
                        PermissionCodes.DataModel.permissionCode(model.modelCode(), PermissionCodes.DataModel.Action.UPDATE)));
        return new CrudContract(model.id(), model.modelCode(), model.modelName(), releaseNumber,
                tableName, sqlSha256, base, operations, fieldContracts, relationContracts,
                List.of("契约来自不可变发布快照；生成前必须再次验证摘要。",
                        "此接口仅预览契约，不注册运行时路由、不读写业务表、不执行 DDL。",
                        "created_by、updated_by、version 是物理表系统管理列，不能由客户端字段覆盖；运行时创建/更新必须由服务端维护。",
                        "tenant_id 与 deleted_at 当前仅保留为禁止用户自定义的系统标识，尚未生成；租户隔离和软删除策略未交付。",
                        "DELETE 未生成：模型尚无明确的软删除/保留策略元数据。",
                        "运行时实现必须执行服务端操作权限、行级数据范围和关联目标范围检查。"));
    }

    @Transactional(readOnly = true)
    public ModelMigrationPlan migrationPlan(long modelId) {
        ModelDetail current = get(modelId);
        List<ModelRelationDefinition> currentRelations = loadRelations(modelId);
        String snapshot = jdbc.query("""
                SELECT table_name, sql_sha256, snapshot::text AS snapshot
                  FROM duno_data_model_release
                 WHERE model_id = ? ORDER BY release_number DESC LIMIT 1
                """, rs -> {
                    if (!rs.next()) return null;
                    String value = rs.getString("snapshot");
                    if (!verifyReleaseSnapshot(rs.getString("table_name"),
                            rs.getString("sql_sha256"), value)) {
                        throw new IllegalStateException("已发布模型快照完整性校验失败，已阻止迁移分析");
                    }
                    return value;
                }, modelId);
        if (snapshot == null) {
            return buildMigrationPlan(current.model(), 0, List.of(), current.fields(),
                    List.of(), current.indexes(), List.of(), currentRelations);
        }
        try {
            var root = JSON.readTree(snapshot);
            List<FieldDefinition> previous = JSON.readValue(root.path("fields").toString(),
                    new TypeReference<List<FieldDefinition>>() { });
            List<IndexDefinition> previousIndexes = root.has("indexes")
                    ? JSON.readValue(root.path("indexes").toString(),
                            new TypeReference<List<IndexDefinition>>() { })
                    : List.of();
            List<ModelRelationDefinition> previousRelations = root.has("relations")
                    ? JSON.readValue(root.path("relations").toString(),
                            new TypeReference<List<ModelRelationDefinition>>() { })
                    : List.of();
            Integer releaseNumber = jdbc.queryForObject(
                    "SELECT published_version FROM duno_data_model WHERE id = ?",
                    Integer.class, modelId);
            return buildMigrationPlan(current.model(),
                    releaseNumber == null ? 0 : releaseNumber, previous, current.fields(),
                    previousIndexes, current.indexes(), previousRelations, currentRelations);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("已发布模型字段快照无法读取，已阻止生成迁移计划", invalidSnapshot);
        }
    }

    static ModelMigrationPlan buildMigrationPlan(
            ModelSummary model, int fromRelease, List<FieldDefinition> previous,
            List<FieldDefinition> current) {
        return buildMigrationPlan(model, fromRelease, previous, current, List.of(), List.of(),
                List.of(), List.of());
    }

    static ModelMigrationPlan buildMigrationPlan(
            ModelSummary model, int fromRelease, List<FieldDefinition> previous,
            List<FieldDefinition> current, List<IndexDefinition> previousIndexes,
            List<IndexDefinition> currentIndexes) {
        return buildMigrationPlan(model, fromRelease, previous, current, previousIndexes,
                currentIndexes, List.of(), List.of());
    }

    static ModelMigrationPlan buildMigrationPlan(
            ModelSummary model, int fromRelease, List<FieldDefinition> previous,
            List<FieldDefinition> current, List<IndexDefinition> previousIndexes,
            List<IndexDefinition> currentIndexes, List<ModelRelationDefinition> previousRelations,
            List<ModelRelationDefinition> currentRelations) {
        if (model == null || previous == null || current == null
                || previousIndexes == null || currentIndexes == null
                || previousRelations == null || currentRelations == null) {
            throw new IllegalArgumentException("迁移计划输入不能为空");
        }
        validateFields(previous);
        validateFields(current);
        validateIndexes(previous, previousIndexes);
        validateIndexes(current, currentIndexes);
        String table = physicalTableName(model.modelCode());
        java.util.Map<String, FieldDefinition> oldByCode = new java.util.LinkedHashMap<>();
        java.util.Map<String, FieldDefinition> newByCode = new java.util.LinkedHashMap<>();
        previous.forEach(field -> oldByCode.put(field.fieldCode(), field));
        current.forEach(field -> newByCode.put(field.fieldCode(), field));
        List<FieldChange> changes = new ArrayList<>();
        List<String> safeStatements = new ArrayList<>();
        boolean manualReview = fromRelease == 0;
        for (FieldDefinition field : current) {
            FieldDefinition old = oldByCode.get(field.fieldCode());
            if (old == null) {
                boolean safeAdd = !field.required() && !field.uniqueValue();
                changes.add(new FieldChange("ADD", field.fieldCode(), null, field.fieldType(),
                        safeAdd ? "SAFE_ADDITIVE" : field.required() ? "REQUIRES_BACKFILL" : "REQUIRES_REVIEW",
                        safeAdd ? "新增可空字段，可生成非执行性 SQL 建议"
                                : field.required() ? "新增必填字段需要默认值或数据回填，不能自动迁移"
                                : "新增唯一约束可能因现有重复数据失败，需要人工检查"));
                if (safeAdd && fromRelease > 0) {
                    safeStatements.add("ALTER TABLE \"" + table + "\" ADD COLUMN \""
                            + field.fieldCode() + "\" " + postgresType(field) + ";");
                } else if (!safeAdd) {
                    manualReview = true;
                }
            } else if (old.sensitive() != field.sensitive()) {
                changes.add(new FieldChange("SECURITY", field.fieldCode(), old.fieldType(),
                        field.fieldType(), "REQUIRES_REVIEW",
                        "敏感字段状态发生变化；必须审核字段级读取/写入授权及现有角色授予"));
                manualReview = true;
            } else if (!sameSchema(old, field)) {
                changes.add(new FieldChange("MODIFY", field.fieldCode(), old.fieldType(),
                        field.fieldType(), "REQUIRES_REVIEW",
                        "字段属性发生变化；需要检查现有数据、约束和兼容性"));
                manualReview = true;
            }
        }
        for (FieldDefinition old : previous) {
            if (!newByCode.containsKey(old.fieldCode())) {
                changes.add(new FieldChange("REMOVE", old.fieldCode(), old.fieldType(), null,
                        "DESTRUCTIVE", "删除字段可能造成数据丢失，必须人工迁移评审"));
                manualReview = true;
            }
        }
        List<IndexChange> indexChanges = compareIndexDefinitions(previousIndexes, currentIndexes);
        List<RelationChange> relationChanges = compareRelationDefinitions(previousRelations, currentRelations);
        if (!indexChanges.isEmpty() || !relationChanges.isEmpty()) manualReview = true;
        return new ModelMigrationPlan(fromRelease, model.version(), table, changes,
                indexChanges, relationChanges, safeStatements, manualReview,
                List.of("本计划仅比较当前草稿与最新已发布快照，不执行任何 DDL。",
                        "字段与声明式索引及外键关系变化均纳入风险记录；外键新增/修改/删除均要求人工评审。",
                        "外键变更不生成自动 SQL 建议，执行前必须验证现有数据、锁影响和目标表可用性。",
                        "索引变化不生成自动 SQL 建议，避免未知数据规模和锁影响。",
                        "必填字段、字段修改和删除均需要人工评审及备份策略。",
                        fromRelease == 0 ? "尚无历史发布版本；首次建表需要独立的受控发布流程。" :
                                "SQL 建议仍需在维护窗口验证后才能执行。"));
    }

    static List<RelationChange> compareRelationDefinitions(
            List<ModelRelationDefinition> previous, List<ModelRelationDefinition> current) {
        if (previous == null || current == null) {
            throw new IllegalArgumentException("关系迁移比对输入不能为空");
        }
        java.util.Map<String, ModelRelationDefinition> oldByCode = new java.util.LinkedHashMap<>();
        java.util.Map<String, ModelRelationDefinition> newByCode = new java.util.LinkedHashMap<>();
        for (ModelRelationDefinition relation : previous) {
            if (relation == null || oldByCode.put(relation.relationCode(), relation) != null) {
                throw new IllegalArgumentException("历史关系编码为空或重复");
            }
        }
        for (ModelRelationDefinition relation : current) {
            if (relation == null || newByCode.put(relation.relationCode(), relation) != null) {
                throw new IllegalArgumentException("当前关系编码为空或重复");
            }
        }
        List<RelationChange> changes = new ArrayList<>();
        for (ModelRelationDefinition relation : current) {
            ModelRelationDefinition old = oldByCode.get(relation.relationCode());
            if (old == null) {
                changes.add(new RelationChange("ADD", relation.relationCode(), null, relation,
                        "REQUIRES_REVIEW", "新增外键可能扫描现有数据并持有锁，必须先验证孤儿记录和目标唯一性"));
            } else if (!old.equals(relation)) {
                changes.add(new RelationChange("MODIFY", relation.relationCode(), old, relation,
                        "REQUIRES_REVIEW", "外键目标、字段映射或引用动作发生变化，必须人工评估兼容性"));
            }
        }
        for (ModelRelationDefinition old : previous) {
            if (!newByCode.containsKey(old.relationCode())) {
                changes.add(new RelationChange("REMOVE", old.relationCode(), old, null,
                        "DESTRUCTIVE", "删除外键会移除引用完整性保障，必须人工评审"));
            }
        }
        return List.copyOf(changes);
    }

    private List<ModelRelationDefinition> loadRelations(long modelId) {
        List<ModelRelationDefinition> relations = jdbc.query("""
                SELECT relation_code, target_model_id, source_field_code, target_field_code,
                       on_delete, on_update, sort_order
                  FROM duno_data_model_relation WHERE source_model_id = ?
                 ORDER BY sort_order, id
                """, (rs, rowNum) -> new ModelRelationDefinition(
                rs.getString("relation_code"), rs.getLong("target_model_id"),
                rs.getString("source_field_code"), rs.getString("target_field_code"),
                rs.getString("on_delete"), rs.getString("on_update"), rs.getInt("sort_order")), modelId);
        relations.forEach(relation -> requireModelWithinCurrentScope(relation.targetModelId()));
        return relations;
    }

    private String renderRelationSql(String sourceModelCode, List<ModelRelationDefinition> relations) {
        String sourceTable = physicalTableName(sourceModelCode);
        List<String> statements = new ArrayList<>();
        for (ModelRelationDefinition relation : relations) {
            String targetCode = jdbc.queryForObject("SELECT model_code FROM duno_data_model WHERE id = ?",
                    String.class, relation.targetModelId());
            String targetTable = physicalTableName(targetCode);
            String constraint = "duno_fk_" + sha256(sourceModelCode + ":" + relation.relationCode()).substring(0, 24);
            statements.add("ALTER TABLE \"" + sourceTable + "\" ADD CONSTRAINT \"" + constraint
                    + "\" FOREIGN KEY (\"" + relation.sourceFieldCode() + "\") REFERENCES \""
                    + targetTable + "\" (\"" + relation.targetFieldCode() + "\") ON DELETE "
                    + relation.onDelete() + " ON UPDATE " + relation.onUpdate() + ";");
        }
        return statements.isEmpty() ? "" : "\n" + String.join("\n", statements);
    }

    static List<IndexChange> compareIndexDefinitions(
            List<IndexDefinition> previous, List<IndexDefinition> current) {
        if (previous == null || current == null) {
            throw new IllegalArgumentException("索引迁移比对输入不能为空");
        }
        java.util.Map<String, IndexDefinition> oldByCode = new java.util.LinkedHashMap<>();
        java.util.Map<String, IndexDefinition> newByCode = new java.util.LinkedHashMap<>();
        for (IndexDefinition index : previous) {
            if (index == null || oldByCode.put(index.indexCode(), index) != null) {
                throw new IllegalArgumentException("历史索引编码为空或重复");
            }
        }
        for (IndexDefinition index : current) {
            if (index == null || newByCode.put(index.indexCode(), index) != null) {
                throw new IllegalArgumentException("当前索引编码为空或重复");
            }
        }
        List<IndexChange> changes = new ArrayList<>();
        for (IndexDefinition index : current) {
            IndexDefinition old = oldByCode.get(index.indexCode());
            if (old == null) {
                changes.add(new IndexChange("ADD", index.indexCode(), null,
                        index.fieldCodes(), null, index.uniqueValue(), "REQUIRES_REVIEW",
                        "新增索引可能引发扫描、锁等待或唯一性冲突，需要评估数据规模和维护窗口"));
            } else if (!old.fieldCodes().equals(index.fieldCodes())
                    || old.uniqueValue() != index.uniqueValue()) {
                changes.add(new IndexChange("MODIFY", index.indexCode(), old.fieldCodes(),
                        index.fieldCodes(), old.uniqueValue(), index.uniqueValue(),
                        "REQUIRES_REVIEW", "索引字段顺序或唯一性发生变化，需要人工评审"));
            }
        }
        for (IndexDefinition old : previous) {
            if (!newByCode.containsKey(old.indexCode())) {
                changes.add(new IndexChange("REMOVE", old.indexCode(), old.fieldCodes(),
                        null, old.uniqueValue(), null, "DESTRUCTIVE",
                        "删除索引可能影响查询性能和唯一性保证，必须人工评审"));
            }
        }
        return List.copyOf(changes);
    }

    private static boolean sameSchema(FieldDefinition left, FieldDefinition right) {
        return left.fieldType().equals(right.fieldType())
                && java.util.Objects.equals(left.lengthLimit(), right.lengthLimit())
                && left.required() == right.required()
                && left.uniqueValue() == right.uniqueValue()
                && left.sensitive() == right.sensitive()
                && left.fieldName().equals(right.fieldName());
    }

    private static String postgresType(FieldDefinition field) {
        return switch (FieldType.valueOf(field.fieldType())) {
            case STRING -> "VARCHAR(" + (field.lengthLimit() == null ? 255 : field.lengthLimit()) + ")";
            case TEXT -> "TEXT";
            case INTEGER -> "INTEGER";
            case DECIMAL -> "NUMERIC(18, 4)";
            case BOOLEAN -> "BOOLEAN";
            case DATE -> "DATE";
            case DATETIME -> "TIMESTAMPTZ";
        };
    }

    @Transactional
    public MigrationRecord recordMigrationPlan(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        // Serialize with draft updates and release publishing so the stored plan
        // always represents one stable model version and its matching release.
        String status = lockStatus(modelId);
        if (!"DRAFT".equals(status)) {
            throw new IdentityAccessDeniedException("只有草稿状态的数据模型可以留档迁移计划");
        }
        ModelMigrationPlan plan = migrationPlan(modelId);
        long actor = actorId();
        try {
            String snapshot = JSON.writeValueAsString(plan);
            // Hash PostgreSQL's canonical JSONB representation so the digest remains
            // verifiable when the immutable snapshot is read back from JSONB::text.
            snapshot = jdbc.queryForObject("SELECT ?::jsonb::text", String.class, snapshot);
            String digest = sha256(snapshot);
            Long id = jdbc.query("""
                    INSERT INTO duno_data_model_migration_record
                        (model_id, from_release, target_draft_version, table_name,
                         plan_sha256, plan_snapshot, recorded_by)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                    ON CONFLICT (model_id, from_release, target_draft_version, plan_sha256)
                    DO NOTHING
                    RETURNING id
                    """, rs -> rs.next() ? rs.getLong(1) : null,
                    modelId, plan.fromRelease(), plan.draftVersion(), plan.tableName(),
                    digest, snapshot, actor);
            boolean created = id != null;
            if (!created) {
                id = jdbc.queryForObject("""
                        SELECT id FROM duno_data_model_migration_record
                         WHERE model_id = ? AND from_release = ?
                           AND target_draft_version = ? AND plan_sha256 = ?
                        """, Long.class, modelId, plan.fromRelease(), plan.draftVersion(), digest);
            } else {
                audit(actor, modelId, "DATA_MODEL_MIGRATION_PLAN_RECORDED");
            }
            return new MigrationRecord(id, modelId, plan.fromRelease(), plan.draftVersion(),
                    plan.tableName(), digest, true, created, snapshot);
        } catch (java.io.IOException serializationFailure) {
            throw new IllegalStateException("迁移计划无法安全序列化，未创建记录", serializationFailure);
        }
    }

    @Transactional(readOnly = true)
    public List<MigrationRecord> listMigrationRecords(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        findSummary(modelId);
        return jdbc.query("""
                SELECT id, model_id, from_release, target_draft_version, table_name,
                       plan_sha256, plan_snapshot::text AS plan_snapshot, recorded_at
                  FROM duno_data_model_migration_record
                 WHERE model_id = ? ORDER BY recorded_at DESC, id DESC
                """, (rs, rowNum) -> {
                    String snapshot = rs.getString("plan_snapshot");
                    String digest = rs.getString("plan_sha256");
                    return new MigrationRecord(rs.getLong("id"), rs.getLong("model_id"),
                            rs.getInt("from_release"), rs.getInt("target_draft_version"),
                            rs.getString("table_name"), digest, verifyMigrationPlanSnapshot(snapshot, digest),
                            false, snapshot);
                }, modelId);
    }


    @Transactional
    public MigrationApproval decideMigrationPlan(long recordId, boolean approved, String note) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (recordId < 1) throw new IllegalArgumentException("迁移记录ID必须大于0");
        String normalizedNote = note == null ? "" : note.strip();
        if (normalizedNote.length() > 1000) throw new IllegalArgumentException("审批说明不能超过1000字");
        requireMigrationRecordWithinCurrentScope(recordId);
        long actor = actorId();
        MigrationApproval candidate = jdbc.query("""
                SELECT r.id, r.model_id, r.from_release, r.target_draft_version,
                       r.plan_sha256, r.plan_snapshot::text AS plan_snapshot, r.recorded_by,
                       m.status AS model_status, m.version AS model_version, m.published_version
                  FROM duno_data_model_migration_record r
                  JOIN duno_data_model m ON m.id = r.model_id
                 WHERE r.id = ?
                 FOR UPDATE OF r, m
                """, rs -> {
                    if (!rs.next()) throw new IllegalArgumentException("迁移记录不存在");
                    if (rs.getLong("recorded_by") == actor) {
                        throw new IdentityAccessDeniedException("迁移计划创建者不能审批自己的计划");
                    }
                    String snapshot = rs.getString("plan_snapshot");
                    String digest = rs.getString("plan_sha256");
                    if (!verifyMigrationPlanSnapshot(snapshot, digest)) {
                        throw new IllegalStateException("迁移计划摘要校验失败，已拒绝审批");
                    }
                    if (!"DRAFT".equals(rs.getString("model_status"))
                            || rs.getInt("model_version") != rs.getInt("target_draft_version")
                            || rs.getInt("published_version") != rs.getInt("from_release")) {
                        throw new DataModelVersionConflictException();
                    }
                    return new MigrationApproval(0L, rs.getLong("id"), rs.getLong("model_id"),
                            digest, approved ? "APPROVED" : "REJECTED", actor, null, null,
                            normalizedNote, true);
                }, recordId);
        Instant expiry = approved ? Instant.now().plusSeconds(86400) : null;
        Long id = jdbc.query("""
                INSERT INTO duno_data_model_migration_approval
                    (migration_record_id, plan_sha256, decision, decided_by, expires_at, decision_note)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (migration_record_id) DO NOTHING
                RETURNING id
                """, rs -> rs.next() ? rs.getLong(1) : null,
                recordId, candidate.planSha256(), candidate.decision(), actor, expiry, normalizedNote);
        if (id == null) throw new IllegalStateException("该迁移计划已经完成审批，不允许重复决策");
        audit(actor, candidate.modelId(), approved
                ? "DATA_MODEL_MIGRATION_PLAN_APPROVED" : "DATA_MODEL_MIGRATION_PLAN_REJECTED");
        return new MigrationApproval(id, recordId, candidate.modelId(), candidate.planSha256(),
                candidate.decision(), actor, Instant.now(), expiry, normalizedNote, approved);
    }

    @Transactional(readOnly = true)
    public List<MigrationApproval> listMigrationApprovals(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        findSummary(modelId);
        return jdbc.query("""
                SELECT a.id, a.migration_record_id, r.model_id, a.plan_sha256,
                       r.plan_sha256 AS record_plan_sha256, r.recorded_by,
                       a.decision, a.decided_by, a.decided_at, a.expires_at,
                       a.decision_note, r.plan_snapshot::text AS plan_snapshot,
                       r.target_draft_version, r.from_release,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version
                  FROM duno_data_model_migration_approval a
                  JOIN duno_data_model_migration_record r ON r.id = a.migration_record_id
                  JOIN duno_data_model m ON m.id = r.model_id
                 WHERE r.model_id = ? ORDER BY a.decided_at DESC, a.id DESC
                """, (rs, rowNum) -> {
                    String digest = rs.getString("plan_sha256");
                    String snapshot = rs.getString("plan_snapshot");
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    boolean valid = digest.equals(rs.getString("record_plan_sha256"))
                            && isMigrationApprovalIndependent(rs.getLong("decided_by"), rs.getLong("recorded_by"))
                            && isMigrationApprovalUsable(
                                    rs.getString("decision"), snapshot, digest,
                                    expiry == null ? null : expiry.toInstant(),
                                    rs.getString("model_status"), rs.getInt("model_version"),
                                    rs.getInt("target_draft_version"), rs.getInt("published_version"),
                                    rs.getInt("from_release"), Instant.now());
                    return new MigrationApproval(rs.getLong("id"), rs.getLong("migration_record_id"),
                            rs.getLong("model_id"), digest, rs.getString("decision"),
                            rs.getLong("decided_by"), rs.getTimestamp("decided_at").toInstant(),
                            expiry == null ? null : expiry.toInstant(), rs.getString("decision_note"), valid);
                }, modelId);
    }

    @Transactional
    public MigrationTask prepareMigrationTask(long recordId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (recordId < 1) throw new IllegalArgumentException("迁移记录ID必须大于0");
        requireMigrationRecordWithinCurrentScope(recordId);
        Long preparationModelId = jdbc.queryForObject(
                "SELECT model_id FROM duno_data_model_migration_record WHERE id = ?",
                Long.class, recordId);
        if (preparationModelId == null) throw new IllegalArgumentException("迁移记录不存在");
        // Acquire the model lock before touching task, record or approval rows. The
        // same order is used by preflight recording and the PostgreSQL task trigger.
        lockStatus(preparationModelId);
        long actor = actorId();
        MigrationTask existing = jdbc.query("""
                SELECT t.id, t.migration_record_id, t.model_id, t.plan_sha256, t.status,
                       t.execution_enabled, t.created_by AS task_created_by,
                       r.plan_sha256 AS record_plan_sha256, r.plan_snapshot::text AS plan_snapshot,
                       r.recorded_by, r.target_draft_version, r.from_release, r.table_name AS record_table_name,
                       t.install_release_number, t.install_release_sha256, t.install_table_name,
                       t.install_manifest_sha256, t.install_database_name, t.install_schema_name,
                       t.install_manifest_snapshot::text AS install_manifest_snapshot,
                       t.install_manifest_bound_at,
                       jsonb_array_length(t.install_manifest_snapshot->'statements') AS install_manifest_statement_count,
                       ir.sql_sha256 AS current_release_sha256,
                       ir.table_name AS current_release_table_name,
                       ir.snapshot::text AS install_release_snapshot,
                       a.plan_sha256 AS approval_hash, a.decision, a.expires_at,
                       a.decided_by AS approval_decided_by,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version
                  FROM duno_data_model_migration_task t
                  JOIN duno_data_model_migration_record r ON r.id = t.migration_record_id
                  LEFT JOIN duno_data_model_release ir
                    ON ir.model_id = t.model_id AND ir.release_number = t.install_release_number
                  JOIN duno_data_model_migration_approval a ON a.migration_record_id = r.id
                  JOIN duno_data_model m ON m.id = t.model_id
                 WHERE t.migration_record_id = ?
                  FOR UPDATE OF t, r, a, m
                """, rs -> {
                    if (!rs.next()) return null;
                    String taskDigest = rs.getString("plan_sha256");
                    String recordDigest = rs.getString("record_plan_sha256");
                    String snapshot = rs.getString("plan_snapshot");
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    Instant expiresAt = expiry == null ? null : expiry.toInstant();
                    Long approvalDecider = (Long) rs.getObject("approval_decided_by");
                    boolean integrity = taskDigest != null && taskDigest.equals(recordDigest)
                            && verifyMigrationPlanSnapshot(snapshot, recordDigest);
                    boolean approvalIndependent = isMigrationApprovalIndependent(
                            approvalDecider, rs.getLong("recorded_by"));
                    boolean approvalValid = recordDigest != null
                            && recordDigest.equals(rs.getString("approval_hash"))
                            && approvalIndependent
                            && isMigrationApprovalUsable(rs.getString("decision"), snapshot,
                                    recordDigest, expiresAt, rs.getString("model_status"),
                                    rs.getInt("model_version"), rs.getInt("target_draft_version"),
                                    rs.getInt("published_version"), rs.getInt("from_release"), Instant.now());
                    boolean taskCreatorIndependent = isMigrationTaskCreatorIndependent(
                            rs.getLong("task_created_by"), rs.getLong("recorded_by"),
                            approvalDecider == null ? -1L : approvalDecider);
                    boolean releaseContractValid = isReleaseContractBindingValid(
                            rs.getInt("from_release"), (Integer) rs.getObject("install_release_number"),
                            rs.getString("install_release_sha256"), rs.getString("install_table_name"),
                            rs.getString("current_release_sha256"), rs.getString("current_release_table_name"),
                            rs.getString("install_release_snapshot"))
                            && java.util.Objects.equals(rs.getString("record_table_name"),
                                    rs.getString("install_table_name"));
                    boolean draftCurrent = "DRAFT".equals(rs.getString("model_status"))
                            && rs.getInt("model_version") == rs.getInt("target_draft_version")
                            && rs.getInt("published_version") == rs.getInt("from_release");
                    if (!isExistingMigrationTaskConsistent(integrity, approvalValid,
                            taskCreatorIndependent, draftCurrent, rs.getString("status"),
                            rs.getBoolean("execution_enabled")) || !releaseContractValid) {
                        throw new IllegalStateException("已有迁移任务的摘要、审批、职责分离或模型版本已失效");
                    }
                    return new MigrationTask(rs.getLong("id"), rs.getLong("migration_record_id"),
                            rs.getLong("model_id"), taskDigest, rs.getString("status"),
                            rs.getBoolean("execution_enabled"), false);
                }, recordId);
        if (existing != null) return existing;
        MigrationTaskCandidate candidate = jdbc.query("""
                SELECT r.id, r.model_id, r.plan_sha256, r.plan_snapshot::text AS plan_snapshot,
                       r.target_draft_version, r.from_release, r.recorded_by,
                       r.table_name AS record_table_name,
                       a.plan_sha256 AS approval_hash, a.decision, a.expires_at,
                       a.decided_by AS approval_decided_by,
                       rel.release_number AS install_release_number,
                       rel.sql_sha256 AS install_release_sha256,
                       rel.table_name AS install_table_name,
                       rel.snapshot::text AS install_release_snapshot,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version
                  FROM duno_data_model_migration_record r
                  JOIN duno_data_model_migration_approval a
                    ON a.migration_record_id = r.id
                  LEFT JOIN duno_data_model_release rel
                    ON rel.model_id = r.model_id AND rel.release_number = r.from_release
                  JOIN duno_data_model m ON m.id = r.model_id
                 WHERE r.id = ?
                 FOR UPDATE OF r, a, m
                """, rs -> {
                    if (!rs.next()) throw new IllegalArgumentException("迁移计划不存在或尚未审批");
                    String digest = rs.getString("plan_sha256");
                    String snapshot = rs.getString("plan_snapshot");
                    String decision = rs.getString("decision");
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    Instant expiresAt = expiry == null ? null : expiry.toInstant();
                    String status = rs.getString("model_status");
                    int version = rs.getInt("model_version");
                    int targetVersion = rs.getInt("target_draft_version");
                    int publishedVersion = rs.getInt("published_version");
                    int fromRelease = rs.getInt("from_release");
                    boolean integrity = verifyMigrationPlanSnapshot(snapshot, digest);
                    boolean approvalIndependent = isMigrationApprovalIndependent(
                            (Long) rs.getObject("approval_decided_by"), rs.getLong("recorded_by"));
                    boolean approvalValid = approvalIndependent
                            && digest.equals(rs.getString("approval_hash"))
                            && isMigrationApprovalUsable(decision, snapshot, digest, expiresAt,
                                    status, version, targetVersion, publishedVersion, fromRelease, Instant.now());
                    boolean draftCurrent = "DRAFT".equals(status)
                            && version == targetVersion && publishedVersion == fromRelease;
                    if (!isMigrationTaskPreparationAllowed(integrity, approvalValid, draftCurrent)) {
                        throw new IllegalStateException("迁移计划预检未通过，不能创建执行任务");
                    }
                    Integer releaseNumber = (Integer) rs.getObject("install_release_number");
                    String releaseDigest = rs.getString("install_release_sha256");
                    String releaseTable = rs.getString("install_table_name");
                    String releaseSnapshot = rs.getString("install_release_snapshot");
                    if (!isReleaseContractBindingValid(fromRelease, releaseNumber, releaseDigest,
                            releaseTable, releaseDigest, releaseTable, releaseSnapshot)
                            || !java.util.Objects.equals(rs.getString("record_table_name"), releaseTable)) {
                        throw new IllegalStateException("迁移任务无法绑定当前不可变发布契约");
                    }
                    return new MigrationTaskCandidate(rs.getLong("id"), rs.getLong("model_id"),
                            digest, targetVersion, fromRelease, rs.getLong("recorded_by"),
                            rs.getLong("approval_decided_by"), releaseNumber, releaseDigest, releaseTable);
                }, recordId);
        requireFreshMigrationPreflight(recordId, candidate.planSha256());
        if (!isMigrationTaskCreatorIndependent(actor, candidate.planAuthor(), candidate.approvalDecider())) {
            throw new IdentityAccessDeniedException("迁移任务创建者必须同时区别于计划创建者和审批人");
        }
        String idempotencyKey = "migration:" + candidate.recordId() + ":" + candidate.planSha256();
        Long taskId = jdbc.query("""
                INSERT INTO duno_data_model_migration_task
                    (migration_record_id, model_id, plan_sha256, idempotency_key, status,
                     execution_enabled, created_by, install_release_number,
                     install_release_sha256, install_table_name)
                VALUES (?, ?, ?, ?, 'PREPARED', FALSE, ?, ?, ?, ?)
                ON CONFLICT (migration_record_id) DO NOTHING
                RETURNING id
                """, rs -> rs.next() ? rs.getLong(1) : null,
                candidate.recordId(), candidate.modelId(), candidate.planSha256(), idempotencyKey, actor,
                candidate.releaseNumber(), candidate.releaseSha256(), candidate.releaseTableName());
        boolean created = taskId != null;
        if (!created) {
            taskId = jdbc.queryForObject("""
                    SELECT id FROM duno_data_model_migration_task
                     WHERE migration_record_id = ? AND plan_sha256 = ?
                    """, Long.class, candidate.recordId(), candidate.planSha256());
            if (taskId == null) throw new IllegalStateException("已有任务与当前迁移计划不一致");
        } else {
            jdbc.update("""
                    INSERT INTO duno_data_model_migration_task_event
                        (task_id, event_type, from_status, to_status, actor_user_id, detail)
                    VALUES (?, 'TASK_PREPARED', NULL, 'PREPARED', ?, '审批及版本预检通过；DDL执行保持关闭')
                    """, taskId, actor);
            audit(actor, candidate.modelId(), "DATA_MODEL_MIGRATION_TASK_PREPARED");
        }
        return new MigrationTask(taskId, candidate.recordId(), candidate.modelId(),
                candidate.planSha256(), "PREPARED", false, created);
    }

    @Transactional
    public MigrationExecutionAttempt recordBlockedMigrationExecutionAttempt(long taskId, String idempotencyKey) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        if (idempotencyKey == null
                || !idempotencyKey.matches("[A-Za-z0-9][A-Za-z0-9._:-]{7,127}")) {
            throw new IllegalArgumentException("幂等键必须为8到128位字母、数字、点、下划线、冒号或连字符");
        }
        requireMigrationTaskWithinCurrentScope(taskId);
        Long modelId = jdbc.queryForObject(
                "SELECT model_id FROM duno_data_model_migration_task WHERE id = ?",
                Long.class, taskId);
        if (modelId == null) throw new IllegalArgumentException("迁移任务不存在");
        // Keep the global model -> task lock order used by preflight and task preparation.
        lockStatus(modelId);
        long actor = actorId();
        Integer taskExists = jdbc.query("""
                SELECT 1 FROM duno_data_model_migration_task
                 WHERE id = ? AND model_id = ? AND execution_enabled = FALSE
                 FOR UPDATE
                """, rs -> rs.next() ? rs.getInt(1) : null, taskId, modelId);
        if (taskExists == null) throw new IllegalStateException("迁移任务不存在或执行开关状态异常");

        Long attemptId = jdbc.query("""
                INSERT INTO duno_data_model_migration_execution_attempt
                    (task_id, idempotency_key, requested_operation, outcome, reason, actor_user_id)
                VALUES (?, ?, 'EXECUTE', 'BLOCKED_EXECUTION_DISABLED',
                        'DDL execution is disabled for this product release', ?)
                ON CONFLICT (task_id, idempotency_key) DO NOTHING
                RETURNING id
                """, rs -> rs.next() ? rs.getLong(1) : null, taskId, idempotencyKey, actor);
        if (attemptId == null) {
            return jdbc.query("""
                    SELECT id, task_id, idempotency_key, requested_operation, outcome,
                           reason, actor_user_id, recorded_at
                      FROM duno_data_model_migration_execution_attempt
                     WHERE task_id = ? AND idempotency_key = ?
                    """, rs -> {
                if (!rs.next()) throw new IllegalStateException("执行尝试幂等记录无法读取");
                if (rs.getLong("actor_user_id") != actor) {
                    throw new IllegalArgumentException("该幂等键已被其他操作者使用");
                }
                return new MigrationExecutionAttempt(rs.getLong("id"), rs.getLong("task_id"),
                        rs.getString("idempotency_key"), rs.getString("requested_operation"),
                        rs.getString("outcome"), rs.getString("reason"), rs.getLong("actor_user_id"),
                        rs.getTimestamp("recorded_at").toInstant());
            }, taskId, idempotencyKey);
        }
        return jdbc.query("""
                SELECT id, task_id, idempotency_key, requested_operation, outcome,
                       reason, actor_user_id, recorded_at
                  FROM duno_data_model_migration_execution_attempt
                 WHERE id = ?
                """, rs -> {
            if (!rs.next()) throw new IllegalStateException("执行尝试记录无法读取");
            return new MigrationExecutionAttempt(rs.getLong("id"), rs.getLong("task_id"),
                    rs.getString("idempotency_key"), rs.getString("requested_operation"),
                    rs.getString("outcome"), rs.getString("reason"), rs.getLong("actor_user_id"),
                    rs.getTimestamp("recorded_at").toInstant());
        }, attemptId);
    }

    @Transactional(readOnly = true)
    public List<MigrationExecutionAttempt> listMigrationExecutionAttempts(
            long taskId, long afterId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        if (afterId < 0 || limit < 1 || limit > 200) {
            throw new IllegalArgumentException("执行尝试游标不能小于0，分页大小必须在1到200之间");
        }
        requireMigrationTaskWithinCurrentScope(taskId);
        return jdbc.query("""
                SELECT id, task_id, idempotency_key, requested_operation, outcome,
                       reason, actor_user_id, recorded_at
                  FROM duno_data_model_migration_execution_attempt
                 WHERE task_id = ? AND id > ?
                 ORDER BY id
                 LIMIT ?
                """, (rs, rowNum) -> new MigrationExecutionAttempt(rs.getLong("id"),
                rs.getLong("task_id"), rs.getString("idempotency_key"),
                rs.getString("requested_operation"), rs.getString("outcome"),
                rs.getString("reason"), rs.getLong("actor_user_id"),
                rs.getTimestamp("recorded_at").toInstant()), taskId, afterId, limit);
    }

    @Transactional
    public MigrationTask cancelMigrationTask(long taskId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        requireMigrationTaskWithinCurrentScope(taskId);
        long actor = actorId();
        MigrationTask current = jdbc.query("""
                SELECT id, migration_record_id, model_id, plan_sha256, status, execution_enabled
                  FROM duno_data_model_migration_task
                 WHERE id = ?
                 FOR UPDATE
                """, rs -> {
                    if (!rs.next()) throw new IllegalArgumentException("迁移任务不存在");
                    return new MigrationTask(rs.getLong("id"), rs.getLong("migration_record_id"),
                            rs.getLong("model_id"), rs.getString("plan_sha256"),
                            rs.getString("status"), rs.getBoolean("execution_enabled"), false);
                }, taskId);
        if (!isMigrationTaskCancellationAllowed(current.status(), current.executionEnabled())) {
            throw new IllegalStateException("只有尚未执行且执行开关关闭的 PREPARED 任务可以取消");
        }
        int changed = jdbc.update("""
                UPDATE duno_data_model_migration_task
                   SET status = 'CANCELLED', updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'PREPARED' AND execution_enabled = FALSE
                """, taskId);
        if (changed != 1) {
            throw new IllegalStateException("迁移任务状态已变化，取消操作未完成");
        }
        jdbc.update("""
                INSERT INTO duno_data_model_migration_task_event
                    (task_id, event_type, from_status, to_status, actor_user_id, detail)
                VALUES (?, 'TASK_CANCELLED', 'PREPARED', 'CANCELLED', ?, '操作者主动取消；未执行任何SQL')
                """, taskId, actor);
        audit(actor, current.modelId(), "DATA_MODEL_MIGRATION_TASK_CANCELLED");
        return new MigrationTask(current.id(), current.migrationRecordId(), current.modelId(),
                current.planSha256(), "CANCELLED", false, false);
    }

    @Transactional(readOnly = true)
    public List<MigrationTask> listMigrationTasks(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        findSummary(modelId);
        return jdbc.query("""
                SELECT id, migration_record_id, model_id, plan_sha256, status,
                       execution_enabled, (created_at) AS created_at
                  FROM duno_data_model_migration_task
                 WHERE model_id = ? ORDER BY created_at DESC, id DESC
                """, (rs, rowNum) -> new MigrationTask(rs.getLong("id"),
                rs.getLong("migration_record_id"), rs.getLong("model_id"),
                rs.getString("plan_sha256"), rs.getString("status"),
                rs.getBoolean("execution_enabled"), false), modelId);
    }

    @Transactional(readOnly = true)
    public MigrationTaskInspection inspectMigrationTask(long taskId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireMigrationTaskWithinCurrentScope(taskId);
        return jdbc.query("""
                SELECT t.id, t.migration_record_id, t.model_id, t.plan_sha256 AS task_plan_sha256,
                       t.status AS task_status, t.execution_enabled, t.created_by AS task_created_by,
                       t.install_release_number, t.install_release_sha256, t.install_table_name,
                       t.install_manifest_sha256, t.install_database_name, t.install_schema_name,
                       t.install_manifest_snapshot::text AS install_manifest_snapshot,
                       t.install_manifest_bound_at,
                       jsonb_array_length(t.install_manifest_snapshot->'statements')
                           AS install_manifest_statement_count,
                       ir.sql_sha256 AS current_release_sha256,
                       ir.table_name AS current_release_table_name,
                       ir.snapshot::text AS install_release_snapshot,
                       r.plan_sha256 AS record_plan_sha256, r.plan_snapshot::text AS plan_snapshot,
                       r.target_draft_version, r.from_release, r.recorded_by,
                       r.table_name AS record_table_name,
                       a.plan_sha256 AS approval_hash, a.decision, a.expires_at,
                       a.decided_by AS approval_decided_by,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version
                  FROM duno_data_model_migration_task t
                  JOIN duno_data_model_migration_record r ON r.id = t.migration_record_id
                  JOIN duno_data_model m ON m.id = t.model_id
                  LEFT JOIN duno_data_model_release ir
                    ON ir.model_id = t.model_id AND ir.release_number = t.install_release_number
                  LEFT JOIN duno_data_model_migration_approval a
                    ON a.migration_record_id = r.id
                 WHERE t.id = ?
                """, rs -> {
                    if (!rs.next()) throw new IllegalArgumentException("迁移任务不存在");
                    String taskDigest = rs.getString("task_plan_sha256");
                    String recordDigest = rs.getString("record_plan_sha256");
                    String snapshot = rs.getString("plan_snapshot");
                    boolean integrity = taskDigest != null && taskDigest.equals(recordDigest)
                            && verifyMigrationPlanSnapshot(snapshot, recordDigest);
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    Instant expiresAt = expiry == null ? null : expiry.toInstant();
                    int modelVersion = rs.getInt("model_version");
                    int targetVersion = rs.getInt("target_draft_version");
                    int publishedVersion = rs.getInt("published_version");
                    int fromRelease = rs.getInt("from_release");
                    Long approvalDecider = (Long) rs.getObject("approval_decided_by");
                    boolean approvalIndependent = isMigrationApprovalIndependent(
                            approvalDecider, rs.getLong("recorded_by"));
                    boolean taskCreatorIndependent = isMigrationTaskCreatorIndependent(
                            rs.getLong("task_created_by"), rs.getLong("recorded_by"),
                            approvalDecider == null ? -1L : approvalDecider);
                    boolean approvalValid = recordDigest != null
                            && recordDigest.equals(rs.getString("approval_hash"))
                            && approvalIndependent
                            && isMigrationApprovalUsable(rs.getString("decision"), snapshot,
                                    recordDigest, expiresAt, rs.getString("model_status"),
                                    modelVersion, targetVersion, publishedVersion,
                                    fromRelease, Instant.now());
                    boolean draftCurrent = "DRAFT".equals(rs.getString("model_status"))
                            && modelVersion == targetVersion && publishedVersion == fromRelease;
                    boolean releaseContractValid = isReleaseContractBindingValid(
                            fromRelease, (Integer) rs.getObject("install_release_number"),
                            rs.getString("install_release_sha256"), rs.getString("install_table_name"),
                            rs.getString("current_release_sha256"), rs.getString("current_release_table_name"),
                            rs.getString("install_release_snapshot"))
                            && java.util.Objects.equals(rs.getString("record_table_name"),
                                    rs.getString("install_table_name"));
                    String status = rs.getString("task_status");
                    boolean executionEnabled = rs.getBoolean("execution_enabled");
                    String installManifestDigest = rs.getString("install_manifest_sha256");
                    boolean installManifestBound = installManifestDigest != null;
                    boolean installManifestIntegrityVerified = installManifestBound
                            && ModelReleaseDdlManifestService.verifyInstallManifestSnapshot(
                                    rs.getString("install_database_name"), rs.getString("install_schema_name"),
                                    rs.getString("install_release_sha256"),
                                    rs.getString("install_manifest_snapshot"), installManifestDigest);
                    List<String> blockers = new ArrayList<>(migrationTaskInspectionBlockers(
                            integrity, approvalValid, approvalIndependent, taskCreatorIndependent,
                            draftCurrent, status, executionEnabled));
                    if (!releaseContractValid) blockers.add("任务绑定的发布版本、表名或 SQL 摘要与不可变发布记录不一致");
                    if (installManifestBound && !installManifestIntegrityVerified) {
                        blockers.add("已绑定的环境化安装清单快照或 SHA-256 摘要校验失败");
                    }
                    return new MigrationTaskInspection(rs.getLong("id"),
                            rs.getLong("migration_record_id"), rs.getLong("model_id"),
                            taskDigest, status, integrity, approvalValid, approvalIndependent,
                            taskCreatorIndependent, draftCurrent, executionEnabled, false,
                            (Integer) rs.getObject("install_release_number"),
                            rs.getString("install_release_sha256"), rs.getString("install_table_name"),
                            installManifestDigest, rs.getString("install_database_name"),
                            rs.getString("install_schema_name"), installManifestBound,
                            installManifestIntegrityVerified,
                            rs.getTimestamp("install_manifest_bound_at") == null ? null
                                    : rs.getTimestamp("install_manifest_bound_at").toInstant(),
                            rs.getInt("install_manifest_statement_count"),
                            expiresAt, blockers);
                }, taskId);
    }

    @Transactional(readOnly = true)
    public List<MigrationTaskEvent> listMigrationTaskEvents(long taskId, long afterId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        if (!isMigrationTaskEventPageValid(afterId, limit)) {
            throw new IllegalArgumentException("事件游标不能小于0，分页大小必须在1到200之间");
        }
        requireMigrationTaskWithinCurrentScope(taskId);
        Integer exists = jdbc.query("""
                SELECT 1 FROM duno_data_model_migration_task WHERE id = ?
                """, rs -> rs.next() ? rs.getInt(1) : null, taskId);
        if (exists == null) throw new IllegalArgumentException("迁移任务不存在");
        return jdbc.query("""
                SELECT id, task_id, event_type, from_status, to_status,
                       actor_user_id, detail, occurred_at
                  FROM duno_data_model_migration_task_event
                 WHERE task_id = ? AND id > ?
                 ORDER BY id
                 LIMIT ?
                """, (rs, rowNum) -> new MigrationTaskEvent(rs.getLong("id"),
                rs.getLong("task_id"), rs.getString("event_type"),
                rs.getString("from_status"), rs.getString("to_status"),
                rs.getLong("actor_user_id"), rs.getString("detail"),
                rs.getTimestamp("occurred_at").toInstant()), taskId, afterId, limit);
    }

    @Transactional(readOnly = true)
    public List<MigrationPreflightHistoryItem> listMigrationPreflightHistory(
            long recordId, long afterId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (!isMigrationPreflightHistoryPageValid(afterId, limit)) {
            throw new IllegalArgumentException("预检历史游标不能小于0，分页大小必须在1到200之间");
        }
        requireMigrationRecordWithinCurrentScope(recordId);
        return jdbc.query("""
                SELECT p.id, p.migration_record_id, p.model_id, p.plan_sha256,
                       p.preflight_sha256, p.preflight_snapshot::text AS preflight_snapshot,
                       p.review_ready, p.recorded_by, p.recorded_at, p.expires_at,
                       p.id = (SELECT latest.id
                                 FROM duno_data_model_migration_preflight latest
                                WHERE latest.migration_record_id = p.migration_record_id
                                ORDER BY latest.recorded_at DESC, latest.id DESC
                                LIMIT 1) AS latest
                  FROM duno_data_model_migration_preflight p
                 WHERE p.migration_record_id = ? AND p.id > ?
                 ORDER BY p.id
                 LIMIT ?
                """, (rs, rowNum) -> {
            String snapshot = rs.getString("preflight_snapshot");
            String planDigest = rs.getString("plan_sha256");
            String digest = rs.getString("preflight_sha256");
            Instant recordedAt = rs.getTimestamp("recorded_at").toInstant();
            Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
            boolean integrityVerified = verifyMigrationPreflightHistorySnapshot(
                    snapshot, digest, planDigest, recordId, rs.getLong("model_id"));
            boolean reviewReady = rs.getBoolean("review_ready");
            Instant now = Instant.now();
            List<String> blockers = new ArrayList<>();
            try {
                var node = JSON.readTree(snapshot);
                var blockerNodes = node.path("blockers");
                if (blockerNodes.isArray()) {
                    blockerNodes.forEach(value -> blockers.add(value.asText()));
                }
            } catch (java.io.IOException invalidSnapshot) {
                blockers.add("预检快照无法解析");
            }
            return new MigrationPreflightHistoryItem(
                    rs.getLong("id"), rs.getLong("migration_record_id"), rs.getLong("model_id"),
                    planDigest, digest, integrityVerified, reviewReady,
                    rs.getBoolean("latest"), rs.getLong("recorded_by"), recordedAt, expiresAt,
                    !recordedAt.isAfter(now) && expiresAt.isAfter(now),
                    blockers, snapshot);
        }, recordId, afterId, limit);
    }

    @Transactional(readOnly = true)
    public MigrationPreflight migrationPreflight(long recordId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireMigrationRecordWithinCurrentScope(recordId);
        return loadMigrationPreflight(recordId);
    }

    @Transactional
    public MigrationPreflightEvidence recordMigrationPreflight(long recordId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        requireMigrationRecordWithinCurrentScope(recordId);
        Long modelId = jdbc.queryForObject(
                "SELECT model_id FROM duno_data_model_migration_record WHERE id = ?",
                Long.class, recordId);
        if (modelId == null) throw new IllegalArgumentException("迁移记录不存在");
        lockStatus(modelId);
        long actor = actorId();
        MigrationPreflight preflight = loadMigrationPreflight(recordId);
        Instant recordedAt = Instant.now();
        Instant expiresAt = recordedAt.plusSeconds(900);
        PreflightEvidenceSnapshot evidence = new PreflightEvidenceSnapshot(
                recordId, modelId, preflight.planSha256(), preflight.integrityVerified(),
                preflight.approvalValid(), preflight.draftCurrent(), preflight.reviewReady(),
                false, recordedAt.toString(), expiresAt.toString(), preflight.blockers());
        try {
            String snapshot = JSON.writeValueAsString(evidence);
            snapshot = jdbc.queryForObject("SELECT ?::jsonb::text", String.class, snapshot);
            String digest = sha256(snapshot);
            Long id = jdbc.query("""
                    INSERT INTO duno_data_model_migration_preflight
                        (migration_record_id, model_id, plan_sha256, preflight_sha256,
                         preflight_snapshot, review_ready, recorded_by, recorded_at, expires_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                    RETURNING id
                    """, rs -> rs.next() ? rs.getLong(1) : null,
                    recordId, modelId, preflight.planSha256(), digest, snapshot,
                    preflight.reviewReady(), actor, recordedAt, expiresAt);
            if (id == null) throw new IllegalStateException("迁移预检证据未能持久化");
            audit(actor, modelId, "DATA_MODEL_MIGRATION_PREFLIGHT_RECORDED");
            return new MigrationPreflightEvidence(id, recordId, modelId, preflight.planSha256(),
                    digest, preflight.integrityVerified(), preflight.approvalValid(),
                    preflight.draftCurrent(), preflight.reviewReady(), false,
                    preflight.blockers(), recordedAt, expiresAt, snapshot);
        } catch (java.io.IOException serializationFailure) {
            throw new IllegalStateException("迁移预检证据无法安全序列化，未创建记录", serializationFailure);
        }
    }

    private MigrationPreflight loadMigrationPreflight(long recordId) {
        return jdbc.query("""
                SELECT r.id, r.model_id, r.plan_sha256, r.plan_snapshot::text AS plan_snapshot,
                       r.target_draft_version, r.from_release, r.recorded_by,
                       a.plan_sha256 AS approval_hash, a.decision, a.expires_at,
                       a.decided_by AS approval_decided_by,
                       m.status AS model_status, m.version AS model_version,
                       m.published_version
                  FROM duno_data_model_migration_record r
                  JOIN duno_data_model m ON m.id = r.model_id
                  LEFT JOIN duno_data_model_migration_approval a
                    ON a.migration_record_id = r.id
                 WHERE r.id = ?
                """, rs -> {
                    if (!rs.next()) throw new IllegalArgumentException("迁移记录不存在");
                    Instant now = Instant.now();
                    String digest = rs.getString("plan_sha256");
                    boolean integrity = verifyMigrationPlanSnapshot(
                            rs.getString("plan_snapshot"), digest);
                    String decision = rs.getString("decision");
                    String approvalHash = rs.getString("approval_hash");
                    java.sql.Timestamp expiry = rs.getTimestamp("expires_at");
                    Instant expiresAt = expiry == null ? null : expiry.toInstant();
                    String status = rs.getString("model_status");
                    int version = rs.getInt("model_version");
                    int targetVersion = rs.getInt("target_draft_version");
                    int publishedVersion = rs.getInt("published_version");
                    int fromRelease = rs.getInt("from_release");
                    boolean draftCurrent = "DRAFT".equals(status)
                            && version == targetVersion && publishedVersion == fromRelease;
                    boolean approvalIndependent = isMigrationApprovalIndependent(
                            (Long) rs.getObject("approval_decided_by"), rs.getLong("recorded_by"));
                    boolean approvalValid = approvalIndependent
                            && isMigrationApprovalUsable(
                                    decision, rs.getString("plan_snapshot"),
                                    digest, expiresAt, status, version, targetVersion,
                                    publishedVersion, fromRelease, now)
                            && digest.equals(approvalHash);
                    List<String> blockers = new ArrayList<>();
                    if (!integrity) blockers.add("迁移计划快照摘要校验失败");
                    if (!approvalIndependent) blockers.add("审批人与迁移计划创建者必须是不同用户");
                    if (!"APPROVED".equals(decision)) {
                        blockers.add("迁移计划尚未获得批准" + ("REJECTED".equals(decision) ? "（已拒绝）" : ""));
                    } else if (!approvalValid) {
                        blockers.add("审批已失效、摘要不匹配或已过期");
                    }
                    if (!draftCurrent) blockers.add("模型状态或版本已变化，需要重新生成并审批迁移计划");
                    return new MigrationPreflight(recordId, rs.getLong("model_id"), digest,
                            integrity, approvalValid, draftCurrent, blockers.isEmpty(),
                            false, blockers);
                }, recordId);
    }

    @Transactional
    public ModelRelease publish(long modelId, int expectedVersion) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (modelId < 1 || expectedVersion < 1) {
            throw new IllegalArgumentException("模型ID和版本必须大于0");
        }
        long actor = actorId();
        String status = lockStatus(modelId);
        if (!"DRAFT".equals(status)) {
            throw new IdentityAccessDeniedException("只有草稿状态的数据模型可以发布");
        }
        Integer currentVersion = jdbc.queryForObject(
                "SELECT version FROM duno_data_model WHERE id = ?", Integer.class, modelId);
        if (currentVersion == null || currentVersion != expectedVersion) {
            throw new DataModelVersionConflictException();
        }
        ModelDetail detail = findDetail(modelId);
        List<ModelRelationDefinition> relations = loadRelations(modelId);
        String sql = renderCreateTableSql(detail.model(), detail.fields(), detail.indexes())
                + renderRelationSql(detail.model().modelCode(), relations);
        String tableName = physicalTableName(detail.model().modelCode());
        String digest = sha256(sql);
        Integer previousRelease = jdbc.queryForObject(
                "SELECT published_version FROM duno_data_model WHERE id = ?", Integer.class, modelId);
        int releaseNumber = (previousRelease == null ? 0 : previousRelease) + 1;
        ModelRelease release = jdbc.queryForObject("""
                INSERT INTO duno_data_model_release
                    (model_id, release_number, source_model_version, table_name,
                     sql_sha256, snapshot, released_by)
                VALUES (?, ?, ?, ?, ?, jsonb_build_object(
                    'modelCode', ?, 'modelName', ?, 'description', ?, 'tableName', ?, 'sql', ?,
                    'fields', COALESCE((
                        SELECT jsonb_agg(jsonb_build_object(
                            'fieldCode', field_code, 'fieldName', field_name,
                            'fieldType', field_type, 'required', required,
                            'uniqueValue', unique_value, 'lengthLimit', length_limit,
                            'sortOrder', sort_order, 'sensitive', sensitive
                        ) ORDER BY sort_order, id)
                        FROM duno_data_model_field WHERE model_id = ?
                    ), '[]'::jsonb),
                    'indexes', COALESCE((
                        SELECT jsonb_agg(jsonb_build_object(
                            'indexCode', index_code, 'fieldCodes', field_codes,
                            'uniqueValue', unique_value, 'sortOrder', sort_order
                        ) ORDER BY sort_order, id)
                        FROM duno_data_model_index WHERE model_id = ?
                    ), '[]'::jsonb),
                    'relations', COALESCE((
                        SELECT jsonb_agg(jsonb_build_object(
                            'relationCode', relation_code, 'targetModelId', target_model_id,
                            'sourceFieldCode', source_field_code, 'targetFieldCode', target_field_code,
                            'onDelete', on_delete, 'onUpdate', on_update, 'sortOrder', sort_order
                        ) ORDER BY sort_order, id)
                        FROM duno_data_model_relation WHERE source_model_id = ?
                    ), '[]'::jsonb)
                ), ?)
                RETURNING release_number, source_model_version, table_name, sql_sha256,
                          snapshot::text AS snapshot, released_at
                """, (rs, rowNum) -> new ModelRelease(
                rs.getInt("release_number"), rs.getInt("source_model_version"),
                rs.getString("table_name"), rs.getString("sql_sha256"),
                rs.getString("snapshot"), rs.getTimestamp("released_at").toInstant(),
                verifyReleaseSnapshot(rs.getString("table_name"), rs.getString("sql_sha256"),
                        rs.getString("snapshot"))),
                modelId, releaseNumber, currentVersion, tableName, digest,
                detail.model().modelCode(), detail.model().modelName(), detail.model().description(),
                tableName, sql, modelId, modelId, modelId, actor);
        int changed = jdbc.update("""
                UPDATE duno_data_model
                   SET published_version = ?, version = version + 1,
                       updated_by = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'DRAFT' AND version = ?
                """, releaseNumber, actor, modelId, expectedVersion);
        if (changed != 1) throw new DataModelVersionConflictException();
        audit(actor, modelId, "DATA_MODEL_RELEASE_PUBLISHED");
        return release;
    }

    static boolean verifyMigrationPreflightHistorySnapshot(String snapshot, String expectedDigest,
                                                           String expectedPlanDigest,
                                                           long expectedRecordId, long expectedModelId) {
        if (snapshot == null || expectedDigest == null || expectedPlanDigest == null
                || !expectedDigest.matches("[0-9a-f]{64}")
                || !expectedPlanDigest.matches("[0-9a-f]{64}")
                || !sha256(snapshot).equals(expectedDigest)) return false;
        try {
            var node = JSON.readTree(snapshot);
            return expectedPlanDigest.equals(node.path("planSha256").asText(null))
                    && node.path("recordId").asLong(-1) == expectedRecordId
                    && node.path("modelId").asLong(-1) == expectedModelId
                    && node.path("integrityVerified").asBoolean(false)
                    && !node.path("executionEnabled").asBoolean(true);
        } catch (java.io.IOException invalidSnapshot) {
            return false;
        }
    }

    static boolean verifyMigrationPreflightSnapshot(String snapshot, String expectedDigest,
                                                    String expectedPlanDigest) {
        if (snapshot == null || expectedDigest == null || expectedPlanDigest == null
                || !expectedDigest.matches("[0-9a-f]{64}")
                || !expectedPlanDigest.matches("[0-9a-f]{64}")
                || !sha256(snapshot).equals(expectedDigest)) return false;
        try {
            var node = JSON.readTree(snapshot);
            return expectedPlanDigest.equals(node.path("planSha256").asText(null))
                    && node.path("integrityVerified").asBoolean(false)
                    && node.path("approvalValid").asBoolean(false)
                    && node.path("draftCurrent").asBoolean(false)
                    && node.path("reviewReady").asBoolean(false)
                    && !node.path("executionEnabled").asBoolean(true);
        } catch (java.io.IOException invalidSnapshot) {
            return false;
        }
    }

    static boolean verifyMigrationPlanSnapshot(String snapshot, String expectedDigest) {
        return snapshot != null && expectedDigest != null && expectedDigest.matches("[0-9a-f]{64}")
                && sha256(snapshot).equals(expectedDigest);
    }

    static boolean verifyReleaseSnapshot(String tableName, String expectedDigest, String snapshot) {
        if (tableName == null || expectedDigest == null || snapshot == null) return false;
        try {
            var node = JSON.readTree(snapshot);
            String snapshotTable = node.path("tableName").asText(null);
            String sql = node.path("sql").asText(null);
            return tableName.equals(snapshotTable) && sql != null
                    && expectedDigest.equals(sha256(sql));
        } catch (java.io.IOException invalidSnapshot) {
            return false;
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    @Transactional
    public long create(String code, String name, String description, List<FieldDefinition> fields) {
        return create(code, name, description, fields, List.of());
    }

    @Transactional
    public long create(String code, String name, String description, List<FieldDefinition> fields,
                       List<IndexDefinition> indexes) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        validateModel(code, name, description, fields);
        validateIndexes(fields, indexes);
        long actor = actorId();
        Long id = jdbc.queryForObject("""
                INSERT INTO duno_data_model
                    (model_code, model_name, description, created_by, updated_by)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, code, name, normalizeDescription(description), actor, actor);
        if (id == null) throw new IllegalStateException("数据模型创建失败");
        replaceFields(id, fields);
        replaceIndexes(id, indexes);
        audit(actor, id, "DATA_MODEL_DRAFT_CREATED");
        return id;
    }

    @Transactional
    public boolean update(long modelId, int expectedVersion, String name, String description, List<FieldDefinition> fields) {
        return update(modelId, expectedVersion, name, description, fields, null);
    }

    @Transactional
    public boolean update(long modelId, int expectedVersion, String name, String description,
                          List<FieldDefinition> fields, List<IndexDefinition> indexes) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
        if (expectedVersion < 1) throw new IllegalArgumentException("模型版本必须大于0");
        validateModelName(name, description);
        validateFields(fields);
        if (indexes != null) validateIndexes(fields, indexes);
        long actor = actorId();
        String status = lockStatus(modelId);
        if (!"DRAFT".equals(status)) {
            throw new IdentityAccessDeniedException("只有草稿状态的数据模型可以编辑");
        }
        Integer currentVersion = jdbc.queryForObject(
                "SELECT version FROM duno_data_model WHERE id = ?", Integer.class, modelId);
        if (currentVersion == null || currentVersion != expectedVersion) {
            throw new DataModelVersionConflictException();
        }
        List<IndexDefinition> effectiveIndexes = indexes == null
                ? findDetail(modelId).indexes() : indexes;
        validateIndexes(fields, effectiveIndexes);
        int changed = jdbc.update("""
                UPDATE duno_data_model
                   SET model_name = ?, description = ?, version = version + 1,
                       updated_by = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ? AND status = 'DRAFT' AND version = ?
                """, name, normalizeDescription(description), actor, modelId, expectedVersion);
        if (changed != 1) throw new IllegalArgumentException("数据模型不存在或状态已变化");
        replaceFields(modelId, fields);
        replaceIndexes(modelId, effectiveIndexes);
        audit(actor, modelId, "DATA_MODEL_DRAFT_UPDATED");
        return true;
    }

    @Transactional(readOnly = true)
    public ModelSqlPreview preview(long modelId) {
        ModelDetail detail = get(modelId);
        if (!"DRAFT".equals(detail.model().status())) {
            throw new IdentityAccessDeniedException("只有草稿状态的数据模型可以生成建表预览");
        }
        return new ModelSqlPreview(physicalTableName(detail.model().modelCode()),
                renderCreateTableSql(detail.model(), detail.fields(), detail.indexes()),
                List.of("此内容仅为 SQL 预览，不会执行或修改数据库。",
                        "created_by、updated_by 和 version 为系统管理列，未来 CRUD 服务必须从认证身份和并发令牌维护，不能接受客户端覆盖。",
                        "tenant_id 与 deleted_at 尚未生成；租户隔离和软删除策略仍需独立设计验收。",
                        "发布前仍需完成租户隔离、数据权限和字段迁移策略评审。",
                        "唯一值字段将生成唯一约束；PostgreSQL 允许唯一约束包含多个 NULL。"));
    }

    static String physicalTableName(String modelCode) {
        if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")) {
            throw new IllegalArgumentException("模型编码不符合安全标识符规则");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(modelCode.getBytes(StandardCharsets.UTF_8));
            String suffix = HexFormat.of().formatHex(digest, 0, 4);
            String readable = modelCode.substring(0, Math.min(modelCode.length(), 42));
            return "duno_biz_" + readable + "_" + suffix;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    static String renderCreateTableSql(ModelSummary model, List<FieldDefinition> fields) {
        return renderCreateTableSql(model, fields, List.of());
    }

    static String renderCreateTableSql(ModelSummary model, List<FieldDefinition> fields,
                                       List<IndexDefinition> indexes) {
        return String.join("\n", renderCreateTableStatements(model, fields, indexes));
    }

    static List<String> renderCreateTableStatements(ModelSummary model, List<FieldDefinition> fields,
                                                     List<IndexDefinition> indexes) {
        if (model == null || fields == null || fields.size() > MAX_FIELDS) {
            throw new IllegalArgumentException("模型或字段定义无效");
        }
        validateFields(fields);
        validateIndexes(fields, indexes);
        String table = physicalTableName(model.modelCode());
        List<String> columns = new ArrayList<>();
        columns.add("    \"id\" BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY");
        for (FieldDefinition field : fields) {
            StringBuilder column = new StringBuilder("    \"")
                    .append(field.fieldCode()).append("\" ").append(postgresType(field));
            if (field.required()) column.append(" NOT NULL");
            if (field.uniqueValue()) column.append(" UNIQUE");
            columns.add(column.toString());
        }
        // System-managed ownership/audit columns are never part of user field metadata.
        // created_by is immutable after insert; updated_by is refreshed on every update.
        columns.add("    \"created_by\" BIGINT NOT NULL");
        columns.add("    \"updated_by\" BIGINT NOT NULL");
        // Optimistic concurrency token; runtime UPDATE must match and increment this value.
        columns.add("    \"version\" BIGINT NOT NULL DEFAULT 1");
        columns.add("    \"created_at\" TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP");
        columns.add("    \"updated_at\" TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP");
        String createTable = "CREATE TABLE \"" + table + "\" (\n"
                + String.join(",\n", columns) + "\n);";
        List<String> statements = new ArrayList<>();
        statements.add(createTable);
        for (IndexDefinition index : indexes) {
            String indexName = physicalIndexName(model.modelCode(), index.indexCode());
            String columnList = index.fieldCodes().stream()
                    .map(code -> "\"" + code + "\"")
                    .collect(java.util.stream.Collectors.joining(", "));
            statements.add("CREATE " + (index.uniqueValue() ? "UNIQUE " : "")
                    + "INDEX \"" + indexName + "\" ON \"" + table + "\" (" + columnList + ");");
        }
        return List.copyOf(statements);
    }

    static String physicalIndexName(String modelCode, String indexCode) {
        if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")
                || indexCode == null || !indexCode.matches("[a-z][a-z0-9_]{0,47}")) {
            throw new IllegalArgumentException("索引编码不符合安全标识符规则");
        }
        return "duno_ix_" + sha256(modelCode + ":" + indexCode).substring(0, 24);
    }

    @Transactional
    public boolean archive(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
        long actor = actorId();
        String status = lockStatus(modelId);
        if ("ARCHIVED".equals(status)) return false;
        jdbc.update("""
                UPDATE duno_data_model
                   SET status = 'ARCHIVED', version = version + 1,
                       updated_by = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = ?
                """, actor, modelId);
        audit(actor, modelId, "DATA_MODEL_DRAFT_ARCHIVED");
        return true;
    }

    private ModelSummary findSummary(long id) {
        requireModelWithinCurrentScope(id);
        try {
            return jdbc.queryForObject("""
                    SELECT m.id, m.model_code, m.model_name, m.description, m.status,
                           m.version, COUNT(f.id) AS field_count, m.updated_at
                      FROM duno_data_model m
                      LEFT JOIN duno_data_model_field f ON f.model_id = m.id
                     WHERE m.id = ?
                     GROUP BY m.id
                    """, (rs, rowNum) -> new ModelSummary(
                    rs.getLong("id"), rs.getString("model_code"), rs.getString("model_name"),
                    rs.getString("description"), rs.getString("status"), rs.getInt("version"),
                    rs.getInt("field_count"), rs.getTimestamp("updated_at").toInstant()), id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
    }

    private void requireModelWithinCurrentScope(long modelId) {
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
        Long creatorId;
        try {
            creatorId = jdbc.queryForObject(
                    "SELECT created_by FROM duno_data_model WHERE id = ?", Long.class, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
        if (creatorId == null) {
            if (dataScopes.currentUserScope().all()) return;
            throw new IdentityAccessDeniedException("数据模型缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private void requireFreshMigrationPreflight(long recordId, String planDigest) {
        Boolean valid = jdbc.query("""
                SELECT p.plan_sha256, p.preflight_sha256,
                       p.preflight_snapshot::text AS preflight_snapshot,
                       p.review_ready, p.recorded_at, p.expires_at,
                       r.plan_sha256 AS current_plan_sha256
                  FROM duno_data_model_migration_preflight p
                  JOIN duno_data_model_migration_record r
                    ON r.id = p.migration_record_id AND r.model_id = p.model_id
                 WHERE p.migration_record_id = ?
                 ORDER BY p.recorded_at DESC, p.id DESC
                 LIMIT 1
                """, rs -> {
            if (!rs.next()) return false;
            java.sql.Timestamp recordedAt = rs.getTimestamp("recorded_at");
            java.sql.Timestamp expiresAt = rs.getTimestamp("expires_at");
            Instant now = Instant.now();
            return planDigest.equals(rs.getString("plan_sha256"))
                    && planDigest.equals(rs.getString("current_plan_sha256"))
                    && rs.getBoolean("review_ready")
                    && recordedAt != null && !recordedAt.toInstant().isAfter(now)
                    && expiresAt != null && expiresAt.toInstant().isAfter(now)
                    && verifyMigrationPreflightSnapshot(rs.getString("preflight_snapshot"),
                            rs.getString("preflight_sha256"), planDigest);
        }, recordId);
        if (!Boolean.TRUE.equals(valid)) {
            throw new IllegalStateException("缺少当前迁移计划的有效预检证据，请重新执行预检");
        }
    }

    private void requireMigrationRecordWithinCurrentScope(long recordId) {
        if (recordId < 1) throw new IllegalArgumentException("迁移记录ID必须大于0");
        Long modelId;
        try {
            modelId = jdbc.queryForObject(
                    "SELECT model_id FROM duno_data_model_migration_record WHERE id = ?", Long.class, recordId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("迁移记录不存在");
        }
        requireModelWithinCurrentScope(modelId);
    }

    private void requireMigrationTaskWithinCurrentScope(long taskId) {
        if (taskId < 1) throw new IllegalArgumentException("迁移任务ID必须大于0");
        Long modelId;
        try {
            modelId = jdbc.queryForObject(
                    "SELECT model_id FROM duno_data_model_migration_task WHERE id = ?", Long.class, taskId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("迁移任务不存在");
        }
        requireModelWithinCurrentScope(modelId);
    }

    private String lockStatus(long id) {
        requireModelWithinCurrentScope(id);
        try {
            return jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                    String.class, id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
    }

    private void replaceFields(long modelId, List<FieldDefinition> fields) {
        jdbc.update("DELETE FROM duno_data_model_field WHERE model_id = ?", modelId);
        for (int index = 0; index < fields.size(); index++) {
            FieldDefinition field = fields.get(index);
            jdbc.update("""
                    INSERT INTO duno_data_model_field
                        (model_id, field_code, field_name, field_type, required, unique_value, length_limit, sort_order, sensitive)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, modelId, field.fieldCode(), field.fieldName(), field.fieldType(),
                    field.required(), field.uniqueValue(), field.lengthLimit(),
                    field.sortOrder() < 0 ? index : field.sortOrder(), field.sensitive());
        }
    }

    private void replaceIndexes(long modelId, List<IndexDefinition> indexes) {
        jdbc.update("DELETE FROM duno_data_model_index WHERE model_id = ?", modelId);
        for (int index = 0; index < indexes.size(); index++) {
            IndexDefinition definition = indexes.get(index);
            try {
                String fieldCodes = JSON.writeValueAsString(definition.fieldCodes());
                jdbc.update("""
                        INSERT INTO duno_data_model_index
                            (model_id, index_code, field_codes, unique_value, sort_order)
                        VALUES (?, ?, ?::jsonb, ?, ?)
                        """, modelId, definition.indexCode(), fieldCodes,
                        definition.uniqueValue(), definition.sortOrder() < 0 ? index : definition.sortOrder());
            } catch (java.io.IOException serializationFailure) {
                throw new IllegalStateException("索引定义无法安全序列化", serializationFailure);
            }
        }
    }

    private void audit(long actor, long subject, String event) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('modelId', ?, 'operation', 'metadata'))
                """, event, actor, subject, subject);
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private static void validateModel(String code, String name, String description, List<FieldDefinition> fields) {
        if (code == null || !code.matches("[a-z][a-z0-9_]{1,62}")) {
            throw new IllegalArgumentException("模型编码必须以小写字母开头，且仅包含小写字母、数字和下划线（2到63位）");
        }
        validateModelName(name, description);
        validateFields(fields);
    }

    static void validateIndexes(List<FieldDefinition> fields, List<IndexDefinition> indexes) {
        if (fields == null || indexes == null || indexes.size() > 50) {
            throw new IllegalArgumentException("索引定义集合不能为空，且单个模型最多支持50个索引");
        }
        Set<String> fieldCodes = new HashSet<>();
        fields.forEach(field -> fieldCodes.add(field.fieldCode()));
        Set<String> indexCodes = new HashSet<>();
        for (IndexDefinition index : indexes) {
            if (index == null || index.indexCode() == null
                    || !index.indexCode().matches("[a-z][a-z0-9_]{0,47}")) {
                throw new IllegalArgumentException("索引编码必须以小写字母开头，且仅包含小写字母、数字和下划线");
            }
            if (!indexCodes.add(index.indexCode())) {
                throw new IllegalArgumentException("索引编码不能重复：" + index.indexCode());
            }
            if (index.fieldCodes() == null || index.fieldCodes().isEmpty() || index.fieldCodes().size() > 8) {
                throw new IllegalArgumentException("每个索引必须包含1到8个字段");
            }
            Set<String> indexedFields = new HashSet<>();
            for (String fieldCode : index.fieldCodes()) {
                if (fieldCode == null || !fieldCodes.contains(fieldCode)) {
                    throw new IllegalArgumentException("索引引用了不存在的模型字段：" + fieldCode);
                }
                if (!indexedFields.add(fieldCode)) {
                    throw new IllegalArgumentException("同一索引不能重复引用字段：" + fieldCode);
                }
            }
            if (index.sortOrder() < 0) throw new IllegalArgumentException("索引排序值不能小于0");
        }
    }

    private static void validateModelName(String name, String description) {
        validateText(name, 128, "模型名称");
        if (description != null && description.length() > 512) {
            throw new IllegalArgumentException("模型说明长度不能超过512");
        }
    }

    static void validateFields(List<FieldDefinition> fields) {
        if (fields == null || fields.size() > MAX_FIELDS) {
            throw new IllegalArgumentException("字段定义集合不能为空，且单个模型最多支持100个字段");
        }
        Set<String> codes = new HashSet<>();
        for (FieldDefinition field : fields) {
            if (field == null || field.fieldCode() == null
                    || !field.fieldCode().matches("[a-z][a-z0-9_]{0,62}")) {
                throw new IllegalArgumentException("字段编码必须以小写字母开头，且仅包含小写字母、数字和下划线");
            }
            if (RESERVED_FIELD_CODES.contains(field.fieldCode().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("字段编码 " + field.fieldCode() + " 为系统保留字段");
            }
            if (!codes.add(field.fieldCode())) throw new IllegalArgumentException("字段编码不能重复：" + field.fieldCode());
            validateText(field.fieldName(), 128, "字段名称");
            FieldType type;
            try {
                type = FieldType.valueOf(field.fieldType());
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("字段类型不受支持：" + field.fieldType());
            }
            if (field.lengthLimit() != null) {
                if (field.lengthLimit() < 1 || field.lengthLimit() > 4000
                        || (type != FieldType.STRING && type != FieldType.TEXT)) {
                    throw new IllegalArgumentException("长度限制仅适用于字符串或文本字段，范围为1到4000");
                }
            }
            if (field.sortOrder() < 0) throw new IllegalArgumentException("字段排序值不能小于0");
        }
    }

    private static void validateText(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || !value.equals(value.trim())) {
            throw new IllegalArgumentException(label + "不能为空、不能有首尾空格且长度不能超过" + max);
        }
    }

    private static String normalizeDescription(String value) {
        return value == null ? "" : value;
    }

    public enum FieldType { STRING, TEXT, INTEGER, DECIMAL, BOOLEAN, DATE, DATETIME }

    static List<String> migrationTaskInspectionBlockers(boolean integrityVerified,
                                                           boolean approvalValid,
                                                           boolean approvalIndependent,
                                                           boolean taskCreatorIndependent,
                                                           boolean draftCurrent,
                                                           String status,
                                                           boolean executionEnabled) {
        List<String> blockers = new ArrayList<>();
        if (!integrityVerified) blockers.add("迁移任务与原始计划快照摘要不一致");
        if (!approvalValid) blockers.add("迁移审批不存在、已失效或已过期");
        if (!approvalIndependent) blockers.add("审批人与迁移计划创建者必须是不同用户");
        if (!taskCreatorIndependent) blockers.add("迁移任务创建者必须同时区别于计划创建者和审批人");
        if (!draftCurrent) blockers.add("模型草稿或已发布版本已变化");
        if (!"PREPARED".equals(status)) blockers.add("任务当前状态不是 PREPARED");
        if (executionEnabled) blockers.add("检测到执行开关异常开启");
        blockers.add("平台尚未开放真实 DDL 执行");
        return List.copyOf(blockers);
    }

    static boolean isExistingMigrationTaskConsistent(boolean integrityVerified,
                                                      boolean approvalValid,
                                                      boolean taskCreatorIndependent,
                                                      boolean draftCurrent,
                                                      String status,
                                                      boolean executionEnabled) {
        return integrityVerified && approvalValid && taskCreatorIndependent && draftCurrent
                && ("PREPARED".equals(status) || "CANCELLED".equals(status))
                && !executionEnabled;
    }

    static boolean isReleaseContractBindingValid(int fromRelease, Integer boundRelease,
            String boundDigest, String boundTable, String currentDigest, String currentTable,
            String releaseSnapshot) {
        if (fromRelease == 0) {
            return boundRelease == null && boundDigest == null && boundTable == null
                    && currentDigest == null && currentTable == null && releaseSnapshot == null;
        }
        return fromRelease > 0 && boundRelease != null && boundRelease == fromRelease
                && boundDigest != null && boundDigest.matches("[0-9a-f]{64}")
                && boundDigest.equals(currentDigest)
                && boundTable != null && boundTable.matches("duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}")
                && boundTable.equals(currentTable)
                && verifyReleaseSnapshot(boundTable, boundDigest, releaseSnapshot);
    }

    static boolean isMigrationTaskCreatorIndependent(long taskCreator, long planAuthor, long approvalDecider) {
        return taskCreator != planAuthor && taskCreator != approvalDecider;
    }

    static List<String> migrationTaskInspectionBlockers(boolean integrityVerified,
                                                           boolean approvalValid,
                                                           boolean approvalIndependent,
                                                           boolean draftCurrent,
                                                           String status,
                                                           boolean executionEnabled) {
        return migrationTaskInspectionBlockers(integrityVerified, approvalValid, approvalIndependent,
                true, draftCurrent, status, executionEnabled);
    }

    static boolean isMigrationTaskEventPageValid(long afterId, int limit) {
        return afterId >= 0 && limit >= 1 && limit <= 200;
    }

    static boolean isMigrationPreflightHistoryPageValid(long afterId, int limit) {
        return afterId >= 0 && limit >= 1 && limit <= 200;
    }

    static boolean isMigrationTaskCancellationAllowed(String status, boolean executionEnabled) {
        return "PREPARED".equals(status) && !executionEnabled;
    }

    static boolean isMigrationApprovalIndependent(Long approvalDecider, long planAuthor) {
        return approvalDecider != null && approvalDecider.longValue() != planAuthor;
    }

    static boolean isMigrationTaskPreparationAllowed(boolean integrityVerified,
                                                         boolean approvalValid, boolean draftCurrent) {
        return integrityVerified && approvalValid && draftCurrent;
    }

    static boolean isMigrationApprovalUsable(String decision, String snapshot, String digest,
                                              Instant expiry, String modelStatus, int modelVersion,
                                              int targetDraftVersion, int publishedVersion,
                                              int fromRelease, Instant now) {
        return "APPROVED".equals(decision)
                && verifyMigrationPlanSnapshot(snapshot, digest)
                && "DRAFT".equals(modelStatus)
                && modelVersion == targetDraftVersion
                && publishedVersion == fromRelease
                && expiry != null && expiry.isAfter(now);
    }

    public record ModelSummary(long id, String modelCode, String modelName, String description,
                               String status, int version, int fieldCount, java.time.Instant updatedAt) { }
    public record ModelSchemaDrift(long modelId, String tableName, String status,
                                   boolean releaseIntegrityVerified,
                                   List<SchemaColumnDrift> differences,
                                   List<SchemaIndexDrift> indexDifferences, List<String> notes) { }
    public record SchemaIndexDrift(String indexCode, String physicalName, String status,
                                   List<String> expectedFieldCodes, List<String> actualFieldCodes,
                                   Boolean expectedUnique, Boolean actualUnique) { }
    record ActualIndex(String name, List<String> fieldCodes, boolean unique,
                       boolean valid, boolean ready, boolean live, boolean hasPredicate,
                       boolean hasExpression, boolean hasIncludeColumns) { }
    public record SchemaColumnDrift(String columnName, String status, String expectedType,
                                    String actualType, Boolean expectedNullable,
                                    Boolean actualNullable, Integer expectedLength,
                                    Integer actualLength, Boolean expectedUnique,
                                    Boolean actualUnique, Integer expectedPrecision,
                                    Integer actualPrecision, Integer expectedScale,
                                    Integer actualScale, Boolean expectedPrimaryKey,
                                    Boolean actualPrimaryKey) { }
    record ActualColumn(String name, String dataType, String udtName,
                        boolean nullable, Integer length, Integer precision,
                        Integer scale, boolean unique, boolean primaryKey) { }
    private record ExpectedColumn(String type, Integer length, boolean nullable,
                                  Integer precision, Integer scale, boolean unique,
                                  boolean primaryKey) { }
    private record ReleaseSnapshot(String tableName, String sqlSha256, String snapshot) { }
    public record OpenApiPreview(long modelId, String modelCode, int releaseNumber,
                                 String releaseSha256, String documentSha256, String document,
                                 List<String> notes) { }
    public record GeneratedSourceFile(String fileName, String language, String sha256, String content) { }
    public record CrudSourcePreview(long modelId, String modelCode, int releaseNumber,
                                    String releaseSha256, List<GeneratedSourceFile> files,
                                    List<String> notes) { }
    public record CrudContract(long modelId, String modelCode, String modelName, int releaseNumber,
                               String tableName, String releaseSha256, String basePath,
                               List<CrudOperationContract> operations, List<CrudFieldContract> fields,
                               List<CrudRelationContract> relations, List<String> notes) { }
    public record CrudOperationContract(String operation, String method, String path,
                                        String behavior, String requiredPermission) { }
    public record CrudFieldContract(String fieldCode, String fieldName, String sourceType,
                                    String jsonType, boolean requiredOnCreate, Integer maxLength,
                                    boolean unique, String format, boolean sensitive,
                                    String readPermission, String writePermission) { }
    public record CrudRelationContract(String relationCode, long targetModelId,
                                       String sourceFieldCode, String targetFieldCode,
                                       String onDelete, String onUpdate) { }
    public record ModelDetail(ModelSummary model, List<FieldDefinition> fields,
                              List<IndexDefinition> indexes) { }
    public record IndexDefinition(String indexCode, List<String> fieldCodes,
                                  boolean uniqueValue, int sortOrder) { }
    public record ModelSqlPreview(String tableName, String sql, List<String> notes) { }
    public record ModelRelease(int releaseNumber, int sourceModelVersion, String tableName,
                               String sqlSha256, String snapshot, java.time.Instant releasedAt,
                               boolean integrityVerified) { }
    public record FieldChange(String operation, String fieldCode, String previousType,
                              String nextType, String risk, String explanation) { }
    public record IndexChange(String operation, String indexCode,
                              List<String> previousFieldCodes, List<String> nextFieldCodes,
                              Boolean previousUnique, Boolean nextUnique,
                              String risk, String explanation) { }
    public record ModelRelationDefinition(String relationCode, long targetModelId,
                                          String sourceFieldCode, String targetFieldCode,
                                          String onDelete, String onUpdate, int sortOrder) { }
    public record RelationChange(String operation, String relationCode,
                                 ModelRelationDefinition previous, ModelRelationDefinition next,
                                 String risk, String explanation) { }
    public record ModelMigrationPlan(int fromRelease, int draftVersion, String tableName,
                                     List<FieldChange> changes, List<IndexChange> indexChanges,
                                     List<RelationChange> relationChanges,
                                     List<String> safeSqlSuggestions,
                                     boolean manualReviewRequired, List<String> notes) { }
    public record MigrationRecord(long id, long modelId, int fromRelease, int targetDraftVersion,
                                  String tableName, String planSha256, boolean integrityVerified, boolean created, String snapshot) { }
    public record MigrationApproval(long id, long migrationRecordId, long modelId, String planSha256,
                                    String decision, long decidedBy, Instant decidedAt, Instant expiresAt,
                                    String decisionNote, boolean valid) { }
    private record MigrationTaskCandidate(long recordId, long modelId, String planSha256,
                                          int targetDraftVersion, int fromRelease,
                                          long planAuthor, long approvalDecider,
                                          Integer releaseNumber, String releaseSha256, String releaseTableName) { }
    public record MigrationTaskInspection(long taskId, long migrationRecordId, long modelId,
                                           String planSha256, String status,
                                           boolean integrityVerified, boolean approvalValid, boolean approvalIndependent,
                                           boolean taskCreatorIndependent, boolean draftCurrent, boolean executionEnabled,
                                           boolean executionAvailable, Integer installReleaseNumber,
                                           String installReleaseSha256, String installTableName,
                                           String installManifestSha256, String installDatabaseName,
                                           String installSchemaName, boolean installManifestBound,
                                           boolean installManifestIntegrityVerified,
                                           Instant installManifestBoundAt, int installManifestStatementCount,
                                           Instant approvalExpiresAt, List<String> blockers) { }
    public record MigrationExecutionAttempt(long id, long taskId, String idempotencyKey,
                                             String requestedOperation, String outcome, String reason,
                                             long actorUserId, Instant recordedAt) { }
    public record MigrationTaskEvent(long id, long taskId, String eventType,
                                     String fromStatus, String toStatus, long actorUserId,
                                     String detail, Instant occurredAt) { }
    public record MigrationTask(long id, long migrationRecordId, long modelId, String planSha256,
                                String status, boolean executionEnabled, boolean created) { }
    public record MigrationPreflightEvidence(long id, long migrationRecordId, long modelId,
                                             String planSha256, String preflightSha256,
                                             boolean integrityVerified, boolean approvalValid,
                                             boolean draftCurrent, boolean reviewReady,
                                             boolean executionEnabled, List<String> blockers,
                                             Instant recordedAt, Instant expiresAt, String snapshot) { }
    public record MigrationPreflightHistoryItem(long id, long migrationRecordId, long modelId,
                                                String planSha256, String preflightSha256,
                                                boolean integrityVerified, boolean reviewReady,
                                                boolean latest, long recordedBy, Instant recordedAt,
                                                Instant expiresAt, boolean withinValidityWindow,
                                                List<String> blockers, String snapshot) { }
    public record PreflightEvidenceSnapshot(long recordId, long modelId, String planSha256,
                                            boolean integrityVerified, boolean approvalValid,
                                            boolean draftCurrent, boolean reviewReady,
                                            boolean executionEnabled, String recordedAt,
                                            String expiresAt, List<String> blockers) { }
    public record MigrationPreflight(long recordId, long modelId, String planSha256,
                                     boolean integrityVerified, boolean approvalValid,
                                     boolean draftCurrent, boolean reviewReady,
                                     boolean executionEnabled, List<String> blockers) { }
    public record FieldDefinition(String fieldCode, String fieldName, String fieldType,
                                  boolean required, boolean uniqueValue, Integer lengthLimit,
                                  int sortOrder, boolean sensitive) {
        public FieldDefinition(String fieldCode, String fieldName, String fieldType,
                               boolean required, boolean uniqueValue, Integer lengthLimit, int sortOrder) {
            this(fieldCode, fieldName, fieldType, required, uniqueValue, lengthLimit, sortOrder, false);
        }
    }
}
