package io.duno.server.developer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only business-record query service. Dynamic identifiers are derived only
 * from an integrity-verified immutable model release; all values remain bind parameters.
 */
@Service
public class ModelRecordQueryService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_PAGE = 1_000_000;
    private static final List<String> SYSTEM_COLUMNS = List.of(
            "id", "created_by", "updated_by", "version", "created_at", "updated_at");
    private static final Set<String> RESERVED_FIELDS = Set.of(
            "id", "created_at", "updated_at", "created_by", "updated_by",
            "deleted_at", "tenant_id", "version");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public ModelRecordQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                   UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public RecordPage list(long modelId, int page, int pageSize) {
        validatePage(modelId, page, pageSize);
        Map<String, Object> model;
        try {
            model = jdbc.queryForMap("""
                    SELECT model_code, status, published_version, created_by
                      FROM duno_data_model
                     WHERE id = ?
                    """, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }

        String modelCode = stringValue(model.get("model_code"));
        if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")) {
            throw new IllegalStateException("模型编码无效，已拒绝访问业务数据");
        }
        authorization.requireDataModelPermission(modelCode, PermissionCodes.DataModel.Action.READ);

        Object creatorValue = model.get("created_by");
        if (!(creatorValue instanceof Number creator) || creator.longValue() < 1) {
            throw new IdentityAccessDeniedException("数据模型缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creator.longValue());

        if ("ARCHIVED".equals(stringValue(model.get("status")))) {
            throw new IllegalStateException("模型当前状态不允许查询业务记录");
        }
        Object releaseValue = model.get("published_version");
        if (!(releaseValue instanceof Number releaseNumber) || releaseNumber.intValue() < 1) {
            throw new IllegalStateException("模型尚无已发布版本，无法查询业务记录");
        }

        ReleaseContract contract = loadLatestRelease(modelId, modelCode, releaseNumber.intValue());
        verifyPhysicalTable(contract);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", scope);

        String from = " FROM \"" + contract.tableName() + "\" record_row WHERE " + predicate.sql();
        List<Object> countParameters = new ArrayList<>(predicate.parameters());
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class, countParameters.toArray());
        if (total == null) total = 0L;

        long offset = Math.multiplyExact((long) page - 1L, pageSize);
        String select = buildSelectSql(contract.tableName(), contract.fields(), predicate.sql());
        List<Object> queryParameters = new ArrayList<>(predicate.parameters());
        queryParameters.add(pageSize);
        queryParameters.add(offset);
        List<Map<String, Object>> rawRows = jdbc.queryForList(select, queryParameters.toArray());
        List<Map<String, Object>> rows = rawRows.stream()
                .map(row -> Collections.unmodifiableMap(new LinkedHashMap<>(row)))
                .toList();
        return new RecordPage(modelId, contract.modelCode(), contract.releaseNumber(),
                contract.releaseSha256(), page, pageSize, total, rows);
    }

    private ReleaseContract loadLatestRelease(long modelId, String modelCode, int releaseNumber) {
        Map<String, Object> release;
        try {
            release = jdbc.queryForMap("""
                    SELECT table_name, sql_sha256, snapshot::text AS snapshot
                      FROM duno_data_model_release
                     WHERE model_id = ? AND release_number = ?
                    """, modelId, releaseNumber);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("模型发布版本记录不存在，已阻止业务数据查询");
        }
        String tableName = stringValue(release.get("table_name"));
        String digest = stringValue(release.get("sql_sha256"));
        String snapshot = stringValue(release.get("snapshot"));
        if (!verifyReleaseSnapshot(tableName, digest, snapshot)) {
            throw new IllegalStateException("模型发布快照完整性校验失败，已阻止业务数据查询");
        }
        try {
            var root = JSON.readTree(snapshot);
            if (!modelCode.equals(root.path("modelCode").asText(null))
                    || !tableName.equals(root.path("tableName").asText(null))
                    || !DataModelDraftService.physicalTableName(modelCode).equals(tableName)) {
                throw new IllegalStateException("发布快照与模型身份不一致，已阻止业务数据查询");
            }
            List<DataModelDraftService.FieldDefinition> fields = JSON.readValue(
                    root.path("fields").toString(),
                    new TypeReference<List<DataModelDraftService.FieldDefinition>>() { });
            validateFields(fields);
            return new ReleaseContract(modelCode, releaseNumber, tableName, digest, fields);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("模型发布字段快照无法读取，已阻止业务数据查询", invalidSnapshot);
        }
    }

    private void verifyPhysicalTable(ReleaseContract contract) {
        Integer tableCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = current_schema()
                   AND table_name = ? AND table_type = 'BASE TABLE'
                """, Integer.class, contract.tableName());
        if (tableCount == null || tableCount != 1) {
            throw new IllegalStateException("已发布业务表不存在，已阻止查询");
        }
        Set<String> actualColumns = new LinkedHashSet<>(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_schema = current_schema() AND table_name = ?
                """, String.class, contract.tableName()));
        Set<String> expectedColumns = new LinkedHashSet<>(SYSTEM_COLUMNS);
        contract.fields().forEach(field -> expectedColumns.add(field.fieldCode()));
        if (!actualColumns.containsAll(expectedColumns)) {
            throw new IllegalStateException("业务表缺少发布契约字段，已阻止查询");
        }
    }

    static String buildSelectSql(String tableName, List<DataModelDraftService.FieldDefinition> fields,
                                 String scopePredicate) {
        if (tableName == null || !tableName.matches("duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}")
                || fields == null || scopePredicate == null || scopePredicate.isBlank()) {
            throw new IllegalArgumentException("业务记录查询契约无效");
        }
        validateFields(fields);
        List<String> columns = new ArrayList<>();
        SYSTEM_COLUMNS.forEach(column -> columns.add("record_row.\"" + column + "\""));
        fields.stream().map(DataModelDraftService.FieldDefinition::fieldCode).sorted()
                .forEach(column -> columns.add("record_row.\"" + column + "\""));
        return "SELECT " + String.join(", ", columns)
                + " FROM \"" + tableName + "\" record_row WHERE " + scopePredicate
                + " ORDER BY record_row.\"id\" DESC LIMIT ? OFFSET ?";
    }

    static void validatePage(long modelId, int page, int pageSize) {
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
        if (page < 1 || page > MAX_PAGE) throw new IllegalArgumentException("页码超出允许范围");
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("每页数量必须在1到100之间");
        }
    }

    private static void validateFields(List<DataModelDraftService.FieldDefinition> fields) {
        if (fields == null || fields.size() > 100) {
            throw new IllegalStateException("发布字段数量无效，已阻止业务数据查询");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (DataModelDraftService.FieldDefinition field : fields) {
            if (field == null || field.fieldCode() == null
                    || !field.fieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || RESERVED_FIELDS.contains(field.fieldCode())
                    || !seen.add(field.fieldCode())
                    || field.fieldType() == null
                    || !Set.of("STRING", "TEXT", "INTEGER", "LONG", "DECIMAL",
                            "BOOLEAN", "DATE", "DATETIME").contains(field.fieldType())) {
                throw new IllegalStateException("发布字段定义无效，已阻止业务数据查询");
            }
        }
    }

    static boolean verifyReleaseSnapshot(String tableName, String expectedDigest, String snapshot) {
        if (tableName == null || !tableName.matches("duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}")
                || expectedDigest == null || !expectedDigest.matches("[0-9a-f]{64}") || snapshot == null) {
            return false;
        }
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
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }

    private record ReleaseContract(String modelCode, int releaseNumber, String tableName,
                                   String releaseSha256,
                                   List<DataModelDraftService.FieldDefinition> fields) { }

    public record RecordPage(long modelId, String modelCode, int releaseNumber, String releaseSha256,
                             int page, int pageSize, long total, List<Map<String, Object>> records) {
        public RecordPage {
            records = List.copyOf(records);
        }
    }
}
