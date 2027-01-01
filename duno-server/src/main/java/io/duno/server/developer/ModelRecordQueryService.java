package io.duno.server.developer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Business-record runtime operations. Identifiers come only from an integrity-verified
 * immutable release; values are validated and always bound as SQL parameters.
 */
@Service
public class ModelRecordQueryService {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_PAGE = 1_000_000;
    private static final int MAX_TEXT_LENGTH = 10_000;
    private static final List<String> SYSTEM_COLUMNS = List.of(
            "id", "created_by", "updated_by", "version", "created_at", "updated_at");
    private static final Set<String> RESERVED_FIELDS = Set.of(
            "id", "created_at", "updated_at", "created_by", "updated_by",
            "deleted_at", "tenant_id", "version");
    private static final Set<String> FIELD_TYPES = Set.of(
            "STRING", "TEXT", "INTEGER", "DECIMAL", "BOOLEAN", "DATE", "DATETIME");

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public ModelRecordQueryService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                   UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public RecordPage list(long modelId, int page, int pageSize) {
        return list(modelId, page, pageSize, "");
    }

    public RecordPage list(long modelId, int page, int pageSize, String query) {
        validatePage(modelId, page, pageSize);
        String search = query == null ? "" : query.trim();
        if (search.length() > 100) throw new IllegalArgumentException("记录搜索关键词不能超过 100 个字符");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.READ);
        ModelRecordDataScopeSql.SqlPredicate scopePredicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        FieldReadSelection fieldSelection = readableFields(context.contract());
        RecordSearchPredicate searchPredicate = recordSearchPredicate(fieldSelection.fields(), search);
        String active = activeRecordPredicate("record_row");
        String where = "(" + scopePredicate.sql() + ") AND " + active + " AND (" + searchPredicate.sql() + ")";
        String from = " FROM \"" + context.contract().tableName() + "\" record_row WHERE " + where;
        List<Object> countParameters = new ArrayList<>(scopePredicate.parameters());
        countParameters.add(modelId);
        countParameters.addAll(searchPredicate.parameters());
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class, countParameters.toArray());
        if (total == null) total = 0L;

        long offset = Math.multiplyExact((long) page - 1L, pageSize);
        String select = buildSelectSql(context.contract().tableName(), fieldSelection.fields(), where);
        List<Object> queryParameters = new ArrayList<>(scopePredicate.parameters());
        queryParameters.add(modelId);
        queryParameters.addAll(searchPredicate.parameters());
        queryParameters.add(pageSize);
        queryParameters.add(offset);
        List<Map<String, Object>> rows = immutableRows(jdbc.queryForList(select, queryParameters.toArray()));
        if (!rows.isEmpty()) {
            auditSensitiveFieldAccess(context, null, "LIST", sensitiveFieldCodes(fieldSelection.fields()),
                fieldSelection.redactedFields(), rows.size());
        }
        return new RecordPage(modelId, context.contract().modelCode(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), page, pageSize, total, rows,
                fieldSelection.redactedFields());
    }

    static RecordSearchPredicate recordSearchPredicate(
            List<DataModelDraftService.FieldDefinition> readableFields, String query) {
        if (query == null || query.isBlank()) return new RecordSearchPredicate("TRUE", List.of());
        String normalized = query.trim();
        if (normalized.length() > 100) throw new IllegalArgumentException("记录搜索关键词不能超过 100 个字符");
        List<String> searchable = readableFields.stream()
                .filter(field -> "STRING".equals(field.fieldType()) || "TEXT".equals(field.fieldType()))
                .map(DataModelDraftService.FieldDefinition::fieldCode)
                .filter(code -> code != null && code.matches("[a-z][a-z0-9_]{0,47}"))
                .toList();
        if (searchable.isEmpty()) return new RecordSearchPredicate("FALSE", List.of());
        String sql = searchable.stream()
                .map(code -> "LOWER(CAST(record_row.\"" + code + "\" AS TEXT)) LIKE ? ESCAPE '!'")
                .collect(java.util.stream.Collectors.joining(" OR ", "(", ")"));
        String escaped = normalized.toLowerCase(java.util.Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_");
        List<Object> parameters = searchable.stream().map(ignored -> "%" + escaped + "%")
                .map(value -> (Object) value).toList();
        return new RecordSearchPredicate(sql, parameters);
    }

    record RecordSearchPredicate(String sql, List<Object> parameters) {}

    static List<String> relationOptionsAuditedSensitiveFields(
            List<DataModelDraftService.FieldDefinition> searchableFields,
            List<DataModelDraftService.FieldDefinition> targetFields,
            String targetFieldCode) {
        Set<String> audited = new LinkedHashSet<>(sensitiveFieldCodes(searchableFields));
        targetFields.stream()
                .filter(field -> targetFieldCode != null && targetFieldCode.equals(field.fieldCode()))
                .filter(DataModelDraftService.FieldDefinition::sensitive)
                .map(DataModelDraftService.FieldDefinition::fieldCode)
                .forEach(audited::add);
        return audited.stream().sorted().toList();
    }

    static RelationOptionsSearchPredicate relationOptionsSearchPredicate(
            List<DataModelDraftService.FieldDefinition> readableTextFields,
            String fallbackColumn, String query) {
        if (fallbackColumn == null || !fallbackColumn.matches(
                "target_row\\.\\\"(?:id|[a-z][a-z0-9_]{0,47})\\\"")) {
            throw new IllegalArgumentException("关联搜索字段无效");
        }
        if (query == null || query.isBlank()) {
            return new RelationOptionsSearchPredicate("TRUE", List.of());
        }
        String normalized = query.trim().toLowerCase(java.util.Locale.ROOT);
        String escaped = normalized.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        String pattern = "%" + escaped + "%";
        Set<String> columns = new LinkedHashSet<>();
        readableTextFields.stream()
                .filter(field -> "STRING".equals(field.fieldType()) || "TEXT".equals(field.fieldType()))
                .map(DataModelDraftService.FieldDefinition::fieldCode)
                .filter(code -> code != null && code.matches("[a-z][a-z0-9_]{0,47}"))
                .map(code -> "target_row.\""+ code + "\"")
                .forEach(columns::add);
        // Search the relation key as well as readable labels, including numeric IDs.
        columns.add(fallbackColumn);
        List<String> predicates = columns.stream()
                .map(column -> "LOWER(CAST(" + column + " AS TEXT)) LIKE ? ESCAPE '!'")
                .toList();
        String sql = predicates.size() == 1 ? predicates.get(0)
                : predicates.stream().collect(java.util.stream.Collectors.joining(" OR ", "(", ")"));
        return new RelationOptionsSearchPredicate(
                sql, predicates.stream().map(ignored -> (Object) pattern).toList());
    }

    record RelationOptionsSearchPredicate(String sql, List<Object> parameters) {}

    @Transactional
    public DeletedRecordPage listDeleted(long modelId, int page, int pageSize) {
        validatePage(modelId, page, pageSize);
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        String from = " FROM \"" + context.contract().tableName() + "\" record_row"
                + " JOIN duno_data_model_record_state state_row"
                + " ON state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                + " AND state_row.state = 'DELETED' WHERE (" + predicate.sql() + ")";
        List<Object> countParameters = new ArrayList<>();
        countParameters.add(modelId);
        countParameters.addAll(predicate.parameters());
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from,
                Long.class, countParameters.toArray());
        if (total == null) total = 0L;
        long offset = Math.multiplyExact((long) page - 1L, pageSize);
        String sql = "SELECT record_row.\"id\" AS record_id, record_row.\"version\" AS record_version,"
                + " state_row.deleted_at, state_row.deleted_by, state_row.state_version"
                + from + " ORDER BY state_row.deleted_at DESC, record_row.\"id\" DESC LIMIT ? OFFSET ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(modelId);
        parameters.addAll(predicate.parameters());
        parameters.add(pageSize);
        parameters.add(offset);
        List<DeletedRecord> records = jdbc.query(sql, (rs, rowNum) -> new DeletedRecord(
                rs.getLong("record_id"), rs.getLong("record_version"),
                rs.getObject("deleted_at", OffsetDateTime.class),
                rs.getLong("deleted_by"), rs.getLong("state_version")), parameters.toArray());
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_DELETED_RECORDS_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'releaseNumber', ?,
                    'releaseSha256', ?, 'page', ?, 'pageSize', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(),
                modelId, context.contract().modelCode(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), page, pageSize, records.size());
        return new DeletedRecordPage(modelId, context.contract().modelCode(),
                context.contract().releaseNumber(), page, pageSize, total, records);
    }

    @Transactional
    public RetentionPolicyVersion proposeRetentionPolicy(long modelId, int minimumAgeDays, String reason) {
        if (minimumAgeDays < 30 || minimumAgeDays > 3650) {
            throw new IllegalArgumentException("minimumAgeDays 必须在30到3650之间");
        }
        if (reason == null || reason.isBlank() || reason.length() > 1000) {
            throw new IllegalArgumentException("策略变更原因不能为空且不能超过1000个字符");
        }
        ModelAdminContext context = lockModelAdminContext(modelId);
        Long version = jdbc.queryForObject("""
                SELECT COALESCE(MAX(version), 0) + 1
                  FROM duno_data_model_retention_policy_version
                 WHERE model_id = ?
                """, Long.class, modelId);
        RetentionPolicyVersion proposal = jdbc.queryForObject("""
                INSERT INTO duno_data_model_retention_policy_version
                    (model_id, version, minimum_age_days, proposed_by, reason)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, model_id, version, minimum_age_days, proposed_by, proposed_at, reason
                """, RETENTION_POLICY_MAPPER, modelId, version, minimumAgeDays,
                context.scope().actorId(), reason.trim());
        auditRetentionPolicy(context, proposal, "DATA_MODEL_RETENTION_POLICY_PROPOSED");
        return proposal;
    }

    @Transactional
    public RetentionPolicyDecision decideRetentionPolicy(long policyVersionId, String decision, String note) {
        if (policyVersionId < 1) throw new IllegalArgumentException("策略版本 ID 无效");
        if (!"APPROVED".equals(decision) && !"REJECTED".equals(decision)) {
            throw new IllegalArgumentException("审批决定无效");
        }
        if (note == null || note.length() > 1000) {
            throw new IllegalArgumentException("审批说明不能超过1000个字符");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        Map<String, Object> model;
        try {
            model = jdbc.queryForMap("""
                    SELECT model_code, created_by
                      FROM duno_data_model
                     WHERE id = (SELECT model_id FROM duno_data_model_retention_policy_version WHERE id = ?)
                     FOR UPDATE
                    """, policyVersionId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("保留策略版本不存在");
        }
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("""
                    SELECT id, model_id, version, proposed_by
                      FROM duno_data_model_retention_policy_version
                     WHERE id = ?
                     FOR UPDATE
                    """, policyVersionId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("保留策略版本不存在");
        }
        long modelId = ((Number) row.get("model_id")).longValue();
        long proposer = ((Number) row.get("proposed_by")).longValue();
        long creator = ((Number) model.get("created_by")).longValue();
        String modelCode = stringValue(model.get("model_code"));
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        dataScopes.requireUserWithinCurrentScope(creator);
        if (scope.actorId() == proposer) throw new IllegalStateException("策略提案人不能审批自己的策略");
        Boolean decided = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM duno_data_model_retention_policy_approval
                                WHERE policy_version_id = ?)
                """, Boolean.class, policyVersionId);
        if (Boolean.TRUE.equals(decided)) throw new IllegalStateException("该策略版本已经完成审批");
        RetentionPolicyDecision result = jdbc.queryForObject("""
                INSERT INTO duno_data_model_retention_policy_approval
                    (policy_version_id, decision, decided_by, decision_note)
                VALUES (?, ?, ?, ?)
                RETURNING id, policy_version_id, decision, decided_by, decided_at, decision_note
                """, RETENTION_POLICY_DECISION_MAPPER, policyVersionId, decision,
                scope.actorId(), note.trim());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('modelId', ?, 'modelCode', ?,
                    'policyVersionId', ?, 'policyVersion', ?, 'decision', ?))
                """, "DATA_MODEL_RETENTION_POLICY_" + decision, scope.actorId(), scope.actorId(),
                modelId, modelCode, policyVersionId, ((Number) row.get("version")).longValue(), decision);
        return result;
    }

    @Transactional
    public RetentionPolicyOverview retentionPolicy(long modelId) {
        ModelAdminContext context = readModelAdminContext(modelId);
        List<RetentionPolicyHistoryItem> history = jdbc.query("""
                SELECT p.id, p.model_id, p.version, p.minimum_age_days, p.proposed_by, p.proposed_at,
                       p.reason, a.id AS approval_id, a.decision, a.decided_by, a.decided_at, a.decision_note
                  FROM duno_data_model_retention_policy_version p
                  LEFT JOIN duno_data_model_retention_policy_approval a ON a.policy_version_id = p.id
                 WHERE p.model_id = ?
                 ORDER BY p.version DESC LIMIT 50
                """, ModelRecordQueryService::mapRetentionPolicyHistoryItem, modelId);
        RetentionPolicyHistoryItem effective = jdbc.query("""
                SELECT p.id, p.model_id, p.version, p.minimum_age_days, p.proposed_by, p.proposed_at,
                       p.reason, a.id AS approval_id, a.decision, a.decided_by, a.decided_at, a.decision_note
                  FROM duno_data_model_retention_policy_version p
                  JOIN duno_data_model_retention_policy_approval a ON a.policy_version_id = p.id
                 WHERE p.model_id = ? AND a.decision = 'APPROVED'
                 ORDER BY p.version DESC LIMIT 1
                """, rs -> rs.next() ? mapRetentionPolicyHistoryItem(rs, 0) : null, modelId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_RETENTION_POLICY_HISTORY_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(),
                modelId, context.modelCode(), history.size());
        return new RetentionPolicyOverview(modelId, effective, history);
    }

    @Transactional(readOnly = true)
    public int effectiveRetentionAgeDays(long modelId) {
        ModelAdminContext context = readModelAdminContext(modelId);
        Integer days = jdbc.query("""
                SELECT p.minimum_age_days
                  FROM duno_data_model_retention_policy_version p
                  JOIN duno_data_model_retention_policy_approval a
                    ON a.policy_version_id = p.id AND a.decision = 'APPROVED'
                 WHERE p.model_id = ?
                 ORDER BY p.version DESC LIMIT 1
                """, rs -> rs.next() ? rs.getInt(1) : null, modelId);
        if (days == null) throw new IllegalStateException("该模型尚无已批准的保留期限策略");
        return days;
    }

    private ModelAdminContext lockModelAdminContext(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        return loadModelAdminContext(modelId, true);
    }

    private ModelAdminContext readModelAdminContext(long modelId) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        return loadModelAdminContext(modelId, false);
    }

    private ModelAdminContext loadModelAdminContext(long modelId, boolean lock) {
        if (modelId < 1) throw new IllegalArgumentException("数据模型 ID 无效");
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("SELECT model_code, created_by FROM duno_data_model WHERE id = ?"
                    + (lock ? " FOR UPDATE" : ""), modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("数据模型不存在");
        }
        long creator = ((Number) row.get("created_by")).longValue();
        String modelCode = stringValue(row.get("model_code"));
        if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")) {
            throw new IllegalStateException("模型编码无效");
        }
        dataScopes.requireUserWithinCurrentScope(creator);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null) throw new IdentityAccessDeniedException("无法解析当前账户数据范围，已拒绝访问");
        return new ModelAdminContext(modelCode, scope);
    }

    private static RetentionPolicyHistoryItem mapRetentionPolicyHistoryItem(
            java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new RetentionPolicyHistoryItem(
                rs.getLong("id"), rs.getLong("model_id"), rs.getLong("version"),
                rs.getInt("minimum_age_days"), rs.getLong("proposed_by"),
                rs.getObject("proposed_at", OffsetDateTime.class), rs.getString("reason"),
                rs.getObject("approval_id", Long.class), rs.getString("decision"),
                rs.getObject("decided_by", Long.class), rs.getObject("decided_at", OffsetDateTime.class),
                rs.getString("decision_note"));
    }

    private void auditRetentionPolicy(ModelAdminContext context, RetentionPolicyVersion proposal, String event) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('modelId', ?, 'modelCode', ?,
                    'policyVersionId', ?, 'policyVersion', ?, 'minimumAgeDays', ?))
                """, event, context.scope().actorId(), context.scope().actorId(),
                proposal.modelId(), context.modelCode(), proposal.id(), proposal.version(),
                proposal.minimumAgeDays());
    }

    @Transactional
    public DeletedRetentionPreview previewDeletedRetention(long modelId, int minimumAgeDays, int page, int pageSize) {
        validatePage(modelId, page, pageSize);
        if (minimumAgeDays < 30 || minimumAgeDays > 3650) {
            throw new IllegalArgumentException("minimumAgeDays 必须在30到3650之间");
        }
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        String from = " FROM \"" + context.contract().tableName() + "\" record_row"
                + " JOIN duno_data_model_record_state state_row"
                + " ON state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                + " AND state_row.state = 'DELETED'"
                + " JOIN LATERAL (SELECT event.id, event.event_type, event.event_hash"
                + " FROM duno_security_event event"
                + " WHERE event.event_type IN ('DATA_MODEL_RECORD_SOFT_DELETED', 'DATA_MODEL_RECORD_RESTORED')"
                + " AND event.detail_json->>'modelId' = ?"
                + " AND event.detail_json->>'recordId' = record_row.\"id\"::text"
                + " ORDER BY event.id DESC LIMIT 1) latest_event ON TRUE"
                + " WHERE (" + predicate.sql() + ")"
                + " AND latest_event.event_type = 'DATA_MODEL_RECORD_SOFT_DELETED'"
                + " AND latest_event.event_hash IS NOT NULL"
                + " AND state_row.deleted_at <= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')";
        List<Object> countParameters = new ArrayList<>();
        countParameters.add(modelId);
        countParameters.add(String.valueOf(modelId));
        countParameters.addAll(predicate.parameters());
        countParameters.add(minimumAgeDays);
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from,
                Long.class, countParameters.toArray());
        if (total == null) total = 0L;
        long offset = Math.multiplyExact((long) page - 1L, pageSize);
        String sql = "SELECT record_row.\"id\" AS record_id, record_row.\"version\" AS record_version,"
                + " state_row.deleted_at, state_row.deleted_by, state_row.state_version,"
                + " latest_event.id AS audit_event_id, latest_event.event_hash"
                + from + " ORDER BY state_row.deleted_at ASC, record_row.\"id\" ASC LIMIT ? OFFSET ?";
        List<Object> parameters = new ArrayList<>(countParameters);
        parameters.add(pageSize);
        parameters.add(offset);
        List<DeletedRetentionCandidate> candidates = jdbc.query(sql, (rs, rowNum) ->
                new DeletedRetentionCandidate(rs.getLong("record_id"), rs.getLong("record_version"),
                        rs.getObject("deleted_at", OffsetDateTime.class), rs.getLong("deleted_by"),
                        rs.getLong("state_version"), rs.getLong("audit_event_id"),
                        rs.getString("event_hash").trim()), parameters.toArray());
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_DELETED_RETENTION_PREVIEWED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'releaseNumber', ?,
                    'releaseSha256', ?, 'minimumAgeDays', ?, 'page', ?, 'pageSize', ?,
                    'candidateCount', ?))
                """, context.scope().actorId(), context.scope().actorId(),
                modelId, context.contract().modelCode(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), minimumAgeDays, page, pageSize, candidates.size());
        return new DeletedRetentionPreview(modelId, context.contract().modelCode(),
                context.contract().releaseNumber(), minimumAgeDays, page, pageSize, total,
                true, "PREVIEW_ONLY_NO_DATA_DELETED", candidates);
    }

    @Transactional
    public DeletedRetentionPreview previewDeletedRetentionUsingPolicy(long modelId, int page, int pageSize) {
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        RetentionPolicyReference policy = jdbc.query("""
                SELECT p.id, p.version, p.minimum_age_days
                  FROM duno_data_model_retention_policy_version p
                  JOIN duno_data_model_retention_policy_approval a
                    ON a.policy_version_id = p.id AND a.decision = 'APPROVED'
                 WHERE p.model_id = ?
                 ORDER BY p.version DESC LIMIT 1
                """, rs -> rs.next() ? new RetentionPolicyReference(
                        rs.getLong("id"), rs.getLong("version"), rs.getInt("minimum_age_days")) : null, modelId);
        if (policy == null) throw new IllegalStateException("该模型尚无已批准的保留期限策略");
        DeletedRetentionPreview preview = previewDeletedRetention(modelId, policy.minimumAgeDays(), page, pageSize);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_RETENTION_POLICY_APPLIED_TO_PREVIEW', ?, ?, jsonb_build_object(
                    'modelId', ?, 'policyVersionId', ?, 'policyVersion', ?,
                    'minimumAgeDays', ?, 'candidateCount', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                policy.id(), policy.version(), policy.minimumAgeDays(), preview.candidates().size());
        return preview;
    }

    @Transactional
    public CleanupBatch createCleanupBatch(long modelId) {
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        lockModelRow(modelId);
        context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        if (!context.scope().all() && ((!context.scope().department() && !context.scope().departmentTree())
                || context.scope().departmentId() == null)) {
            throw new IdentityAccessDeniedException("仅 SELF 数据范围无法安全建立独立清理审批，请先配置部门或全部数据范围");
        }
        RetentionPolicyReference policy = latestApprovedRetentionPolicy(modelId);
        if (policy == null) throw new IllegalStateException("该模型尚无已批准的保留期限策略");
        List<DeletedRetentionCandidate> candidates = queryRetentionCandidates(context,
                policy.minimumAgeDays(), 5001);
        if (candidates.isEmpty()) throw new IllegalStateException("当前策略下没有符合条件的清理候选");
        if (candidates.size() > 5000) {
            throw new IllegalStateException("候选记录超过单批次5000条上限，请先缩小清理范围");
        }
        String snapshot;
        try {
            snapshot = JSON.writeValueAsString(candidates);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("无法序列化清理候选快照", impossible);
        }
        String digest = sha256(snapshot);
        Long batchId = jdbc.queryForObject("""
                INSERT INTO duno_data_model_cleanup_batch
                    (model_id, retention_policy_version_id, release_number, release_sha256,
                     minimum_age_days, candidate_snapshot, snapshot_sha256, candidate_count, requested_by,
                     requester_department_id, requester_scope_all, requester_scope_department,
                     requester_scope_department_tree)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, modelId, policy.id(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), policy.minimumAgeDays(), snapshot, digest,
                candidates.size(), context.scope().actorId(), context.scope().departmentId(),
                context.scope().all(), context.scope().department(), context.scope().departmentTree());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_BATCH_REQUESTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'cleanupBatchId', ?, 'policyVersionId', ?,
                    'releaseNumber', ?, 'releaseSha256', ?, 'candidateCount', ?, 'snapshotSha256', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                context.contract().modelCode(), batchId, policy.id(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), candidates.size(), digest);
        return new CleanupBatch(batchId, modelId, policy.id(), policy.version(),
                context.contract().releaseNumber(), context.contract().releaseSha256(),
                policy.minimumAgeDays(), digest, candidates.size(), context.scope().actorId(),
                OffsetDateTime.now(), null, null, null, candidates);
    }

    @Transactional
    public CleanupBatch cleanupBatch(long modelId, long cleanupBatchId) {
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("""
                    SELECT b.id, b.model_id, b.retention_policy_version_id, p.version AS policy_version,
                           b.release_number, b.release_sha256, b.minimum_age_days, b.snapshot_sha256,
                           b.candidate_count, b.requested_by, b.requested_at,
                           b.requester_department_id, b.requester_scope_all, b.requester_scope_department,
                           b.requester_scope_department_tree,
                           d.decision, d.decided_by, d.decided_at, b.candidate_snapshot::text AS candidate_snapshot
                      FROM duno_data_model_cleanup_batch b
                      JOIN duno_data_model_retention_policy_version p ON p.id = b.retention_policy_version_id
                      LEFT JOIN duno_data_model_cleanup_batch_decision d ON d.cleanup_batch_id = b.id
                     WHERE b.model_id = ? AND b.id = ?
                    """, modelId, cleanupBatchId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        requireSameCleanupScope(row, context.scope());
        String snapshot = stringValue(row.get("candidate_snapshot"));
        String digest = stringValue(row.get("snapshot_sha256")).trim();
        if (!digest.equals(sha256(canonicalCandidateSnapshot(snapshot)))) throw new IllegalStateException("清理候选快照摘要校验失败");
        List<DeletedRetentionCandidate> candidates;
        try {
            candidates = JSON.readValue(snapshot, new TypeReference<List<DeletedRetentionCandidate>>() { });
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("清理批次候选快照无法读取", invalid);
        }
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_BATCH_DETAIL_VIEWED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'candidateCount', ?, 'snapshotSha256', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId, cleanupBatchId,
                candidates.size(), digest);
        return new CleanupBatch(((Number) row.get("id")).longValue(), modelId,
                ((Number) row.get("retention_policy_version_id")).longValue(),
                ((Number) row.get("policy_version")).longValue(),
                ((Number) row.get("release_number")).intValue(),
                stringValue(row.get("release_sha256")).trim(),
                ((Number) row.get("minimum_age_days")).intValue(), digest,
                ((Number) row.get("candidate_count")).intValue(),
                ((Number) row.get("requested_by")).longValue(),
                (OffsetDateTime) row.get("requested_at"), stringValue(row.get("decision")),
                (Long) row.get("decided_by"), (OffsetDateTime) row.get("decided_at"), candidates);
    }

    @Transactional
    public CleanupPreflight preflightCleanupBatch(long modelId, long cleanupBatchId) {
        if (modelId < 1) throw new IllegalArgumentException("数据模型 ID 无效");
        if (cleanupBatchId < 1) throw new IllegalArgumentException("清理批次 ID 无效");
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        Long batchModelId = jdbc.query("""
                SELECT model_id FROM duno_data_model_cleanup_batch WHERE id = ?
                """, rs -> rs.next() ? rs.getLong(1) : null, cleanupBatchId);
        if (batchModelId == null || batchModelId.longValue() != modelId) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        lockModelRow(modelId);
        context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        Map<String, Object> batch;
        try {
            batch = jdbc.queryForMap("""
                    SELECT b.id, b.model_id, b.retention_policy_version_id, b.release_number,
                           b.release_sha256, b.minimum_age_days, b.snapshot_sha256,
                           b.candidate_count, b.candidate_snapshot::text AS candidate_snapshot,
                           b.requester_department_id, b.requester_scope_all, b.requester_scope_department,
                           b.requester_scope_department_tree, d.id AS approval_id, d.decision
                      FROM duno_data_model_cleanup_batch b
                      LEFT JOIN duno_data_model_cleanup_batch_decision d ON d.cleanup_batch_id = b.id
                     WHERE b.id = ? AND b.model_id = ?
                     FOR UPDATE OF b
                    """, cleanupBatchId, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        requireSameCleanupScope(batch, context.scope());
        long policyId = ((Number) batch.get("retention_policy_version_id")).longValue();
        long releaseNumber = ((Number) batch.get("release_number")).longValue();
        String releaseDigest = stringValue(batch.get("release_sha256")).trim();
        String approvedDigest = stringValue(batch.get("snapshot_sha256")).trim();
        String storedSnapshot = stringValue(batch.get("candidate_snapshot"));
        List<String> blockers = new ArrayList<>();
        String decision = stringValue(batch.get("decision"));
        if (!"APPROVED".equals(decision)) blockers.add("CLEANUP_BATCH_NOT_APPROVED");
        if (!context.contract().releaseSha256().equals(releaseDigest)
                || context.contract().releaseNumber() != releaseNumber) {
            blockers.add("MODEL_RELEASE_CHANGED");
        }
        RetentionPolicyReference latestPolicy = latestApprovedRetentionPolicy(modelId);
        if (latestPolicy == null || latestPolicy.id() != policyId) blockers.add("RETENTION_POLICY_CHANGED");
        String storedCanonicalDigest = sha256(canonicalCandidateSnapshot(storedSnapshot));
        if (!approvedDigest.equals(storedCanonicalDigest)) blockers.add("APPROVED_SNAPSHOT_INTEGRITY_FAILED");
        List<DeletedRetentionCandidate> current = queryRetentionCandidates(context,
                ((Number) batch.get("minimum_age_days")).intValue(), 5001);
        String currentSnapshot;
        try {
            currentSnapshot = JSON.writeValueAsString(current);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("无法重新计算清理候选快照", impossible);
        }
        String currentDigest = sha256(currentSnapshot);
        if (current.size() > 5000
                || current.size() != ((Number) batch.get("candidate_count")).intValue()
                || !approvedDigest.equals(currentDigest)) {
            blockers.add("CANDIDATE_SNAPSHOT_CHANGED");
        }
        String status = blockers.isEmpty() ? "READY_FOR_REVIEW" : "BLOCKED";
        String blockersJson;
        try {
            blockersJson = JSON.writeValueAsString(blockers);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("无法序列化清理预检阻断项", impossible);
        }
        Object approvalValue = batch.get("approval_id");
        Long approvalId = "APPROVED".equals(decision) && approvalValue instanceof Number number
                ? number.longValue() : null;
        Long preflightId = jdbc.queryForObject("""
                INSERT INTO duno_data_model_cleanup_preflight
                    (cleanup_batch_id, cleanup_batch_decision_id, model_id, retention_policy_version_id,
                     release_number, release_sha256, approved_snapshot_sha256, checked_snapshot_sha256,
                     checked_candidate_count, preflight_status, blockers_json, performed_by,
                     physical_deletion_enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, FALSE)
                RETURNING id
                """, Long.class, cleanupBatchId, approvalId, modelId, policyId, releaseNumber,
                releaseDigest, approvedDigest, currentDigest, current.size(), status, blockersJson,
                context.scope().actorId());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_PREFLIGHT_RECORDED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'preflightId', ?, 'status', ?,
                    'blockers', ?::jsonb, 'candidateCount', ?, 'approvedSnapshotSha256', ?,
                    'checkedSnapshotSha256', ?, 'physicalDeletionEnabled', FALSE))
                """, context.scope().actorId(), context.scope().actorId(), modelId, cleanupBatchId,
                preflightId, status, blockersJson, current.size(), approvedDigest, currentDigest);
        return new CleanupPreflight(preflightId, cleanupBatchId, modelId, approvalId, policyId,
                (int) releaseNumber, releaseDigest, approvedDigest, currentDigest, current.size(),
                status, blockers, context.scope().actorId(), OffsetDateTime.now(), false);
    }

    @Transactional
    public List<CleanupPreflight> cleanupPreflights(long modelId, long cleanupBatchId) {
        if (modelId < 1) throw new IllegalArgumentException("数据模型 ID 无效");
        if (cleanupBatchId < 1) throw new IllegalArgumentException("清理批次 ID 无效");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        Map<String, Object> batch;
        try {
            batch = jdbc.queryForMap("""
                    SELECT requester_department_id, requester_scope_all, requester_scope_department,
                           requester_scope_department_tree
                      FROM duno_data_model_cleanup_batch
                     WHERE id = ? AND model_id = ?
                    """, cleanupBatchId, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        requireSameCleanupScope(batch, context.scope());
        List<CleanupPreflight> history = jdbc.query("""
                SELECT id, cleanup_batch_id, model_id, cleanup_batch_decision_id,
                       retention_policy_version_id, release_number, release_sha256,
                       approved_snapshot_sha256, checked_snapshot_sha256, checked_candidate_count,
                       preflight_status, blockers_json::text AS blockers_json, performed_by, performed_at,
                       physical_deletion_enabled
                  FROM duno_data_model_cleanup_preflight
                 WHERE model_id = ? AND cleanup_batch_id = ?
                 ORDER BY performed_at DESC, id DESC LIMIT 20
                """, (rs, rowNum) -> {
            List<String> blockers;
            try {
                blockers = JSON.readValue(rs.getString("blockers_json"), new TypeReference<List<String>>() { });
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("清理预检阻断项无法读取", invalid);
            }
            return new CleanupPreflight(rs.getLong("id"), rs.getLong("cleanup_batch_id"),
                    rs.getLong("model_id"), rs.getObject("cleanup_batch_decision_id", Long.class),
                    rs.getLong("retention_policy_version_id"), rs.getInt("release_number"),
                    rs.getString("release_sha256").trim(), rs.getString("approved_snapshot_sha256").trim(),
                    rs.getString("checked_snapshot_sha256").trim(), rs.getInt("checked_candidate_count"),
                    rs.getString("preflight_status"), blockers, rs.getLong("performed_by"),
                    rs.getObject("performed_at", OffsetDateTime.class),
                    rs.getBoolean("physical_deletion_enabled"));
        }, modelId, cleanupBatchId);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_PREFLIGHT_HISTORY_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                cleanupBatchId, history.size());
        return List.copyOf(history);
    }

    public static final class CleanupBatchStaleException extends IllegalStateException {
        public CleanupBatchStaleException(String message) { super(message); }
    }

    @Transactional(noRollbackFor = CleanupBatchStaleException.class)
    public CleanupBatchDecision decideCleanupBatch(long cleanupBatchId, String decision, String note) {
        if (cleanupBatchId < 1) throw new IllegalArgumentException("清理批次 ID 无效");
        if (!"APPROVED".equals(decision) && !"REJECTED".equals(decision)) {
            throw new IllegalArgumentException("清理批次审批决定无效");
        }
        if (note == null || note.length() > 1000) throw new IllegalArgumentException("审批说明不能超过1000个字符");
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        Long modelId = jdbc.query("""
                SELECT model_id FROM duno_data_model_cleanup_batch WHERE id = ?
                """, rs -> rs.next() ? rs.getLong(1) : null, cleanupBatchId);
        if (modelId == null) throw new IllegalArgumentException("清理批次不存在");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        lockModelRow(modelId);
        context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        Map<String, Object> batch;
        try {
            batch = jdbc.queryForMap("""
                    SELECT b.id, b.model_id, b.retention_policy_version_id, b.release_number,
                           b.release_sha256, b.minimum_age_days, b.candidate_snapshot::text AS candidate_snapshot,
                           b.snapshot_sha256, b.candidate_count, b.requested_by,
                           b.requester_department_id, b.requester_scope_all, b.requester_scope_department,
                           b.requester_scope_department_tree
                      FROM duno_data_model_cleanup_batch b
                     WHERE b.id = ? AND b.model_id = ?
                     FOR UPDATE
                    """, cleanupBatchId, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        requireSameCleanupScope(batch, context.scope());
        long proposer = ((Number) batch.get("requested_by")).longValue();
        if (context.scope().actorId() == proposer) throw new IllegalStateException("清理批次申请人不能审批自己的批次");
        Boolean decided = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM duno_data_model_cleanup_batch_decision
                                WHERE cleanup_batch_id = ?)
                """, Boolean.class, cleanupBatchId);
        if (Boolean.TRUE.equals(decided)) throw new IllegalStateException("该清理批次已经完成审批");
        if ("APPROVED".equals(decision)) {
            long policyId = ((Number) batch.get("retention_policy_version_id")).longValue();
            RetentionPolicyReference latestPolicy = latestApprovedRetentionPolicy(modelId);
            if (latestPolicy == null || latestPolicy.id() != policyId
                    || ((Number) batch.get("release_number")).intValue() != context.contract().releaseNumber()
                    || !context.contract().releaseSha256().equals(stringValue(batch.get("release_sha256")).trim())) {
                auditCleanupBatchStale(context, cleanupBatchId, "POLICY_OR_RELEASE_CHANGED");
                throw new CleanupBatchStaleException("清理批次绑定的策略或模型发布版本已变化，必须重新生成候选快照");
            }
            List<DeletedRetentionCandidate> current = queryRetentionCandidates(context,
                    ((Number) batch.get("minimum_age_days")).intValue(), 5001);
            String currentSnapshot;
            try {
                currentSnapshot = JSON.writeValueAsString(current);
            } catch (java.io.IOException impossible) {
                throw new IllegalStateException("无法重新计算清理候选快照", impossible);
            }
            String storedSnapshot = stringValue(batch.get("candidate_snapshot"));
            String storedDigest = stringValue(batch.get("snapshot_sha256")).trim();
            if (current.size() > 5000 || current.size() != ((Number) batch.get("candidate_count")).intValue()
                    || !storedDigest.equals(sha256(canonicalCandidateSnapshot(storedSnapshot)))
                    || !storedDigest.equals(sha256(currentSnapshot))) {
                auditCleanupBatchStale(context, cleanupBatchId, "CANDIDATE_SNAPSHOT_CHANGED");
                throw new CleanupBatchStaleException("清理候选已发生变化，审批被阻止；请重新生成候选快照");
            }
        }
        CleanupBatchDecision result = jdbc.queryForObject("""
                INSERT INTO duno_data_model_cleanup_batch_decision
                    (cleanup_batch_id, decision, decided_by, decision_note)
                VALUES (?, ?, ?, ?)
                RETURNING id, cleanup_batch_id, decision, decided_by, decided_at, decision_note
                """, CLEANUP_BATCH_DECISION_MAPPER, cleanupBatchId, decision,
                context.scope().actorId(), note.trim());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object('modelId', ?, 'cleanupBatchId', ?,
                    'decision', ?, 'candidateCount', ?, 'snapshotSha256', ?))
                """, "DATA_MODEL_CLEANUP_BATCH_" + decision, context.scope().actorId(),
                context.scope().actorId(), modelId, cleanupBatchId,
                decision, ((Number) batch.get("candidate_count")).intValue(),
                stringValue(batch.get("snapshot_sha256")));
        return result;
    }

    @Transactional
    public CleanupExecutionAuthorization authorizeCleanupExecution(long modelId, long cleanupBatchId, String note) {
        validateModelId(modelId);
        if (cleanupBatchId < 1) throw new IllegalArgumentException("清理批次 ID 无效");
        if (note == null || note.isBlank() || note.length() > 1000) {
            throw new IllegalArgumentException("授权说明不能为空且不能超过1000个字符");
        }
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        lockModelRow(modelId);
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        Map<String, Object> batch;
        try {
            batch = jdbc.queryForMap("""
                    SELECT b.id, b.model_id, b.retention_policy_version_id, b.release_number,
                           b.release_sha256, b.minimum_age_days, b.snapshot_sha256,
                           b.candidate_count, b.candidate_snapshot::text AS candidate_snapshot,
                           b.requested_by, b.requester_department_id, b.requester_scope_all,
                           b.requester_scope_department, b.requester_scope_department_tree,
                           d.id AS decision_id, d.decision, d.decided_by
                      FROM duno_data_model_cleanup_batch b
                      LEFT JOIN duno_data_model_cleanup_batch_decision d ON d.cleanup_batch_id = b.id
                     WHERE b.id = ? AND b.model_id = ?
                     FOR UPDATE OF b
                    """, cleanupBatchId, modelId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("清理批次不存在");
        }
        requireSameCleanupScope(batch, context.scope());
        if (!"APPROVED".equals(stringValue(batch.get("decision")))) {
            throw new IllegalStateException("只有已批准的清理批次才能申请独立执行授权");
        }
        long policyId = ((Number) batch.get("retention_policy_version_id")).longValue();
        long releaseNumber = ((Number) batch.get("release_number")).longValue();
        String releaseDigest = stringValue(batch.get("release_sha256")).trim();
        String snapshotDigest = stringValue(batch.get("snapshot_sha256")).trim();
        int candidateCount = ((Number) batch.get("candidate_count")).intValue();
        if (releaseNumber != context.contract().releaseNumber()
                || !releaseDigest.equals(context.contract().releaseSha256())) {
            throw new CleanupBatchStaleException("模型发布版本已变化，拒绝创建执行授权");
        }
        RetentionPolicyReference latestPolicy = latestApprovedRetentionPolicy(modelId);
        if (latestPolicy == null || latestPolicy.id() != policyId) {
            throw new CleanupBatchStaleException("保留期限策略已变化，拒绝创建执行授权");
        }
        String storedSnapshot = stringValue(batch.get("candidate_snapshot"));
        if (!snapshotDigest.equals(sha256(canonicalCandidateSnapshot(storedSnapshot)))) {
            throw new CleanupBatchStaleException("已批准候选快照完整性校验失败，拒绝创建执行授权");
        }

        Map<String, Object> preflight;
        try {
            preflight = jdbc.queryForMap("""
                    SELECT id, cleanup_batch_decision_id, preflight_status,
                           approved_snapshot_sha256, checked_snapshot_sha256,
                           checked_candidate_count, performed_by, physical_deletion_enabled
                      FROM duno_data_model_cleanup_preflight
                     WHERE cleanup_batch_id = ?
                     ORDER BY performed_at DESC, id DESC LIMIT 1
                    """, cleanupBatchId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalStateException("清理批次尚无二阶段复核证据");
        }
        long decisionId = ((Number) batch.get("decision_id")).longValue();
        if (!"READY_FOR_REVIEW".equals(stringValue(preflight.get("preflight_status")))
                || ((Number) preflight.get("cleanup_batch_decision_id")).longValue() != decisionId
                || !snapshotDigest.equals(stringValue(preflight.get("approved_snapshot_sha256")).trim())
                || !snapshotDigest.equals(stringValue(preflight.get("checked_snapshot_sha256")).trim())
                || ((Number) preflight.get("checked_candidate_count")).intValue() != candidateCount
                || !Boolean.FALSE.equals(preflight.get("physical_deletion_enabled"))) {
            throw new IllegalStateException("最新清理复核未通过或已不再匹配已批准批次");
        }

        long actorId = context.scope().actorId();
        if (actorId == ((Number) batch.get("requested_by")).longValue()
                || actorId == ((Number) batch.get("decided_by")).longValue()
                || actorId == ((Number) preflight.get("performed_by")).longValue()) {
            throw new IdentityAccessDeniedException("执行授权人必须区别于批次申请人、批次审批人和最新复核执行人");
        }

        List<DeletedRetentionCandidate> current = queryRetentionCandidates(
                context, ((Number) batch.get("minimum_age_days")).intValue(), 5001);
        String currentSnapshot;
        try {
            currentSnapshot = JSON.writeValueAsString(current);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("无法重新计算清理候选快照", impossible);
        }
        if (current.size() > 5000 || current.size() != candidateCount
                || !snapshotDigest.equals(sha256(currentSnapshot))) {
            throw new CleanupBatchStaleException("当前清理候选已变化，拒绝创建执行授权；请重新生成批次并复核");
        }

        CleanupExecutionAuthorization result = jdbc.queryForObject("""
                INSERT INTO duno_data_model_cleanup_execution_authorization
                    (cleanup_batch_id, cleanup_preflight_id, cleanup_batch_decision_id, model_id,
                     retention_policy_version_id, release_number, release_sha256, snapshot_sha256,
                     candidate_count, authorized_by, authorization_note, physical_deletion_enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                RETURNING id, cleanup_batch_id, cleanup_preflight_id, cleanup_batch_decision_id,
                          model_id, retention_policy_version_id, release_number, release_sha256,
                          snapshot_sha256, candidate_count, authorized_by, authorized_at,
                          authorization_note, physical_deletion_enabled
                """, (rs, rowNum) -> new CleanupExecutionAuthorization(
                rs.getLong("id"), rs.getLong("cleanup_batch_id"), rs.getLong("cleanup_preflight_id"),
                rs.getLong("cleanup_batch_decision_id"), rs.getLong("model_id"),
                rs.getLong("retention_policy_version_id"), rs.getInt("release_number"),
                rs.getString("release_sha256").trim(), rs.getString("snapshot_sha256").trim(),
                rs.getInt("candidate_count"), rs.getLong("authorized_by"),
                rs.getObject("authorized_at", OffsetDateTime.class), rs.getString("authorization_note"),
                rs.getBoolean("physical_deletion_enabled")),
                cleanupBatchId, ((Number) preflight.get("id")).longValue(), decisionId, modelId,
                policyId, releaseNumber, releaseDigest, snapshotDigest, candidateCount,
                context.scope().actorId(), note.trim());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_EXECUTION_AUTHORIZED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'executionAuthorizationId', ?,
                    'preflightId', ?, 'candidateCount', ?, 'snapshotSha256', ?,
                    'physicalDeletionEnabled', FALSE))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                cleanupBatchId, result.id(), result.cleanupPreflightId(), candidateCount, snapshotDigest);
        return result;
    }

    @Transactional
    public List<CleanupExecutionAuthorizationSummary> cleanupExecutionAuthorizations(long modelId) {
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        List<CleanupExecutionAuthorizationSummary> authorizations = jdbc.query("""
                SELECT a.id, a.cleanup_batch_id, a.cleanup_preflight_id, a.cleanup_batch_decision_id,
                       a.candidate_count, a.authorized_by, a.authorized_at, a.authorization_note,
                       a.physical_deletion_enabled, t.id AS cleanup_task_id,
                       b.requester_department_id, b.requester_scope_all,
                       b.requester_scope_department, b.requester_scope_department_tree
                  FROM duno_data_model_cleanup_execution_authorization a
                  JOIN duno_data_model_cleanup_batch b ON b.id = a.cleanup_batch_id
                  LEFT JOIN duno_data_model_cleanup_task t ON t.execution_authorization_id = a.id
                 WHERE a.model_id = ?
                   AND ((b.requester_scope_all = TRUE AND ? = TRUE)
                     OR (b.requester_scope_all = FALSE AND ? = FALSE
                         AND b.requester_department_id IS NOT DISTINCT FROM ?
                         AND b.requester_scope_department = ?
                         AND b.requester_scope_department_tree = ?))
                 ORDER BY a.authorized_at DESC, a.id DESC LIMIT 50
                """, (rs, rowNum) -> new CleanupExecutionAuthorizationSummary(
                rs.getLong("id"), rs.getLong("cleanup_batch_id"), rs.getLong("cleanup_preflight_id"),
                rs.getLong("cleanup_batch_decision_id"), rs.getInt("candidate_count"),
                rs.getLong("authorized_by"), rs.getObject("authorized_at", OffsetDateTime.class),
                rs.getString("authorization_note"), rs.getBoolean("physical_deletion_enabled"),
                rs.getObject("cleanup_task_id", Long.class)),
                modelId, context.scope().all(), context.scope().all(), context.scope().departmentId(),
                context.scope().department(), context.scope().departmentTree());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_AUTHORIZATIONS_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                context.contract().modelCode(), authorizations.size());
        return List.copyOf(authorizations);
    }

    @Transactional
    public List<CleanupBatch> cleanupBatches(long modelId) {
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        List<CleanupBatch> batches = jdbc.query("""
                SELECT b.id, b.model_id, b.retention_policy_version_id, p.version AS policy_version,
                       b.release_number, b.release_sha256, b.minimum_age_days, b.snapshot_sha256,
                       b.candidate_count, b.requested_by, b.requested_at,
                       b.requester_department_id, b.requester_scope_all, b.requester_scope_department,
                       b.requester_scope_department_tree,
                       d.decision, d.decided_by, d.decided_at
                  FROM duno_data_model_cleanup_batch b
                  JOIN duno_data_model_retention_policy_version p ON p.id = b.retention_policy_version_id
                  LEFT JOIN duno_data_model_cleanup_batch_decision d ON d.cleanup_batch_id = b.id
                 WHERE b.model_id = ?
                   AND ((b.requester_scope_all = TRUE AND ? = TRUE)
                     OR (b.requester_scope_all = FALSE AND ? = FALSE
                         AND b.requester_department_id IS NOT DISTINCT FROM ?
                         AND b.requester_scope_department = ?
                         AND b.requester_scope_department_tree = ?))
                 ORDER BY b.requested_at DESC, b.id DESC LIMIT 50
                """, (rs, rowNum) -> {
            return new CleanupBatch(rs.getLong("id"), rs.getLong("model_id"),
                    rs.getLong("retention_policy_version_id"), rs.getLong("policy_version"),
                    rs.getInt("release_number"), rs.getString("release_sha256").trim(),
                    rs.getInt("minimum_age_days"), rs.getString("snapshot_sha256").trim(),
                    rs.getInt("candidate_count"), rs.getLong("requested_by"),
                    rs.getObject("requested_at", OffsetDateTime.class), rs.getString("decision"),
                    rs.getObject("decided_by", Long.class), rs.getObject("decided_at", OffsetDateTime.class),
                    List.of());
        }, modelId, context.scope().all(), context.scope().all(), context.scope().departmentId(),
                context.scope().department(), context.scope().departmentTree());
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_BATCHES_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(), modelId,
                context.contract().modelCode(), batches.size());
        return List.copyOf(batches);
    }

    private void lockModelRow(long modelId) {
        validateModelId(modelId);
        Integer found = jdbc.query("""
                SELECT 1 FROM duno_data_model WHERE id = ? FOR UPDATE
                """, rs -> rs.next() ? rs.getInt(1) : null, modelId);
        if (found == null) throw new IllegalArgumentException("数据模型不存在");
    }

    private RetentionPolicyReference latestApprovedRetentionPolicy(long modelId) {
        return jdbc.query("""
                SELECT p.id, p.version, p.minimum_age_days
                  FROM duno_data_model_retention_policy_version p
                  JOIN duno_data_model_retention_policy_approval a
                    ON a.policy_version_id = p.id AND a.decision = 'APPROVED'
                 WHERE p.model_id = ?
                 ORDER BY p.version DESC LIMIT 1
                """, rs -> rs.next() ? new RetentionPolicyReference(
                rs.getLong("id"), rs.getLong("version"), rs.getInt("minimum_age_days")) : null, modelId);
    }

    static void requireSameCleanupScope(
            Map<String, Object> batch, UserDataScopeService.UserScope scope) {
        boolean all = Boolean.TRUE.equals(batch.get("requester_scope_all"));
        if (all) {
            if (!scope.all()) throw new IdentityAccessDeniedException("当前账户数据范围与清理批次不一致");
            return;
        }
        Object department = batch.get("requester_department_id");
        Long departmentId = department instanceof Number number ? number.longValue() : null;
        boolean departmentScope = Boolean.TRUE.equals(batch.get("requester_scope_department"));
        boolean treeScope = Boolean.TRUE.equals(batch.get("requester_scope_department_tree"));
        if (scope.all() || !java.util.Objects.equals(departmentId, scope.departmentId())
                || departmentScope != scope.department() || treeScope != scope.departmentTree()) {
            throw new IdentityAccessDeniedException("当前账户数据范围与清理批次不一致");
        }
    }

    private String canonicalCandidateSnapshot(String snapshot) {
        try {
            List<DeletedRetentionCandidate> candidates = JSON.readValue(snapshot,
                    new TypeReference<List<DeletedRetentionCandidate>>() { });
            return JSON.writeValueAsString(candidates);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("清理候选快照无法读取或规范化", invalid);
        }
    }

    private List<DeletedRetentionCandidate> queryRetentionCandidates(
            ModelContext context, int minimumAgeDays, int limit) {
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        String from = " FROM \"" + context.contract().tableName() + "\" record_row"
                + " JOIN duno_data_model_record_state state_row"
                + " ON state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                + " AND state_row.state = 'DELETED'"
                + " JOIN LATERAL (SELECT event.id, event.event_type, event.event_hash"
                + " FROM duno_security_event event"
                + " WHERE event.event_type IN ('DATA_MODEL_RECORD_SOFT_DELETED', 'DATA_MODEL_RECORD_RESTORED')"
                + " AND event.detail_json->>'modelId' = ?"
                + " AND event.detail_json->>'recordId' = record_row.\"id\"::text"
                + " ORDER BY event.id DESC LIMIT 1) latest_event ON TRUE"
                + " WHERE (" + predicate.sql() + ")"
                + " AND latest_event.event_type = 'DATA_MODEL_RECORD_SOFT_DELETED'"
                + " AND latest_event.event_hash IS NOT NULL"
                + " AND state_row.deleted_at <= CURRENT_TIMESTAMP - (? * INTERVAL '1 day')";
        List<Object> parameters = new ArrayList<>();
        parameters.add(context.modelId());
        parameters.add(String.valueOf(context.modelId()));
        parameters.addAll(predicate.parameters());
        parameters.add(minimumAgeDays);
        List<Object> all = new ArrayList<>(parameters);
        all.add(limit);
        return jdbc.query("SELECT record_row.\"id\" AS record_id, record_row.\"version\" AS record_version,"
                + " state_row.deleted_at, state_row.deleted_by, state_row.state_version,"
                + " latest_event.id AS audit_event_id, latest_event.event_hash"
                + from + " ORDER BY state_row.deleted_at ASC, record_row.\"id\" ASC LIMIT ?",
                (rs, rowNum) -> new DeletedRetentionCandidate(rs.getLong("record_id"),
                        rs.getLong("record_version"), rs.getObject("deleted_at", OffsetDateTime.class),
                        rs.getLong("deleted_by"), rs.getLong("state_version"),
                        rs.getLong("audit_event_id"), rs.getString("event_hash").trim()),
                all.toArray());
    }

    private void auditCleanupBatchStale(ModelContext context, long batchId, String reason) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_CLEANUP_BATCH_APPROVAL_BLOCKED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'cleanupBatchId', ?, 'reason', ?))
                """, context.scope().actorId(), context.scope().actorId(),
                context.modelId(), batchId, reason);
    }

    @Transactional
    public RecordLifecycleHistoryPage lifecycleHistory(long modelId, long recordId, int page, int pageSize) {
        validateRecordIds(modelId, recordId);
        validatePage(modelId, page, pageSize);
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        List<Object> recordParameters = new ArrayList<>();
        recordParameters.add(recordId);
        recordParameters.addAll(predicate.parameters());
        try {
            jdbc.queryForObject("SELECT record_row.id FROM " + context.contract().tableName()
                    + " record_row WHERE record_row.id = ? AND (" + predicate.sql() + ")",
                    Long.class, recordParameters.toArray());
        } catch (EmptyResultDataAccessException missingOrOutOfScope) {
            throw new ModelRecordNotFoundException();
        }

        String filter = " FROM duno_security_event"
                + " WHERE event_type IN ('DATA_MODEL_RECORD_SOFT_DELETED', 'DATA_MODEL_RECORD_RESTORED')"
                + " AND detail_json->>'modelId' = ? AND detail_json->>'recordId' = ?";
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + filter, Long.class,
                String.valueOf(modelId), String.valueOf(recordId));
        if (total == null) total = 0L;
        long offset = Math.multiplyExact((long) page - 1L, pageSize);
        List<LifecycleHistoryEvent> events = jdbc.query("""
                SELECT id, event_type, actor_user_id, occurred_at,
                       (detail_json->>'recordVersion')::BIGINT AS record_version,
                       chain_position, event_hash
                  FROM duno_security_event
                 WHERE event_type IN ('DATA_MODEL_RECORD_SOFT_DELETED', 'DATA_MODEL_RECORD_RESTORED')
                   AND detail_json->>'modelId' = ? AND detail_json->>'recordId' = ?
                 ORDER BY id DESC
                 LIMIT ? OFFSET ?
                """, (rs, rowNum) -> new LifecycleHistoryEvent(
                rs.getLong("id"), rs.getString("event_type"),
                rs.getObject("actor_user_id", Long.class),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getLong("record_version"), rs.getLong("chain_position"),
                rs.getString("event_hash").trim()),
                String.valueOf(modelId), String.valueOf(recordId), pageSize, offset);
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('DATA_MODEL_RECORD_LIFECYCLE_HISTORY_LISTED', ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'releaseNumber', ?,
                    'releaseSha256', ?, 'recordId', ?, 'page', ?, 'pageSize', ?, 'resultCount', ?))
                """, context.scope().actorId(), context.scope().actorId(),
                modelId, context.contract().modelCode(), context.contract().releaseNumber(),
                context.contract().releaseSha256(), recordId, page, pageSize, events.size());
        return new RecordLifecycleHistoryPage(modelId, recordId, page, pageSize, total, events);
    }

    @Transactional
    public Map<String, Object> get(long modelId, long recordId) {
        validateRecordIds(modelId, recordId);
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.READ);
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", context.scope());
        FieldReadSelection fieldSelection = readableFields(context.contract());
        String sql = "SELECT " + selectedColumns(fieldSelection.fields())
                + " FROM \"" + context.contract().tableName() + "\" record_row"
                + " WHERE record_row.\"id\" = ? AND (" + predicate.sql() + ") AND "
                + activeRecordPredicate("record_row");
        List<Object> parameters = new ArrayList<>();
        parameters.add(recordId);
        parameters.addAll(predicate.parameters());
        parameters.add(modelId);
        List<Map<String, Object>> rows = jdbc.queryForList(sql, parameters.toArray());
        if (rows.isEmpty()) throw new ModelRecordNotFoundException();
        auditSensitiveFieldAccess(context, recordId, "READ", sensitiveFieldCodes(fieldSelection.fields()),
                fieldSelection.redactedFields(), 1);
        return immutableRows(rows).get(0);
    }

    @Transactional(readOnly = true)
    public RelationOptions relationOptions(long modelId, String relationCode, String query, int page, int pageSize) {
        validateModelId(modelId);
        if (relationCode == null || !relationCode.matches("[a-z][a-z0-9_]{0,47}")) {
            throw new IllegalArgumentException("关联编码无效");
        }
        String search = query == null ? "" : query.trim();
        if (search.length() > 100) throw new IllegalArgumentException("关联搜索关键词不能超过 100 个字符");
        if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("关联选项页码无效");
        if (pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("关联选项分页大小必须为 1 至 100");
        ModelContext source = resolveContext(modelId, PermissionCodes.DataModel.Action.READ);
        DataModelRelationService.RelationDefinition relation = source.contract().relations().stream()
                .filter(item -> relationCode.equals(item.relationCode()))
                .findFirst().orElseThrow(ModelRecordNotFoundException::new);
        DataModelDraftService.FieldDefinition sourceField = source.contract().fields().stream()
                .filter(field -> relation.sourceFieldCode().equals(field.fieldCode()))
                .findFirst().orElseThrow(() -> new IllegalStateException("关联源字段已不在发布契约中"));
        if (sourceField.sensitive()) {
            authorization.requireCurrentUserPermission(PermissionCodes.DataModel.fieldReadPermissionCode(
                    source.contract().modelCode(), sourceField.fieldCode()));
        }
        ModelContext target = resolveContext(relation.targetModelId(), PermissionCodes.DataModel.Action.READ);
        validateRelationFieldCompatibility(sourceField, target.contract().fields(), relation.targetFieldCode());
        requireRelationTargetFieldReadPermission(target.contract(), relation.targetFieldCode());

        FieldReadSelection selection = readableFields(target.contract());
        DataModelDraftService.FieldDefinition labelField = selection.fields().stream()
                .filter(field -> "STRING".equals(field.fieldType()) || "TEXT".equals(field.fieldType()))
                .findFirst().orElse(null);
        String valueColumn = relation.targetFieldCode().equals("id")
                ? "target_row.\"id\"" : "target_row.\"" + relation.targetFieldCode() + "\"";
        String labelColumn = labelField == null ? valueColumn
                : "target_row.\"" + labelField.fieldCode() + "\"";
        List<DataModelDraftService.FieldDefinition> searchableFields = selection.fields().stream()
                .filter(field -> "STRING".equals(field.fieldType()) || "TEXT".equals(field.fieldType()))
                .toList();
        RelationOptionsSearchPredicate searchPredicate =
                relationOptionsSearchPredicate(searchableFields, valueColumn, search);
        ModelRecordDataScopeSql.SqlPredicate targetScope =
                ModelRecordDataScopeSql.forAlias("target_row", target.scope());
        String fromWhere = " FROM \"" + target.contract().tableName() + "\" target_row"
                + " WHERE (" + targetScope.sql() + ") AND " + activeRecordPredicate("target_row")
                + " AND (" + searchPredicate.sql() + ")";
        List<Object> countParameters = new ArrayList<>(targetScope.parameters());
        countParameters.add(target.modelId());
        countParameters.addAll(searchPredicate.parameters());
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + fromWhere, Long.class, countParameters.toArray());
        String sql = "SELECT " + valueColumn + " AS option_value, " + labelColumn
                + " AS option_label" + fromWhere
                + " ORDER BY target_row.\"id\" DESC LIMIT ? OFFSET ?";
        List<Object> parameters = new ArrayList<>(countParameters);
        parameters.add(pageSize);
        parameters.add((long) (page - 1) * pageSize);
        List<RelationOption> options = jdbc.query(sql, (rs, rowNum) -> {
            Object value = rs.getObject("option_value");
            Object label = rs.getObject("option_label");
            return new RelationOption(value, label == null ? String.valueOf(value) : String.valueOf(label));
        }, parameters.toArray());
        List<String> searchedSensitiveFields = relationOptionsAuditedSensitiveFields(
                searchableFields, target.contract().fields(), relation.targetFieldCode());
        if (!searchedSensitiveFields.isEmpty()) {
            auditSensitiveFieldAccess(target, null, "RELATION_OPTIONS",
                    searchedSensitiveFields.stream().distinct().sorted().toList(),
                    List.of(), options.size());
        }
        return new RelationOptions(relationCode, relation.targetModelId(), relation.targetFieldCode(),
                labelField == null ? null : labelField.fieldCode(), page, pageSize, total == null ? 0 : total, options);
    }

    @Transactional(readOnly = true)
    public RelationRecord getRelation(long modelId, long recordId, String relationCode) {
        validateRecordIds(modelId, recordId);
        if (relationCode == null || !relationCode.matches("[a-z][a-z0-9_]{0,47}")) {
            throw new IllegalArgumentException("关联编码无效");
        }
        ModelContext source = resolveContext(modelId, PermissionCodes.DataModel.Action.READ);
        DataModelRelationService.RelationDefinition relation = source.contract().relations().stream()
                .filter(item -> relationCode.equals(item.relationCode()))
                .findFirst().orElseThrow(ModelRecordNotFoundException::new);
        DataModelDraftService.FieldDefinition sourceField = source.contract().fields().stream()
                .filter(field -> relation.sourceFieldCode().equals(field.fieldCode()))
                .findFirst().orElseThrow(() -> new IllegalStateException(
                        "关联源字段不在当前发布版本中，已阻止读取"));
        if (sourceField.sensitive()) {
            authorization.requireCurrentUserPermission(PermissionCodes.DataModel.fieldReadPermissionCode(
                    source.contract().modelCode(), sourceField.fieldCode()));
        }

        ModelRecordDataScopeSql.SqlPredicate sourceScope =
                ModelRecordDataScopeSql.forAlias("source_row", source.scope());
        String sourceSql = "SELECT source_row.\"" + sourceField.fieldCode() + "\" FROM \""
                + source.contract().tableName() + "\" source_row"
                + " WHERE source_row.\"id\" = ? AND (" + sourceScope.sql() + ") AND "
                + activeRecordPredicate("source_row");
        List<Object> sourceParameters = new ArrayList<>();
        sourceParameters.add(recordId);
        sourceParameters.addAll(sourceScope.parameters());
        sourceParameters.add(modelId);
        List<Object> sourceValues = jdbc.query(sourceSql,
                (rs, rowNum) -> rs.getObject(1), sourceParameters.toArray());
        if (sourceValues.isEmpty()) throw new ModelRecordNotFoundException();
        Object targetValue = sourceValues.get(0);
        if (sourceField.sensitive()) {
            auditSensitiveFieldAccess(source, recordId, "RELATION_SOURCE",
                    List.of(sourceField.fieldCode()), List.of(), 1);
        }
        ModelContext target = resolveContext(relation.targetModelId(), PermissionCodes.DataModel.Action.READ);
        validateRelationFieldCompatibility(sourceField, target.contract().fields(), relation.targetFieldCode());
        requireRelationTargetFieldReadPermission(target.contract(), relation.targetFieldCode());
        FieldReadSelection targetFieldSelection = readableFields(target.contract());
        if (targetValue == null) {
            auditSensitiveFieldAccess(target, null, "RELATION_TARGET",
                    List.of(), targetFieldSelection.redactedFields(), 0);
            return new RelationRecord(relationCode, relation.targetModelId(), null,
                    targetFieldSelection.redactedFields());
        }
        ModelRecordDataScopeSql.SqlPredicate targetScope =
                ModelRecordDataScopeSql.forAlias("target_row", target.scope());
        String targetSql = "SELECT " + selectedColumns(targetFieldSelection.fields())
                + " FROM \"" + target.contract().tableName() + "\" target_row"
                + " WHERE target_row.\"" + relation.targetFieldCode() + "\" = ? AND "
                + "(" + targetScope.sql() + ") AND " + activeRecordPredicate("target_row") + " LIMIT 1";
        List<Object> targetParameters = new ArrayList<>();
        targetParameters.add(targetValue);
        targetParameters.addAll(targetScope.parameters());
        targetParameters.add(target.modelId());
        List<Map<String, Object>> targetRows = jdbc.queryForList(targetSql, targetParameters.toArray());
        if (targetRows.isEmpty()) throw new ModelRecordRelationTargetNotFoundException();
        auditSensitiveFieldAccess(target, null, "RELATION_TARGET",
                sensitiveFieldCodes(targetFieldSelection.fields()), targetFieldSelection.redactedFields(),
                targetRows.size());
        return new RelationRecord(relationCode, relation.targetModelId(), immutableRows(targetRows).get(0),
                targetFieldSelection.redactedFields());
    }

    private void requireRelationTargetFieldReadPermission(ReleaseContract targetContract, String targetFieldCode) {
        if ("id".equals(targetFieldCode)) return;
        DataModelDraftService.FieldDefinition targetField = targetContract.fields().stream()
                .filter(field -> targetFieldCode.equals(field.fieldCode()))
                .findFirst().orElseThrow(() -> new IllegalStateException(
                        "关联目标字段已不在目标模型最新发布版本中，已阻止访问"));
        if (targetField.sensitive()) {
            authorization.requireCurrentUserPermission(PermissionCodes.DataModel.fieldReadPermissionCode(
                    targetContract.modelCode(), targetField.fieldCode()));
        }
    }

    static void validateRelationFieldCompatibility(
            DataModelDraftService.FieldDefinition sourceField,
            List<DataModelDraftService.FieldDefinition> targetFields, String targetFieldCode) {
        if ("id".equals(targetFieldCode)) {
            if (!"INTEGER".equals(sourceField.fieldType())) {
                throw new IllegalStateException("关联源字段与目标 ID 类型不兼容，已阻止读取");
            }
            return;
        }
        DataModelDraftService.FieldDefinition targetField = targetFields.stream()
                .filter(field -> targetFieldCode.equals(field.fieldCode()))
                .findFirst().orElseThrow(() -> new IllegalStateException(
                        "关联目标字段已不在目标模型最新发布版本中，已阻止读取"));
        if (!targetField.uniqueValue()
                || !sourceField.fieldType().equals(targetField.fieldType())
                || !java.util.Objects.equals(sourceField.lengthLimit(), targetField.lengthLimit())) {
            throw new IllegalStateException("关联源/目标字段发布契约不兼容，已阻止读取");
        }
    }

    @Transactional
    public CreatedRecord create(long modelId, Map<String, Object> values) {
        validateModelId(modelId);
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.CREATE);
        requireSensitiveFieldWritePermissions(context.contract(), values);
        Map<String, Object> normalized = normalizeValues(context.contract().fields(), values, true);
        validateRelationTargets(context.contract(), normalized);
        long actorId = context.scope().actorId();
        List<String> columns = new ArrayList<>();
        List<String> placeholders = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        normalized.forEach((field, value) -> {
            columns.add("\"" + field + "\"");
            placeholders.add("?");
            parameters.add(value);
        });
        columns.add("\"created_by\"");
        columns.add("\"updated_by\"");
        columns.add("\"version\"");
        placeholders.add("?");
        placeholders.add("?");
        placeholders.add("1");
        parameters.add(actorId);
        parameters.add(actorId);
        String sql = "INSERT INTO \"" + context.contract().tableName() + "\" ("
                + String.join(", ", columns) + ") VALUES ("
                + String.join(", ", placeholders) + ") RETURNING \"id\"";
        Long recordId;
        try {
            recordId = jdbc.queryForObject(sql, Long.class, parameters.toArray());
        } catch (DuplicateKeyException duplicate) {
            throw new ModelRecordUniqueConflictException();
        }
        if (recordId == null || recordId < 1) throw new IllegalStateException("业务记录创建未返回有效ID");
        auditRecordMutation(actorId, modelId, recordId, "DATA_MODEL_RECORD_CREATED", 1L);
        return new CreatedRecord(recordId, 1L);
    }

    @Transactional
    public UpdatedRecord update(long modelId, long recordId, long expectedVersion,
                                Map<String, Object> values) {
        validateRecordIds(modelId, recordId);
        if (expectedVersion < 1) throw new IllegalArgumentException("记录版本必须大于0");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.UPDATE);
        requireSensitiveFieldWritePermissions(context.contract(), values);
        Map<String, Object> normalized = normalizeValues(context.contract().fields(), values, false);
        validateRelationTargets(context.contract(), normalized);
        UserDataScopeService.UserScope scope = context.scope();
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", scope);
        List<String> assignments = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();
        normalized.forEach((field, value) -> {
            assignments.add("\"" + field + "\" = ?");
            parameters.add(value);
        });
        assignments.add("\"updated_by\" = ?");
        parameters.add(scope.actorId());
        assignments.add("\"updated_at\" = CURRENT_TIMESTAMP");
        assignments.add("\"version\" = \"version\" + 1");
        parameters.add(recordId);
        parameters.add(expectedVersion);
        parameters.addAll(predicate.parameters());
        parameters.add(modelId);
        String sql = "UPDATE \"" + context.contract().tableName() + "\" record_row SET "
                + String.join(", ", assignments)
                + " WHERE record_row.\"id\" = ? AND record_row.\"version\" = ? AND "
                + "(" + predicate.sql() + ") AND " + activeRecordPredicate("record_row")
                + " RETURNING record_row.\"version\"";
        List<Long> versions;
        try {
            versions = jdbc.query(sql, (rs, rowNum) -> rs.getLong(1), parameters.toArray());
        } catch (DuplicateKeyException duplicate) {
            throw new ModelRecordUniqueConflictException();
        }
        if (versions.isEmpty()) {
            // Do not disclose records outside the actor's row scope.
            String visibleSql = "SELECT record_row.\"version\" FROM \"" + context.contract().tableName()
                    + "\" record_row WHERE record_row.\"id\" = ? AND (" + predicate.sql() + ") AND "
                    + activeRecordPredicate("record_row");
            List<Object> visibleParameters = new ArrayList<>();
            visibleParameters.add(recordId);
            visibleParameters.addAll(predicate.parameters());
            visibleParameters.add(modelId);
            List<Long> current = jdbc.query(visibleSql,
                    (rs, rowNum) -> rs.getLong(1), visibleParameters.toArray());
            if (current.isEmpty()) throw new ModelRecordNotFoundException();
            throw new ModelRecordVersionConflictException();
        }
        long newVersion = versions.get(0);
        auditRecordMutation(scope.actorId(), modelId, recordId,
                "DATA_MODEL_RECORD_UPDATED", newVersion);
        return new UpdatedRecord(recordId, newVersion);
    }

    @Transactional
    public RecordLifecycleResult softDelete(long modelId, long recordId, long expectedVersion) {
        validateRecordIds(modelId, recordId);
        if (expectedVersion < 1) throw new IllegalArgumentException("记录版本必须大于0");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        UserDataScopeService.UserScope scope = context.scope();
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", scope);
        List<Object> parameters = new ArrayList<>();
        parameters.add(scope.actorId());
        parameters.add(recordId);
        parameters.add(expectedVersion);
        parameters.addAll(predicate.parameters());
        parameters.add(modelId);
        String sql = "UPDATE \"" + context.contract().tableName() + "\" record_row"
                + " SET \"updated_by\" = ?, \"updated_at\" = CURRENT_TIMESTAMP,"
                + " \"version\" = \"version\" + 1"
                + " WHERE record_row.\"id\" = ? AND record_row.\"version\" = ? AND ("
                + predicate.sql() + ") AND " + activeRecordPredicate("record_row")
                + " RETURNING record_row.\"version\"";
        List<Long> versions = jdbc.query(sql, (rs, rowNum) -> rs.getLong(1), parameters.toArray());
        if (versions.isEmpty()) {
            List<Object> visibleParameters = new ArrayList<>();
            visibleParameters.add(recordId);
            visibleParameters.addAll(predicate.parameters());
            visibleParameters.add(modelId);
            List<Long> visible = jdbc.query(
                    "SELECT record_row.\"version\" FROM \"" + context.contract().tableName()
                            + "\" record_row WHERE record_row.\"id\" = ? AND (" + predicate.sql()
                            + ") AND " + activeRecordPredicate("record_row"),
                    (rs, rowNum) -> rs.getLong(1), visibleParameters.toArray());
            if (visible.isEmpty()) throw new ModelRecordNotFoundException();
            throw new ModelRecordVersionConflictException();
        }

        long newVersion = versions.get(0);
        jdbc.update("""
                INSERT INTO duno_data_model_record_state
                    (model_id, record_id, state, deleted_at, deleted_by, state_version)
                VALUES (?, ?, 'DELETED', CURRENT_TIMESTAMP, ?, 1)
                ON CONFLICT (model_id, record_id) DO UPDATE
                   SET state = 'DELETED', deleted_at = CURRENT_TIMESTAMP, deleted_by = EXCLUDED.deleted_by,
                       restored_at = NULL, restored_by = NULL,
                       state_version = duno_data_model_record_state.state_version + 1
                 WHERE duno_data_model_record_state.state = 'RESTORED'
                """, modelId, recordId, scope.actorId());
        auditRecordMutation(scope.actorId(), modelId, recordId,
                "DATA_MODEL_RECORD_SOFT_DELETED", newVersion);
        return new RecordLifecycleResult(recordId, newVersion, "DELETED");
    }

    @Transactional
    public RecordLifecycleResult restore(long modelId, long recordId, long expectedVersion) {
        validateRecordIds(modelId, recordId);
        if (expectedVersion < 1) throw new IllegalArgumentException("记录版本必须大于0");
        ModelContext context = resolveContext(modelId, PermissionCodes.DataModel.Action.DELETE);
        UserDataScopeService.UserScope scope = context.scope();
        ModelRecordDataScopeSql.SqlPredicate predicate =
                ModelRecordDataScopeSql.forAlias("record_row", scope);

        // Lock order is always physical record first, then lifecycle state. This matches
        // softDelete() and avoids a record/state lock inversion under concurrent requests.
        List<Object> parameters = new ArrayList<>();
        parameters.add(scope.actorId());
        parameters.add(recordId);
        parameters.add(expectedVersion);
        parameters.addAll(predicate.parameters());
        parameters.add(modelId);
        List<String> relationPredicates = new ArrayList<>();
        for (int index = 0; index < context.contract().relations().size(); index++) {
            DataModelRelationService.RelationDefinition relation =
                    context.contract().relations().get(index);
            ModelContext target = relation.targetModelId() == modelId ? context
                    : resolveContext(relation.targetModelId(), PermissionCodes.DataModel.Action.READ);
            DataModelDraftService.FieldDefinition sourceField = context.contract().fields().stream()
                    .filter(field -> relation.sourceFieldCode().equals(field.fieldCode()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("关联源字段不在发布契约中"));
            validateRelationFieldCompatibility(
                    sourceField, target.contract().fields(), relation.targetFieldCode());
            String targetAlias = "relation_target_" + index;
            ModelRecordDataScopeSql.SqlPredicate targetScope =
                    ModelRecordDataScopeSql.forAlias(targetAlias, target.scope());
            relationPredicates.add(restoreRelationTargetPredicate(
                    target.contract().tableName(), relation.sourceFieldCode(),
                    relation.targetFieldCode(), targetAlias, targetScope.sql(),
                    activeRecordPredicate(targetAlias), relation.targetModelId() == modelId));
            parameters.addAll(targetScope.parameters());
            parameters.add(relation.targetModelId());
        }
        String relationGuard = relationPredicates.isEmpty() ? ""
                : " AND " + String.join(" AND ", relationPredicates);
        String sql = "UPDATE \"" + context.contract().tableName() + "\" record_row"
                + " SET \"updated_by\" = ?, \"updated_at\" = CURRENT_TIMESTAMP,"
                + " \"version\" = \"version\" + 1"
                + " WHERE record_row.\"id\" = ? AND record_row.\"version\" = ? AND ("
                + predicate.sql() + ") AND EXISTS (SELECT 1 FROM duno_data_model_record_state state_row"
                + " WHERE state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                + " AND state_row.state = 'DELETED')" + relationGuard
                + " RETURNING record_row.\"version\"";
        List<Long> versions = jdbc.query(sql, (rs, rowNum) -> rs.getLong(1), parameters.toArray());
        if (versions.isEmpty()) {
            List<Object> visibleParameters = new ArrayList<>();
            visibleParameters.add(modelId);
            visibleParameters.add(recordId);
            visibleParameters.add(recordId);
            visibleParameters.addAll(predicate.parameters());
            List<Map<String, Object>> visible = jdbc.queryForList(
                    "SELECT record_row.\"version\", EXISTS (SELECT 1 FROM duno_data_model_record_state state_row"
                            + " WHERE state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                            + " AND state_row.state = 'DELETED') AS deleted FROM \""
                            + context.contract().tableName() + "\" record_row WHERE record_row.\"id\" = ? AND ("
                            + predicate.sql() + ")", visibleParameters.toArray());
            if (visible.isEmpty() || !Boolean.TRUE.equals(visible.get(0).get("deleted"))) {
                throw new ModelRecordNotFoundException();
            }
            Object currentVersion = visible.get(0).get("version");
            if (!relationPredicates.isEmpty() && currentVersion instanceof Number version
                    && version.longValue() == expectedVersion) {
                throw new IllegalStateException("关联目标不存在、不可见或已删除，无法恢复记录");
            }
            throw new ModelRecordVersionConflictException();
        }

        int changed = jdbc.update("""
                UPDATE duno_data_model_record_state
                   SET state = 'RESTORED', restored_at = CURRENT_TIMESTAMP,
                       restored_by = ?, state_version = state_version + 1
                 WHERE model_id = ? AND record_id = ? AND state = 'DELETED'
                """, scope.actorId(), modelId, recordId);
        if (changed != 1) throw new IllegalStateException("记录恢复状态发生并发变化");
        long newVersion = versions.get(0);
        auditRecordMutation(scope.actorId(), modelId, recordId,
                "DATA_MODEL_RECORD_RESTORED", newVersion);
        return new RecordLifecycleResult(recordId, newVersion, "RESTORED");
    }

    static String restoreRelationTargetPredicate(
            String targetTable, String sourceFieldCode, String targetFieldCode, String targetAlias,
            String targetScopePredicate, String targetActivePredicate, boolean allowSelfReference) {
        if (targetTable == null || !targetTable.matches("[a-z][a-z0-9_]{1,62}")
                || sourceFieldCode == null || !sourceFieldCode.matches("[a-z][a-z0-9_]{0,62}")
                || targetFieldCode == null || !targetFieldCode.matches("[a-z][a-z0-9_]{0,62}")
                || targetAlias == null || !targetAlias.matches("[a-z][a-z0-9_]{0,30}")
                || targetScopePredicate == null || targetScopePredicate.isBlank()
                || targetActivePredicate == null || targetActivePredicate.isBlank()) {
            throw new IllegalArgumentException("恢复关联完整性条件无效");
        }
        String targetValue = targetAlias + ".\"" + targetFieldCode + "\"";
        String selfReference = allowSelfReference
                ? " OR " + targetAlias + ".\"id\" = record_row.\"id\""
                : "";
        return "(record_row.\"" + sourceFieldCode + "\" IS NULL OR EXISTS (SELECT 1 FROM \""
                + targetTable + "\" " + targetAlias + " WHERE " + targetValue
                + " = record_row.\"" + sourceFieldCode + "\" AND (" + targetScopePredicate
                + ") AND (" + targetActivePredicate + selfReference + ")))";
    }

    static String activeRecordPredicate(String tableAlias) {
        if (tableAlias == null || !tableAlias.matches("[a-z][a-z0-9_]{0,30}")) {
            throw new IllegalArgumentException("业务记录别名无效");
        }
        return "NOT EXISTS (SELECT 1 FROM duno_data_model_record_state state_row"
                + " WHERE state_row.model_id = ? AND state_row.record_id = "
                + tableAlias + ".\"id\" AND state_row.state = 'DELETED')";
    }

    private void auditSensitiveFieldAccess(ModelContext context, Long recordId,
                                           String operation, List<String> readFieldCodes,
                                           List<String> redactedFieldCodes, int resultCount) {
        if (readFieldCodes.isEmpty() && redactedFieldCodes.isEmpty()) return;
        String readFieldsJson;
        String redactedFieldsJson;
        try {
            readFieldsJson = JSON.writeValueAsString(readFieldCodes);
            redactedFieldsJson = JSON.writeValueAsString(redactedFieldCodes);
        } catch (java.io.IOException impossible) {
            throw new IllegalStateException("敏感字段审计载荷无法序列化", impossible);
        }
        jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object(
                    'modelId', ?, 'modelCode', ?, 'releaseNumber', ?,
                    'releaseSha256', ?, 'recordId', ?, 'operation', ?,
                    'sensitiveFieldsRead', ?::jsonb,
                    'sensitiveFieldsRedacted', ?::jsonb, 'resultCount', ?))
                """,
                "DATA_MODEL_SENSITIVE_FIELD_ACCESS",
                context.scope().actorId(), context.scope().actorId(),
                context.modelId(), context.contract().modelCode(),
                context.contract().releaseNumber(), context.contract().releaseSha256(),
                recordId, operation, readFieldsJson, redactedFieldsJson, resultCount);
    }

    static List<String> sensitiveFieldCodes(List<DataModelDraftService.FieldDefinition> fields) {
        return fields.stream().filter(DataModelDraftService.FieldDefinition::sensitive)
                .map(DataModelDraftService.FieldDefinition::fieldCode).sorted().toList();
    }

    private FieldReadSelection readableFields(ReleaseContract contract) {
        Set<String> granted = new LinkedHashSet<>();
        for (DataModelDraftService.FieldDefinition field : contract.fields()) {
            if (field.sensitive() && authorization.hasCurrentUserPermission(
                    PermissionCodes.DataModel.fieldReadPermissionCode(contract.modelCode(), field.fieldCode()))) {
                granted.add(field.fieldCode());
            }
        }
        return filterReadableFields(contract.fields(), granted);
    }

    static FieldReadSelection filterReadableFields(
            List<DataModelDraftService.FieldDefinition> fields, Set<String> grantedFieldCodes) {
        List<DataModelDraftService.FieldDefinition> visible = new ArrayList<>();
        List<String> redacted = new ArrayList<>();
        for (DataModelDraftService.FieldDefinition field : fields) {
            if (!field.sensitive() || grantedFieldCodes.contains(field.fieldCode())) visible.add(field);
            else redacted.add(field.fieldCode());
        }
        return new FieldReadSelection(List.copyOf(visible), List.copyOf(redacted));
    }

    private void requireSensitiveFieldWritePermissions(
            ReleaseContract contract, Map<String, Object> values) {
        for (String permissionCode : sensitiveWritePermissionCodes(
                contract.modelCode(), contract.fields(), values)) {
            authorization.requireCurrentUserPermission(permissionCode);
        }
    }

    static List<String> sensitiveWritePermissionCodes(
            String modelCode, List<DataModelDraftService.FieldDefinition> fields, Map<String, Object> values) {
        if (values == null) throw new IllegalArgumentException("字段值不能为空");
        return fields.stream().filter(DataModelDraftService.FieldDefinition::sensitive)
                .filter(field -> values.containsKey(field.fieldCode()))
                .map(field -> PermissionCodes.DataModel.fieldWritePermissionCode(modelCode, field.fieldCode()))
                .toList();
    }

    private ModelContext resolveContext(long modelId, PermissionCodes.DataModel.Action action) {
        validateModelId(modelId);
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
        authorization.requireDataModelPermission(modelCode, action);
        Object creatorValue = model.get("created_by");
        if (!(creatorValue instanceof Number creator) || creator.longValue() < 1) {
            throw new IdentityAccessDeniedException("数据模型缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creator.longValue());
        if ("ARCHIVED".equals(stringValue(model.get("status")))) {
            throw new IllegalStateException("模型当前状态不允许访问业务记录");
        }
        Object releaseValue = model.get("published_version");
        if (!(releaseValue instanceof Number releaseNumber) || releaseNumber.intValue() < 1) {
            throw new IllegalStateException("模型尚无已发布版本，无法访问业务记录");
        }
        ReleaseContract contract = loadLatestRelease(modelId, modelCode, releaseNumber.intValue());
        verifyPhysicalTable(contract);
        return new ModelContext(modelId, contract, dataScopes.currentUserScope());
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
            throw new IllegalStateException("模型发布版本记录不存在，已阻止业务数据访问");
        }
        String tableName = stringValue(release.get("table_name"));
        String digest = stringValue(release.get("sql_sha256"));
        String snapshot = stringValue(release.get("snapshot"));
        if (!verifyReleaseSnapshot(tableName, digest, snapshot)) {
            throw new IllegalStateException("模型发布快照完整性校验失败，已阻止业务数据访问");
        }
        try {
            var root = JSON.readTree(snapshot);
            if (!modelCode.equals(root.path("modelCode").asText(null))
                    || !tableName.equals(root.path("tableName").asText(null))
                    || !DataModelDraftService.physicalTableName(modelCode).equals(tableName)) {
                throw new IllegalStateException("发布快照与模型身份不一致，已阻止业务数据访问");
            }
            List<DataModelDraftService.FieldDefinition> fields = JSON.readValue(
                    root.path("fields").toString(),
                    new TypeReference<List<DataModelDraftService.FieldDefinition>>() { });
            List<DataModelRelationService.RelationDefinition> relations = root.has("relations")
                    ? JSON.readValue(root.path("relations").toString(),
                            new TypeReference<List<DataModelRelationService.RelationDefinition>>() { })
                    : List.of();
            validateFields(fields);
            validateRelationContracts(fields, relations);
            return new ReleaseContract(modelCode, releaseNumber, tableName, digest, fields, relations);
        } catch (java.io.IOException invalidSnapshot) {
            throw new IllegalStateException("模型发布字段快照无法读取，已阻止业务数据访问", invalidSnapshot);
        }
    }

    private void verifyPhysicalTable(ReleaseContract contract) {
        Integer tableCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = current_schema()
                   AND table_name = ? AND table_type = 'BASE TABLE'
                """, Integer.class, contract.tableName());
        if (tableCount == null || tableCount != 1) {
            throw new IllegalStateException("已发布业务表不存在，已阻止访问");
        }
        Set<String> uniqueColumns = new LinkedHashSet<>(jdbc.query("""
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
                """, (rs, rowNum) -> rs.getString("column_name"), contract.tableName()));
        Set<String> primaryKeyColumns = new LinkedHashSet<>(jdbc.query("""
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
                """, (rs, rowNum) -> rs.getString("column_name"), contract.tableName()));
        List<DataModelDraftService.ActualColumn> actualColumns = jdbc.query("""
                SELECT column_name, data_type, udt_name, is_nullable,
                       character_maximum_length, numeric_precision, numeric_scale
                  FROM information_schema.columns
                 WHERE table_schema = current_schema() AND table_name = ?
                 ORDER BY ordinal_position
                """, (rs, rowNum) -> new DataModelDraftService.ActualColumn(
                rs.getString("column_name"), rs.getString("data_type"), rs.getString("udt_name"),
                "YES".equals(rs.getString("is_nullable")),
                (Integer) rs.getObject("character_maximum_length"),
                (Integer) rs.getObject("numeric_precision"),
                (Integer) rs.getObject("numeric_scale"),
                uniqueColumns.contains(rs.getString("column_name")),
                primaryKeyColumns.contains(rs.getString("column_name"))), contract.tableName());
        List<DataModelDraftService.SchemaColumnDrift> columnDrift =
                DataModelDraftService.comparePhysicalColumns(contract.fields(), actualColumns);
        if (!columnDrift.isEmpty()) {
            throw new IllegalStateException("业务表物理字段与发布契约不一致，已阻止读写");
        }
    }

    static String relationTargetValidationSql(String tableName, String targetFieldCode,
                                               String scopePredicate) {
        if (tableName == null || !tableName.matches("duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}")
                || targetFieldCode == null
                || !("id".equals(targetFieldCode) || targetFieldCode.matches("[a-z][a-z0-9_]{0,62}"))
                || scopePredicate == null || scopePredicate.isBlank()) {
            throw new IllegalArgumentException("关联目标校验契约无效");
        }
        // Hold a shared row lock until the source mutation commits. This serializes
        // relation writes against target updates/soft-deletes and prevents a target
        // from becoming inactive between validation and the source INSERT/UPDATE.
        return "SELECT 1 FROM \"" + tableName + "\" target_row"
                + " WHERE target_row.\"" + targetFieldCode + "\" = ? AND ("
                + scopePredicate + ") AND " + activeRecordPredicate("target_row")
                + " LIMIT 1 FOR SHARE OF target_row";
    }

    private void validateRelationTargets(ReleaseContract sourceContract, Map<String, Object> values) {
        // Acquire target-row locks in a stable global order. Different source models
        // may reference the same targets in opposite declaration order; sorting avoids
        // lock-order inversions when concurrent transactions update those source rows.
        for (DataModelRelationService.RelationDefinition relation
                : relationValidationLockOrder(sourceContract.relations())) {
            if (!values.containsKey(relation.sourceFieldCode())) continue;
            Object targetValue = values.get(relation.sourceFieldCode());
            if (targetValue == null) continue;

            ModelContext target = resolveContext(relation.targetModelId(), PermissionCodes.DataModel.Action.READ);
            DataModelDraftService.FieldDefinition sourceField = sourceContract.fields().stream()
                    .filter(field -> relation.sourceFieldCode().equals(field.fieldCode()))
                    .findFirst().orElseThrow(() -> new IllegalStateException(
                            "关联源字段不在当前发布版本中，已阻止写入"));
            validateRelationFieldCompatibility(sourceField, target.contract().fields(), relation.targetFieldCode());
            requireRelationTargetFieldReadPermission(target.contract(), relation.targetFieldCode());
            ModelRecordDataScopeSql.SqlPredicate predicate =
                    ModelRecordDataScopeSql.forAlias("target_row", target.scope());
            String sql = relationTargetValidationSql(target.contract().tableName(),
                    relation.targetFieldCode(), predicate.sql());
            List<Object> parameters = new ArrayList<>();
            parameters.add(targetValue);
            parameters.addAll(predicate.parameters());
            parameters.add(target.modelId());
            List<Integer> matches = jdbc.query(sql, (rs, rowNum) -> rs.getInt(1), parameters.toArray());
            if (matches.isEmpty()) throw new ModelRecordRelationTargetNotFoundException();
        }
    }

    static List<DataModelRelationService.RelationDefinition> relationValidationLockOrder(
            List<DataModelRelationService.RelationDefinition> relations) {
        return relations.stream()
                .sorted(java.util.Comparator
                        .comparingLong(DataModelRelationService.RelationDefinition::targetModelId)
                        .thenComparing(DataModelRelationService.RelationDefinition::targetFieldCode)
                        .thenComparing(DataModelRelationService.RelationDefinition::sourceFieldCode))
                .toList();
    }

    static void validateRelationContracts(
            List<DataModelDraftService.FieldDefinition> fields,
            List<DataModelRelationService.RelationDefinition> relations) {
        if (fields == null || relations == null || relations.size() > 50) {
            throw new IllegalStateException("发布关系快照无效，已阻止业务数据访问");
        }
        Set<String> fieldCodes = new LinkedHashSet<>();
        fields.forEach(field -> fieldCodes.add(field.fieldCode()));
        Set<String> relationCodes = new LinkedHashSet<>();
        for (DataModelRelationService.RelationDefinition relation : relations) {
            if (relation == null || relation.relationCode() == null
                    || !relation.relationCode().matches("[a-z][a-z0-9_]{0,47}")
                    || !relationCodes.add(relation.relationCode())
                    || relation.targetModelId() < 1
                    || relation.sourceFieldCode() == null
                    || !relation.sourceFieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || !fieldCodes.contains(relation.sourceFieldCode())
                    || relation.targetFieldCode() == null
                    || !("id".equals(relation.targetFieldCode())
                    || relation.targetFieldCode().matches("[a-z][a-z0-9_]{0,62}"))
                    || relation.onDelete() == null || relation.onUpdate() == null
                    || !Set.of("NO ACTION", "RESTRICT", "CASCADE", "SET NULL").contains(relation.onDelete())
                    || !Set.of("NO ACTION", "RESTRICT", "CASCADE", "SET NULL").contains(relation.onUpdate())) {
                throw new IllegalStateException("发布关系快照包含无效映射，已阻止业务数据访问");
            }
        }
    }

    private void auditRecordMutation(long actorId, long modelId, long recordId,
                                     String eventType, long version) {
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES (?, ?, ?, jsonb_build_object(
                    'modelId', ?, 'recordId', ?, 'recordVersion', ?))
                """, eventType, actorId, actorId, modelId, recordId, version);
    }

    static Map<String, Object> normalizeValues(
            List<DataModelDraftService.FieldDefinition> fields, Map<String, Object> values,
            boolean creating) {
        if (values == null || values.isEmpty() || values.size() > 100) {
            throw new IllegalArgumentException("业务字段值不能为空，且最多支持100个字段");
        }
        Map<String, DataModelDraftService.FieldDefinition> allowed = new LinkedHashMap<>();
        fields.forEach(field -> allowed.put(field.fieldCode(), field));
        for (String supplied : values.keySet()) {
            if (supplied == null || !allowed.containsKey(supplied) || RESERVED_FIELDS.contains(supplied)) {
                throw new IllegalArgumentException("请求包含未发布或系统管理字段：" + supplied);
            }
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        fields.stream().filter(field -> values.containsKey(field.fieldCode()))
                .sorted(java.util.Comparator.comparingInt(DataModelDraftService.FieldDefinition::sortOrder))
                .forEach(field -> normalized.put(field.fieldCode(),
                        normalizeValue(field, values.get(field.fieldCode()))));
        if (creating) {
            for (DataModelDraftService.FieldDefinition field : fields) {
                if (field.required() && (!normalized.containsKey(field.fieldCode())
                        || normalized.get(field.fieldCode()) == null)) {
                    throw new IllegalArgumentException("缺少必填字段：" + field.fieldCode());
                }
            }
        }
        return normalized;
    }

    private static Object normalizeValue(DataModelDraftService.FieldDefinition field, Object value) {
        if (value == null) {
            if (field.required()) throw new IllegalArgumentException("字段不能为空：" + field.fieldCode());
            return null;
        }
        try {
            return switch (field.fieldType()) {
                case "STRING", "TEXT" -> {
                    if (!(value instanceof String text)) throw new IllegalArgumentException("必须为字符串");
                    int limit = "STRING".equals(field.fieldType())
                            ? (field.lengthLimit() == null ? 255 : field.lengthLimit()) : MAX_TEXT_LENGTH;
                    if (text.length() > limit) throw new IllegalArgumentException("字段长度超出限制");
                    yield text;
                }
                case "INTEGER" -> {
                    BigDecimal number = new BigDecimal(value.toString());
                    yield number.intValueExact();
                }
                case "DECIMAL" -> {
                    BigDecimal number = new BigDecimal(value.toString());
                    if (number.precision() > 18 || Math.max(0, number.scale()) > 4
                            || number.precision() - number.scale() > 14) {
                        throw new IllegalArgumentException("数值精度超出 NUMERIC(18,4) 限制");
                    }
                    yield number;
                }
                case "BOOLEAN" -> {
                    if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("必须为布尔值");
                    yield flag;
                }
                case "DATE" -> LocalDate.parse(value.toString());
                case "DATETIME" -> OffsetDateTime.parse(value.toString());
                default -> throw new IllegalArgumentException("不支持的字段类型");
            };
        } catch (NumberFormatException | ArithmeticException | java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("字段值格式无效：" + field.fieldCode(), invalid);
        }
    }

    static String buildSelectSql(String tableName, List<DataModelDraftService.FieldDefinition> fields,
                                 String scopePredicate) {
        if (tableName == null || !tableName.matches("duno_biz_[a-z][a-z0-9_]*_[0-9a-f]{8}")
                || fields == null || scopePredicate == null || scopePredicate.isBlank()) {
            throw new IllegalArgumentException("业务记录查询契约无效");
        }
        validateFields(fields);
        return "SELECT " + selectedColumns(fields)
                + " FROM \"" + tableName + "\" record_row WHERE " + scopePredicate
                + " ORDER BY record_row.\"id\" DESC LIMIT ? OFFSET ?";
    }

    private static String selectedColumns(List<DataModelDraftService.FieldDefinition> fields) {
        List<String> columns = new ArrayList<>();
        SYSTEM_COLUMNS.forEach(column -> columns.add("record_row.\"" + column + "\""));
        fields.stream().map(DataModelDraftService.FieldDefinition::fieldCode).sorted()
                .forEach(column -> columns.add("record_row.\"" + column + "\""));
        return String.join(", ", columns);
    }

    static void validatePage(long modelId, int page, int pageSize) {
        validateModelId(modelId);
        if (page < 1 || page > MAX_PAGE) throw new IllegalArgumentException("页码超出允许范围");
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("每页数量必须在1到100之间");
        }
    }

    private static void validateModelId(long modelId) {
        if (modelId < 1) throw new IllegalArgumentException("模型ID必须大于0");
    }

    private static void validateRecordIds(long modelId, long recordId) {
        validateModelId(modelId);
        if (recordId < 1) throw new IllegalArgumentException("记录ID必须大于0");
    }

    private static void validateFields(List<DataModelDraftService.FieldDefinition> fields) {
        if (fields == null || fields.size() > 100) {
            throw new IllegalStateException("发布字段数量无效，已阻止业务数据访问");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (DataModelDraftService.FieldDefinition field : fields) {
            if (field == null || field.fieldCode() == null
                    || !field.fieldCode().matches("[a-z][a-z0-9_]{0,62}")
                    || RESERVED_FIELDS.contains(field.fieldCode())
                    || !seen.add(field.fieldCode())
                    || field.fieldType() == null || !FIELD_TYPES.contains(field.fieldType())
                    || ("STRING".equals(field.fieldType()) && field.lengthLimit() != null
                        && (field.lengthLimit() < 1 || field.lengthLimit() > 10_000))) {
                throw new IllegalStateException("发布字段定义无效，已阻止业务数据访问");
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

    private static List<Map<String, Object>> immutableRows(List<Map<String, Object>> rows) {
        return rows.stream().map(row -> Collections.unmodifiableMap(new LinkedHashMap<>(row))).toList();
    }

    private static String stringValue(Object value) {
        return value == null ? null : value.toString();
    }

    private static final org.springframework.jdbc.core.RowMapper<RetentionPolicyVersion> RETENTION_POLICY_MAPPER =
            (rs, row) -> new RetentionPolicyVersion(rs.getLong("id"), rs.getLong("model_id"),
                    rs.getLong("version"), rs.getInt("minimum_age_days"), rs.getLong("proposed_by"),
                    rs.getObject("proposed_at", OffsetDateTime.class), rs.getString("reason"));
    private static final org.springframework.jdbc.core.RowMapper<CleanupBatchDecision> CLEANUP_BATCH_DECISION_MAPPER =
            (rs, row) -> new CleanupBatchDecision(rs.getLong("id"), rs.getLong("cleanup_batch_id"),
                    rs.getString("decision"), rs.getLong("decided_by"),
                    rs.getObject("decided_at", OffsetDateTime.class), rs.getString("decision_note"));
    private static final org.springframework.jdbc.core.RowMapper<RetentionPolicyDecision> RETENTION_POLICY_DECISION_MAPPER =
            (rs, row) -> new RetentionPolicyDecision(rs.getLong("id"), rs.getLong("policy_version_id"),
                    rs.getString("decision"), rs.getLong("decided_by"),
                    rs.getObject("decided_at", OffsetDateTime.class), rs.getString("decision_note"));
    private record ModelAdminContext(String modelCode, UserDataScopeService.UserScope scope) { }
    private record RetentionPolicyReference(long id, long version, int minimumAgeDays) { }
    record FieldReadSelection(List<DataModelDraftService.FieldDefinition> fields, List<String> redactedFields) { }
    private record ModelContext(long modelId, ReleaseContract contract, UserDataScopeService.UserScope scope) { }
    private record ReleaseContract(String modelCode, int releaseNumber, String tableName,
                                   String releaseSha256,
                                   List<DataModelDraftService.FieldDefinition> fields,
                                   List<DataModelRelationService.RelationDefinition> relations) { }

    public record RecordPage(long modelId, String modelCode, int releaseNumber, String releaseSha256,
                             int page, int pageSize, long total, List<Map<String, Object>> records,
                             List<String> redactedFields) {
        public RecordPage {
            records = List.copyOf(records);
            redactedFields = List.copyOf(redactedFields);
        }
    }
    public record CreatedRecord(long recordId, long version) { }
    public record RelationOption(Object value, String label) { }
    public record RelationOptions(String relationCode, long targetModelId, String targetFieldCode,
                                  String labelFieldCode, int page, int pageSize, long total,
                                  List<RelationOption> options) {
        public RelationOptions { options = List.copyOf(options); }
    }
    public record RelationRecord(String relationCode, long targetModelId, Map<String, Object> targetRecord,
                                 List<String> redactedFields) {
        public RelationRecord {
            redactedFields = List.copyOf(redactedFields);
        }
    }
    public record UpdatedRecord(long recordId, long version) { }
    public record RecordLifecycleResult(long recordId, long version, String state) { }
    public record DeletedRecord(long recordId, long recordVersion, OffsetDateTime deletedAt,
                                long deletedBy, long stateVersion) { }
    public record DeletedRecordPage(long modelId, String modelCode, int releaseNumber,
                                    int page, int pageSize, long total, List<DeletedRecord> records) { }
    public record CleanupBatch(long id, long modelId, long retentionPolicyVersionId, long policyVersion,
                               int releaseNumber, String releaseSha256, int minimumAgeDays,
                               String snapshotSha256, int candidateCount, long requestedBy,
                               OffsetDateTime requestedAt, String decision, Long decidedBy,
                               OffsetDateTime decidedAt, List<DeletedRetentionCandidate> candidates) {
        public CleanupBatch { candidates = List.copyOf(candidates); }
    }
    public record CleanupPreflight(long id, long cleanupBatchId, long modelId, Long cleanupBatchDecisionId,
                                    long retentionPolicyVersionId, int releaseNumber, String releaseSha256,
                                    String approvedSnapshotSha256, String checkedSnapshotSha256,
                                    int checkedCandidateCount, String status, List<String> blockers,
                                    long performedBy, OffsetDateTime performedAt,
                                    boolean physicalDeletionEnabled) {
        public CleanupPreflight { blockers = List.copyOf(blockers); }
    }
    public record CleanupExecutionAuthorizationSummary(long id, long cleanupBatchId,
            long cleanupPreflightId, long cleanupBatchDecisionId, int candidateCount, long authorizedBy,
            OffsetDateTime authorizedAt, String authorizationNote, boolean physicalDeletionEnabled,
            Long cleanupTaskId) { }

    public record CleanupExecutionAuthorization(long id, long cleanupBatchId, long cleanupPreflightId,
                                                long cleanupBatchDecisionId, long modelId,
                                                long retentionPolicyVersionId, int releaseNumber,
                                                String releaseSha256, String snapshotSha256, int candidateCount,
                                                long authorizedBy, OffsetDateTime authorizedAt,
                                                String authorizationNote, boolean physicalDeletionEnabled) { }
    public record CleanupBatchDecision(long id, long cleanupBatchId, String decision, long decidedBy,
                                       OffsetDateTime decidedAt, String decisionNote) { }
    public record RetentionPolicyVersion(long id, long modelId, long version, int minimumAgeDays,
                                         long proposedBy, OffsetDateTime proposedAt, String reason) { }
    public record RetentionPolicyDecision(long id, long policyVersionId, String decision, long decidedBy,
                                          OffsetDateTime decidedAt, String decisionNote) { }
    public record RetentionPolicyHistoryItem(long id, long modelId, long version, int minimumAgeDays,
                                             long proposedBy, OffsetDateTime proposedAt, String reason,
                                             Long approvalId, String decision, Long decidedBy,
                                             OffsetDateTime decidedAt, String decisionNote) { }
    public record RetentionPolicyOverview(long modelId, RetentionPolicyHistoryItem effectivePolicy,
                                          List<RetentionPolicyHistoryItem> history) {
        public RetentionPolicyOverview { history = List.copyOf(history); }
    }
    public record DeletedRetentionCandidate(long recordId, long recordVersion, OffsetDateTime deletedAt,
                                             long deletedBy, long stateVersion, long auditEventId,
                                             String auditEventHash) { }
    public record DeletedRetentionPreview(long modelId, String modelCode, int releaseNumber,
                                          int minimumAgeDays, int page, int pageSize, long total,
                                          boolean previewOnly, String executionStatus,
                                          List<DeletedRetentionCandidate> candidates) {
        public DeletedRetentionPreview { candidates = List.copyOf(candidates); }
    }
    public record LifecycleHistoryEvent(long eventId, String eventType, Long actorUserId,
                                        OffsetDateTime occurredAt, long recordVersion,
                                        long chainPosition, String eventHash) { }
    public record RecordLifecycleHistoryPage(long modelId, long recordId, int page, int pageSize,
                                             long total, List<LifecycleHistoryEvent> events) {
        public RecordLifecycleHistoryPage { events = List.copyOf(events); }
    }
}
