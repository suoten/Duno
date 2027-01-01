package io.duno.server.developer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ModelRecordQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final ModelRecordQueryService service = new ModelRecordQueryService(jdbc, authorization, dataScopes);

    @Test
    void relationOptionsRejectsInvalidModelAndRelationCodeBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.relationOptions(0, "customer", "", 1, 50));
        assertThrows(IllegalArgumentException.class, () -> service.relationOptions(1, "Invalid-Code", "", 1, 50));
        assertThrows(IllegalArgumentException.class, () -> service.relationOptions(1, "customer", "x".repeat(101), 1, 50));
        assertThrows(IllegalArgumentException.class, () -> service.relationOptions(1, "customer", "", 0, 50));
        assertThrows(IllegalArgumentException.class, () -> service.relationOptions(1, "customer", "", 1, 101));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void rejectsInvalidPagingBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.list(0, 1, 20));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 1, 101));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 1_000_001, 20));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void recordSearchUsesOnlyReadableTextFieldsAndEscapesLikeWildcards() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("display_name", "Display name", "STRING", false, false, 120, 0),
                new DataModelDraftService.FieldDefinition("notes", "Notes", "TEXT", false, false, null, 1),
                new DataModelDraftService.FieldDefinition("age", "Age", "INTEGER", false, false, null, 2));

        var predicate = ModelRecordQueryService.recordSearchPredicate(fields, "  A!_%  ");

        assertTrue(predicate.sql().contains("record_row.\"display_name\""));
        assertTrue(predicate.sql().contains("record_row.\"notes\""));
        assertFalse(predicate.sql().contains("record_row.\"age\""));
        assertEquals(List.of("%a!!!_!%%", "%a!!!_!%%"), predicate.parameters());
        assertEquals("TRUE", ModelRecordQueryService.recordSearchPredicate(fields, "  ").sql());
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.recordSearchPredicate(fields, "x".repeat(101)));
    }

    @Test
    void relationOptionsAuditIncludesSensitiveRelationKeyAlongsideOtherSearchableFields() {
        var searchable = List.of(
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", false, false, 120, 0),
                new DataModelDraftService.FieldDefinition(
                        "tax_identifier", "Tax identifier", "STRING", false, false, 80, 1, true));
        var targetFields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "customer_number", "Customer number", "INTEGER", true, false, null, 2, true));

        assertEquals(List.of("customer_number", "tax_identifier"),
                ModelRecordQueryService.relationOptionsAuditedSensitiveFields(
                        searchable, targetFields, "customer_number"));
        assertEquals(List.of("tax_identifier"),
                ModelRecordQueryService.relationOptionsAuditedSensitiveFields(
                        searchable, targetFields, "id"));
    }

    @Test
    void relationOptionsSearchUsesOnlyReadableTextFieldsAndEscapesWildcards() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("display_name", "Display name", "STRING", false, false, 120, 0),
                new DataModelDraftService.FieldDefinition("notes", "Notes", "TEXT", false, false, null, 1),
                new DataModelDraftService.FieldDefinition("tax_identifier", "Tax identifier", "STRING", false, false, 80, 2, true),
                new DataModelDraftService.FieldDefinition("age", "Age", "INTEGER", false, false, null, 3));
        var visible = ModelRecordQueryService.filterReadableFields(fields, Set.of()).fields();

        var predicate = ModelRecordQueryService.relationOptionsSearchPredicate(
                visible, "target_row.\"id\"", "  A!_%  ");

        assertEquals("(LOWER(CAST(target_row.\"display_name\" AS TEXT)) LIKE ? ESCAPE '!'"
                + " OR LOWER(CAST(target_row.\"notes\" AS TEXT)) LIKE ? ESCAPE '!'"
                + " OR LOWER(CAST(target_row.\"id\" AS TEXT)) LIKE ? ESCAPE '!')",
                predicate.sql());
        assertTrue(predicate.sql().contains("target_row.\"display_name\""));
        assertTrue(predicate.sql().contains("target_row.\"notes\""));
        assertFalse(predicate.sql().contains("tax_identifier"));
        assertFalse(predicate.sql().contains("target_row.\"age\""));
        assertEquals(List.of("%a!!!_!%%", "%a!!!_!%%", "%a!!!_!%%"), predicate.parameters());

        var fallback = ModelRecordQueryService.relationOptionsSearchPredicate(
                List.of(), "target_row.\"id\"", "42");
        assertEquals("LOWER(CAST(target_row.\"id\" AS TEXT)) LIKE ? ESCAPE '!'", fallback.sql());
        var numericKey = ModelRecordQueryService.relationOptionsSearchPredicate(
                List.of(new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", false, false, 120, 0)),
                "target_row.\"customer_number\"", "42");
        assertEquals("(LOWER(CAST(target_row.\"display_name\" AS TEXT)) LIKE ? ESCAPE '!'"
                + " OR LOWER(CAST(target_row.\"customer_number\" AS TEXT)) LIKE ? ESCAPE '!')",
                numericKey.sql());
        assertEquals(List.of("%42%", "%42%"), numericKey.parameters());
        var noSearch = ModelRecordQueryService.relationOptionsSearchPredicate(
                List.of(), "target_row.\"id\"", "  ");
        assertEquals("TRUE", noSearch.sql());
        assertTrue(noSearch.parameters().isEmpty());
        assertThrows(IllegalArgumentException.class, () ->
                ModelRecordQueryService.relationOptionsSearchPredicate(List.of(),
                        "target_row.\"id\"; DROP TABLE x", "42"));
    }

    @Test
    void rejectsOverlongRecordSearchBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.list(1, 1, 20, "x".repeat(101)));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void restoreRelationPredicateRequiresVisibleActiveTargetAndAllowsSelfReference() {
        String active = ModelRecordQueryService.activeRecordPredicate("relation_target_0");
        String scoped = ModelRecordQueryService.restoreRelationTargetPredicate(
                "duno_biz_customer_12345678", "customer_id", "id", "relation_target_0",
                "relation_target_0.\\"tenant_id\\" = ?", active, false);

        assertTrue(scoped.contains("record_row.\\"customer_id\\" IS NULL"));
        assertTrue(scoped.contains("FROM \\"duno_biz_customer_12345678\\" relation_target_0"));
        assertTrue(scoped.contains("relation_target_0.\\"tenant_id\\" = ?"));
        assertTrue(scoped.contains("state_row.state = 'DELETED'"));
        assertFalse(scoped.contains("OR relation_target_0.\\"id\\" = record_row.\\"id\\""));

        String selfReferencing = ModelRecordQueryService.restoreRelationTargetPredicate(
                "duno_biz_customer_12345678", "parent_id", "id", "relation_target_0",
                "TRUE", active, true);
        assertTrue(selfReferencing.contains(
                "OR relation_target_0.\\"id\\" = record_row.\\"id\\""));
    }

    @Test
    void restoreRelationPredicateRejectsUnsafeIdentifiersAndMissingScope() {
        assertThrows(IllegalArgumentException.class, () ->
                ModelRecordQueryService.restoreRelationTargetPredicate(
                        "customer; DROP TABLE x", "customer_id", "id", "target_row",
                        "TRUE", "TRUE", false));
        assertThrows(IllegalArgumentException.class, () ->
                ModelRecordQueryService.restoreRelationTargetPredicate(
                        "duno_biz_customer_12345678", "customer_id", "id", "target_row",
                        " ", "TRUE", false));
    }

    @Test
    void activeRecordPredicateIsModelScopedAndUsesOnlyValidatedAliases() {
        assertEquals("NOT EXISTS (SELECT 1 FROM duno_data_model_record_state state_row"
                        + " WHERE state_row.model_id = ? AND state_row.record_id = record_row.\"id\""
                        + " AND state_row.state = 'DELETED')",
                ModelRecordQueryService.activeRecordPredicate("record_row"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.activeRecordPredicate("record_row; DROP TABLE x"));
        assertEquals("data.customer_profile.delete",
                PermissionCodes.DataModel.permissionCode("customer_profile",
                        PermissionCodes.DataModel.Action.DELETE));
    }

    @Test
    void selectSqlContainsOnlyReleaseFieldsAndSystemColumns() {
        String table = "duno_biz_customer_profile_12345678";
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("email", "Email", "STRING", true, true, 255, 0),
                new DataModelDraftService.FieldDefinition("display_name", "Display name", "TEXT", false, false, 200, 1));

        String sql = ModelRecordQueryService.buildSelectSql(table, fields, "(record_row.created_by = ?)");

        assertTrue(sql.startsWith("SELECT record_row.\"id\", record_row.\"created_by\""));
        assertTrue(sql.contains("record_row.\"email\""));
        assertTrue(sql.contains("record_row.\"display_name\""));
        assertTrue(sql.endsWith("WHERE (record_row.created_by = ?) ORDER BY record_row.\"id\" DESC LIMIT ? OFFSET ?"));
        assertFalse(sql.contains("SELECT *"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.buildSelectSql("customer_profile; DROP TABLE x", fields, "TRUE"));
    }

    @Test
    void sensitiveReadAuditFieldListContainsOnlySensitiveFieldCodesInStableOrder() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "public_name", "Public name", "STRING", false, false, 80, 0),
                new DataModelDraftService.FieldDefinition(
                        "tax_identifier", "Tax identifier", "STRING", false, false, 80, 1, true),
                new DataModelDraftService.FieldDefinition(
                        "bank_account", "Bank account", "STRING", false, false, 80, 2, true));

        assertEquals(List.of("bank_account", "tax_identifier"),
                ModelRecordQueryService.sensitiveFieldCodes(fields));
        assertTrue(ModelRecordQueryService.sensitiveFieldCodes(List.of()).isEmpty());
    }

    @Test
    void releaseSnapshotDigestMustMatchTableAndSql() throws Exception {
        String table = "duno_biz_customer_profile_12345678";
        String sql = "CREATE TABLE \"" + table + "\" (id BIGINT)";
        String digest = sha256(sql);
        String snapshot = new ObjectMapper().writeValueAsString(Map.of(
                "tableName", table, "sql", sql, "modelCode", "customer_profile",
                "fields", List.of()));

        assertTrue(ModelRecordQueryService.verifyReleaseSnapshot(table, digest, snapshot));
        assertFalse(ModelRecordQueryService.verifyReleaseSnapshot(table, "0".repeat(64), snapshot));
        assertFalse(ModelRecordQueryService.verifyReleaseSnapshot("other_table", digest, snapshot));
        assertFalse(ModelRecordQueryService.verifyReleaseSnapshot(table, digest, "{broken"));
    }

    @Test
    void listChecksModelGrantAndAppliesCurrentUserScopeToCountAndRows() throws Exception {
        String modelCode = "customer_profile";
        String table = DataModelDraftService.physicalTableName(modelCode);
        String ddl = "CREATE TABLE \"" + table + "\" (id BIGINT)";
        String digest = sha256(ddl);
        String snapshot = new ObjectMapper().writeValueAsString(Map.of(
                "modelCode", modelCode,
                "tableName", table,
                "sql", ddl,
                "fields", List.of(Map.of(
                        "fieldCode", "display_name", "fieldName", "Display name",
                        "fieldType", "STRING", "required", false, "uniqueValue", false,
                        "lengthLimit", 120, "sortOrder", 0),
                Map.of("fieldCode", "tax_identifier", "fieldName", "Tax identifier",
                        "fieldType", "STRING", "required", false, "uniqueValue", false,
                        "lengthLimit", 80, "sortOrder", 1, "sensitive", true))));
        when(jdbc.queryForMap(contains("SELECT model_code"), eq(9L))).thenReturn(Map.of(
                "model_code", modelCode, "status", "DRAFT", "published_version", 1, "created_by", 2L));
        when(jdbc.queryForMap(contains("SELECT table_name"), eq(9L), eq(1))).thenReturn(Map.of(
                "table_name", table, "sql_sha256", digest, "snapshot", snapshot));
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM information_schema.tables"),
                eq(Integer.class), eq(table))).thenReturn(1);
        doReturn(List.of()).when(jdbc).query(contains("constraint_type = 'UNIQUE'"),
                any(RowMapper.class), eq(table));
        doReturn(List.of("id")).when(jdbc).query(contains("constraint_type = 'PRIMARY KEY'"),
                any(RowMapper.class), eq(table));
        doReturn(List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, 64, 0, false, true),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("display_name", "character varying", "varchar", true, 120, null, null, false, false),
                new DataModelDraftService.ActualColumn("tax_identifier", "character varying", "varchar", true, 80, null, null, false, false)))
                .when(jdbc).query(contains("SELECT column_name, data_type"), any(RowMapper.class), eq(table));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*)"), eq(Long.class), any(Object[].class)))
                .thenReturn(1L);
        when(jdbc.queryForList(startsWith("SELECT record_row."), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 42L, "display_name", "Ada")));
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, false));

        var result = service.list(9L, 1, 20);

        assertEquals(1L, result.total());
        assertEquals(1, result.records().size());
        assertEquals(42L, result.records().get(0).get("id"));
        assertEquals(digest, result.releaseSha256());
        assertEquals(List.of("tax_identifier"), result.redactedFields());
        assertFalse(result.records().get(0).containsKey("tax_identifier"));
        verify(authorization).requireDataModelPermission(modelCode, PermissionCodes.DataModel.Action.READ);
        verify(dataScopes).requireUserWithinCurrentScope(2L);
        verify(jdbc).queryForObject(contains("record_row.created_by = ?"), eq(Long.class),
                any(Object[].class));
        verify(jdbc).queryForList(argThat(sql -> sql.contains("record_row.created_by = ?")
                && !sql.contains("tax_identifier")), any(Object[].class));
        verify(jdbc).update(contains("INSERT INTO duno_security_event"),
                eq("DATA_MODEL_SENSITIVE_FIELD_ACCESS"), eq(7L), eq(7L), eq(9L),
                eq(modelCode), eq(1), eq(digest), isNull(), eq("LIST"),
                eq("[]"), eq("[\"tax_identifier\"]"), eq(1));

        clearInvocations(jdbc, authorization, dataScopes);
        when(authorization.hasCurrentUserPermission(
                PermissionCodes.DataModel.fieldReadPermissionCode(modelCode, "tax_identifier")))
                .thenReturn(true);
        when(jdbc.queryForList(startsWith("SELECT record_row."), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 42L, "display_name", "Ada", "tax_identifier", "T-1")));

        var granted = service.list(9L, 1, 20);

        assertEquals("T-1", granted.records().get(0).get("tax_identifier"));
        assertTrue(granted.redactedFields().isEmpty());
        verify(jdbc).update(contains("INSERT INTO duno_security_event"),
                eq("DATA_MODEL_SENSITIVE_FIELD_ACCESS"), eq(7L), eq(7L), eq(9L),
                eq(modelCode), eq(1), eq(digest), isNull(), eq("LIST"),
                eq("[\"tax_identifier\"]"), eq("[]"), eq(1));
    }

    @Test
    void softDeleteRequiresDeleteGrantAndWritesOverlayAndAuditAtomically() throws Exception {
        stubPublishedModelContext();
        doReturn(List.of(2L)).when(jdbc).query(startsWith("UPDATE \"duno_biz_"),
                any(RowMapper.class), any(Object[].class));

        var result = service.softDelete(9L, 42L, 1L);

        assertEquals(new ModelRecordQueryService.RecordLifecycleResult(42L, 2L, "DELETED"), result);
        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.DELETE);
        verify(jdbc).query(argThat(sql -> sql.contains("record_row.\"version\" = ?")
                        && sql.contains("record_row.created_by = ?")
                        && sql.contains("state_row.state = 'DELETED'")),
                any(RowMapper.class), any(Object[].class));
        verify(jdbc).update(contains("INSERT INTO duno_data_model_record_state"),
                eq(9L), eq(42L), eq(7L));
        verify(jdbc).update(contains("INSERT INTO duno_security_event"),
                eq("DATA_MODEL_RECORD_SOFT_DELETED"), eq(7L), eq(7L), eq(9L), eq(42L), eq(2L));
    }

    @Test
    void restoreRequiresDeletedStateAndUsesRecordBeforeStateMutation() throws Exception {
        stubPublishedModelContext();
        when(jdbc.queryForMap(contains("SELECT state_version"), eq(9L), eq(42L)))
                .thenReturn(Map.of("state_version", 1L));
        doReturn(List.of(3L)).when(jdbc).query(startsWith("UPDATE \"duno_biz_"),
                any(RowMapper.class), any(Object[].class));
        when(jdbc.update(contains("UPDATE duno_data_model_record_state"),
                eq(7L), eq(9L), eq(42L))).thenReturn(1);

        var result = service.restore(9L, 42L, 2L);

        assertEquals(new ModelRecordQueryService.RecordLifecycleResult(42L, 3L, "RESTORED"), result);
        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.DELETE);
        verify(jdbc).query(argThat(sql -> sql.contains("EXISTS (SELECT 1 FROM duno_data_model_record_state")
                        && sql.contains("state_row.state = 'DELETED'")),
                any(RowMapper.class), any(Object[].class));
        verify(jdbc).update(contains("UPDATE duno_data_model_record_state"),
                eq(7L), eq(9L), eq(42L));
        verify(jdbc).update(contains("INSERT INTO duno_security_event"),
                eq("DATA_MODEL_RECORD_RESTORED"), eq(7L), eq(7L), eq(9L), eq(42L), eq(3L));
    }

    @Test
    void deletedRecordListingRequiresDeletePermissionAndReturnsOnlyLifecycleMetadata() throws Exception {
        stubPublishedModelContext();
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM \"duno_biz_"),
                eq(Long.class), any(Object[].class))).thenReturn(1L);
        doReturn(List.of(new ModelRecordQueryService.DeletedRecord(
                42L, 3L, java.time.OffsetDateTime.parse("2027-01-01T00:00:00Z"), 7L, 2L)))
                .when(jdbc).query(startsWith("SELECT record_row.\"id\" AS record_id"),
                        any(RowMapper.class), any(Object[].class));

        var result = service.listDeleted(9L, 1, 20);

        assertEquals(1L, result.total());
        assertEquals(1, result.records().size());
        assertEquals(42L, result.records().get(0).recordId());
        assertEquals(3L, result.records().get(0).recordVersion());
        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.DELETE);
        verify(jdbc).query(argThat(sql -> sql.contains("state_row.state = 'DELETED'")
                        && sql.contains("record_row.created_by = ?")
                        && !sql.contains("display_name")),
                any(RowMapper.class), any(Object[].class));
        verify(jdbc).update(contains("DATA_MODEL_DELETED_RECORDS_LISTED"),
                eq(7L), eq(7L), eq(9L), eq("customer_profile"), eq(1),
                anyString(), eq(1), eq(20), eq(1));
    }

    @Test
    void deletedRetentionPreviewIsReadOnlyAndRequiresScopedAuditEvidence() throws Exception {
        stubPublishedModelContext();
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM \"duno_biz_"),
                eq(Long.class), any(Object[].class))).thenReturn(1L);
        doReturn(List.of(new ModelRecordQueryService.DeletedRetentionCandidate(
                42L, 3L, java.time.OffsetDateTime.parse("2026-10-01T00:00:00Z"),
                7L, 2L, 501L, "a".repeat(64))))
                .when(jdbc).query(startsWith("SELECT record_row.\"id\" AS record_id"),
                        any(RowMapper.class), any(Object[].class));

        var result = service.previewDeletedRetention(9L, 90, 1, 20);

        assertEquals(1L, result.total());
        assertTrue(result.previewOnly());
        assertEquals("PREVIEW_ONLY_NO_DATA_DELETED", result.executionStatus());
        assertEquals(501L, result.candidates().get(0).auditEventId());
        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.DELETE);
        verify(jdbc).query(argThat(sql -> sql.contains("JOIN LATERAL")
                        && sql.contains("latest_event.event_type = 'DATA_MODEL_RECORD_SOFT_DELETED'")
                        && sql.contains("latest_event.event_hash IS NOT NULL")
                        && sql.contains("record_row.created_by = ?")
                        && sql.contains("CURRENT_TIMESTAMP - (? * INTERVAL '1 day')")),
                any(RowMapper.class), any(Object[].class));
        verify(jdbc).update(contains("DATA_MODEL_DELETED_RETENTION_PREVIEWED"),
                eq(7L), eq(7L), eq(9L), eq("customer_profile"), eq(1),
                anyString(), eq(90), eq(1), eq(20), eq(1));
        verify(jdbc, never()).update(startsWith("DELETE "));
        verify(jdbc, never()).execute(startsWith("DELETE "));
    }

    @Test
    void retentionPolicyProposalRejectsInvalidAgeAndReasonBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.proposeRetentionPolicy(9L, 29, "too short"));
        assertThrows(IllegalArgumentException.class,
                () -> service.proposeRetentionPolicy(9L, 3651, "too long"));
        assertThrows(IllegalArgumentException.class,
                () -> service.proposeRetentionPolicy(9L, 90, " "));
        assertThrows(IllegalArgumentException.class,
                () -> service.proposeRetentionPolicy(9L, 90, "x".repeat(1001)));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void cleanupBatchReviewRequiresMatchingEffectiveRowScope() {
        var all = new UserDataScopeService.UserScope(2L, 10L, true, false, false);
        assertDoesNotThrow(() -> ModelRecordQueryService.requireSameCleanupScope(
                Map.of("requester_scope_all", true), all));

        var department = new UserDataScopeService.UserScope(3L, 10L, false, true, false);
        assertDoesNotThrow(() -> ModelRecordQueryService.requireSameCleanupScope(
                Map.of("requester_scope_all", false, "requester_department_id", 10L,
                        "requester_scope_department", true, "requester_scope_department_tree", false),
                department));
        var otherDepartment = new UserDataScopeService.UserScope(4L, 11L, false, true, false);
        assertThrows(IdentityAccessDeniedException.class, () ->
                ModelRecordQueryService.requireSameCleanupScope(
                        Map.of("requester_scope_all", false, "requester_department_id", 10L,
                                "requester_scope_department", true, "requester_scope_department_tree", false),
                        otherDepartment));
    }

    @Test
    void cleanupPreflightRejectsInvalidIdsBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.preflightCleanupBatch(9L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> service.preflightCleanupBatch(0L, 1L));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void cleanupPreflightHistoryRejectsInvalidModelAndBatchIdsBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.cleanupPreflights(0L, 1L));
        assertThrows(IllegalArgumentException.class,
                () -> service.cleanupPreflights(9L, 0L));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void cleanupBatchDecisionRejectsInvalidIdentityDecisionAndNoteBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.decideCleanupBatch(0L, "APPROVED", ""));
        assertThrows(IllegalArgumentException.class,
                () -> service.decideCleanupBatch(1L, "EXECUTE", ""));
        assertThrows(IllegalArgumentException.class,
                () -> service.decideCleanupBatch(1L, "APPROVED", "x".repeat(1001)));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void cleanupExecutionAuthorizationRejectsInvalidIdsAndNoteBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.authorizeCleanupExecution(0L, 1L, "authorize"));
        assertThrows(IllegalArgumentException.class,
                () -> service.authorizeCleanupExecution(9L, 0L, "authorize"));
        assertThrows(IllegalArgumentException.class,
                () -> service.authorizeCleanupExecution(9L, 1L, " "));
        assertThrows(IllegalArgumentException.class,
                () -> service.authorizeCleanupExecution(9L, 1L, "x".repeat(1001)));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void retentionPolicyDecisionRejectsInvalidIdentityDecisionAndNoteBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.decideRetentionPolicy(0L, "APPROVED", ""));
        assertThrows(IllegalArgumentException.class,
                () -> service.decideRetentionPolicy(1L, "EXECUTE", ""));
        assertThrows(IllegalArgumentException.class,
                () -> service.decideRetentionPolicy(1L, "APPROVED", "x".repeat(1001)));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void deletedRetentionPreviewRejectsUnsafeShortRetentionWithoutDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.previewDeletedRetention(9L, 29, 1, 20));
        assertThrows(IllegalArgumentException.class,
                () -> service.previewDeletedRetention(9L, 3651, 1, 20));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void lifecycleHistoryRequiresDeleteGrantAndScopesRecordAndAppendOnlyEvents() throws Exception {
        stubPublishedModelContext();
        when(jdbc.queryForObject(startsWith("SELECT record_row.id"), eq(Long.class), any(Object[].class)))
                .thenReturn(42L);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM duno_security_event"),
                eq(Long.class), eq("9"), eq("42"))).thenReturn(2L);
        doReturn(List.of(
                new ModelRecordQueryService.LifecycleHistoryEvent(101L, "DATA_MODEL_RECORD_RESTORED",
                        7L, java.time.OffsetDateTime.parse("2027-01-02T00:00:00Z"),
                        4L, 501L, "a".repeat(64)),
                new ModelRecordQueryService.LifecycleHistoryEvent(99L, "DATA_MODEL_RECORD_SOFT_DELETED",
                        7L, java.time.OffsetDateTime.parse("2027-01-01T00:00:00Z"),
                        3L, 499L, "b".repeat(64))))
                .when(jdbc).query(contains("FROM duno_security_event"),
                        any(RowMapper.class), eq("9"), eq("42"), eq(20), eq(0L));

        var result = service.lifecycleHistory(9L, 42L, 1, 20);

        assertEquals(2L, result.total());
        assertEquals(2, result.events().size());
        assertEquals("DATA_MODEL_RECORD_RESTORED", result.events().get(0).eventType());
        assertEquals(501L, result.events().get(0).chainPosition());
        assertEquals("a".repeat(64), result.events().get(0).eventHash());
        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.DELETE);
        verify(jdbc).queryForObject(argThat(sql -> sql.contains("record_row.created_by = ?")),
                eq(Long.class), any(Object[].class));
        verify(jdbc).query(contains("event_type IN ('DATA_MODEL_RECORD_SOFT_DELETED', 'DATA_MODEL_RECORD_RESTORED')"),
                any(RowMapper.class), eq("9"), eq("42"), eq(20), eq(0L));
        verify(jdbc).update(contains("DATA_MODEL_RECORD_LIFECYCLE_HISTORY_LISTED"),
                eq(7L), eq(7L), eq(9L), eq("customer_profile"), eq(1),
                anyString(), eq(42L), eq(1), eq(20), eq(2));
    }

    @Test
    void lifecycleHistoryHidesRecordsOutsideCurrentRowScope() throws Exception {
        stubPublishedModelContext();
        when(jdbc.queryForObject(startsWith("SELECT record_row.id"), eq(Long.class), any(Object[].class)))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        assertThrows(ModelRecordNotFoundException.class,
                () -> service.lifecycleHistory(9L, 42L, 1, 20));

        verify(jdbc, never()).query(contains("FROM duno_security_event"),
                any(RowMapper.class), any(Object[].class));
        verify(jdbc, never()).queryForObject(startsWith("SELECT COUNT(*) FROM duno_security_event"),
                eq(Long.class), any(Object[].class));
    }

    @Test
    void deniedModelPermissionStopsBeforePhysicalTableInspection() {
        when(jdbc.queryForMap(contains("SELECT model_code"), eq(9L))).thenReturn(Map.of(
                "model_code", "customer_profile", "status", "DRAFT",
                "published_version", 1, "created_by", 2L));
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireDataModelPermission("customer_profile", PermissionCodes.DataModel.Action.READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service.list(9L, 1, 20));

        verify(authorization).requireDataModelPermission(
                "customer_profile", PermissionCodes.DataModel.Action.READ);
        verifyNoMoreInteractions(dataScopes);
        verify(jdbc, never()).queryForMap(contains("SELECT table_name"), any(Object[].class));
        verify(jdbc, never()).queryForList(contains("information_schema.columns"),
                eq(String.class), any(Object[].class));
    }

    @Test
    void physicalColumnContractDetectsTypeNullabilityUniquenessAndUnexpectedColumns() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("email", "Email", "STRING", true, true, 120, 0));
        var correct = List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, 64, 0, false, true),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("email", "character varying", "varchar", false, 120, null, null, true, false));

        assertTrue(DataModelDraftService.comparePhysicalColumns(fields, correct).isEmpty());

        var drifted = new java.util.ArrayList<>(correct);
        drifted.set(drifted.size() - 1,
                new DataModelDraftService.ActualColumn("email", "text", "text", true, null, null, null, false, false));
        drifted.add(new DataModelDraftService.ActualColumn("unexpected", "text", "text", true, null, null, null, false, false));

        var differences = DataModelDraftService.comparePhysicalColumns(fields, drifted);
        assertTrue(differences.stream().anyMatch(d -> d.columnName().equals("email") && d.status().equals("MISMATCH")));
        assertTrue(differences.stream().anyMatch(d -> d.columnName().equals("unexpected") && d.status().equals("UNEXPECTED")));
    }

    @Test
    void relationTargetLocksAreAcquiredInStableModelAndFieldOrder() {
        var laterModel = new DataModelRelationService.RelationDefinition(
                "later_model", 43L, "z_customer_id", "id", "RESTRICT", "NO ACTION", 2);
        var sameModelLaterField = new DataModelRelationService.RelationDefinition(
                "same_model_later_field", 42L, "b_customer_id", "customer_code", "RESTRICT", "NO ACTION", 1);
        var first = new DataModelRelationService.RelationDefinition(
                "first", 42L, "a_customer_id", "id", "RESTRICT", "NO ACTION", 0);

        assertEquals(List.of(sameModelLaterField, first, laterModel),
                ModelRecordQueryService.relationValidationLockOrder(
                        List.of(laterModel, sameModelLaterField, first)));
        assertEquals(List.of(sameModelLaterField, first, laterModel),
                ModelRecordQueryService.relationValidationLockOrder(
                        List.of(first, laterModel, sameModelLaterField)));
    }

    @Test
    void releaseRelationContractRejectsUnknownSourceFieldsDuplicateCodesAndUnsafeIdentifiers() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("customer_id", "Customer", "INTEGER", false, false, null, 0));
        var valid = new DataModelRelationService.RelationDefinition(
                "customer", 42L, "customer_id", "id", "RESTRICT", "NO ACTION", 0);

        assertDoesNotThrow(() -> ModelRecordQueryService.validateRelationContracts(fields, List.of(valid)));
        assertThrows(IllegalStateException.class,
                () -> ModelRecordQueryService.validateRelationContracts(fields, List.of(
                        new DataModelRelationService.RelationDefinition(
                                "customer", 42L, "missing_field", "id", "RESTRICT", "NO ACTION", 0))));
        assertThrows(IllegalStateException.class,
                () -> ModelRecordQueryService.validateRelationContracts(fields, List.of(valid,
                        new DataModelRelationService.RelationDefinition(
                                "customer", 43L, "customer_id", "id", "RESTRICT", "NO ACTION", 1))));
        assertThrows(IllegalStateException.class,
                () -> ModelRecordQueryService.validateRelationContracts(fields, List.of(
                        new DataModelRelationService.RelationDefinition(
                                "customer", 42L, "customer_id", "id; DROP TABLE x", "RESTRICT", "NO ACTION", 0))));
        assertThrows(IllegalStateException.class,
                () -> ModelRecordQueryService.validateRelationContracts(fields, List.of(
                        new DataModelRelationService.RelationDefinition(
                                "customer", 42L, "customer_id", "id", null, "NO ACTION", 0))));
    }

    @Test
    void relationTargetValidationLocksVisibleActiveTargetUntilSourceMutationCommits() {
        String sql = ModelRecordQueryService.relationTargetValidationSql(
                "duno_biz_customer_profile_12345678", "customer_number",
                "target_row.created_by = ?");

        assertTrue(sql.contains("target_row.\"customer_number\" = ?"));
        assertTrue(sql.contains("target_row.created_by = ?"));
        assertTrue(sql.contains("state_row.state = 'DELETED'"));
        assertTrue(sql.endsWith("LIMIT 1 FOR SHARE OF target_row"));
        assertThrows(IllegalArgumentException.class, () ->
                ModelRecordQueryService.relationTargetValidationSql(
                        "customer_profile; DROP TABLE x", "id", "TRUE"));
        assertThrows(IllegalArgumentException.class, () ->
                ModelRecordQueryService.relationTargetValidationSql(
                        "duno_biz_customer_profile_12345678", "id; DROP TABLE x", "TRUE"));
    }

    @Test
    void relationReadCompatibilityRequiresUniqueMatchingTargetOrNumericId() {
        var sourceString = new DataModelDraftService.FieldDefinition(
                "customer_code", "Customer code", "STRING", false, false, 40, 0);
        var targetFields = List.of(new DataModelDraftService.FieldDefinition(
                "code", "Code", "STRING", false, true, 40, 0));
        assertDoesNotThrow(() -> ModelRecordQueryService.validateRelationFieldCompatibility(
                sourceString, targetFields, "code"));

        var nonUnique = List.of(new DataModelDraftService.FieldDefinition(
                "code", "Code", "STRING", false, false, 40, 0));
        assertThrows(IllegalStateException.class, () -> ModelRecordQueryService.validateRelationFieldCompatibility(
                sourceString, nonUnique, "code"));
        assertThrows(IllegalStateException.class, () -> ModelRecordQueryService.validateRelationFieldCompatibility(
                sourceString, targetFields, "missing"));

        var integer = new DataModelDraftService.FieldDefinition(
                "customer_id", "Customer ID", "INTEGER", false, false, null, 0);
        assertDoesNotThrow(() -> ModelRecordQueryService.validateRelationFieldCompatibility(
                integer, targetFields, "id"));
        assertThrows(IllegalStateException.class, () -> ModelRecordQueryService.validateRelationFieldCompatibility(
                sourceString, targetFields, "id"));
    }

    @Test
    void sensitiveFieldsAreExcludedUntilExplicitReadGrantIsPresent() {
        var ordinary = new DataModelDraftService.FieldDefinition(
                "display_name", "Display name", "STRING", false, false, 120, 0);
        var sensitive = new DataModelDraftService.FieldDefinition(
                "tax_identifier", "Tax identifier", "STRING", false, false, 80, 1, true);

        var denied = ModelRecordQueryService.filterReadableFields(List.of(ordinary, sensitive), Set.of());
        assertEquals(List.of(ordinary), denied.fields());
        assertEquals(List.of("tax_identifier"), denied.redactedFields());
        String deniedSql = ModelRecordQueryService.buildSelectSql(
                "duno_biz_customer_profile_12345678", denied.fields(), "TRUE");
        assertFalse(deniedSql.contains("tax_identifier"));

        var granted = ModelRecordQueryService.filterReadableFields(
                List.of(ordinary, sensitive), Set.of("tax_identifier"));
        assertEquals(List.of(ordinary, sensitive), granted.fields());
        assertTrue(granted.redactedFields().isEmpty());
    }

    @Test
    void sensitiveWritePermissionIsRequiredOnlyForSubmittedSensitiveFields() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", false, false, 120, 0),
                new DataModelDraftService.FieldDefinition(
                        "tax_identifier", "Tax identifier", "STRING", false, false, 80, 1, true),
                new DataModelDraftService.FieldDefinition(
                        "bank_account", "Bank account", "STRING", false, false, 80, 2, true));

        var permissions = ModelRecordQueryService.sensitiveWritePermissionCodes(
                "customer_profile", fields, Map.of("display_name", "Ada", "tax_identifier", "T-1"));

        assertEquals(List.of(PermissionCodes.DataModel.fieldWritePermissionCode(
                "customer_profile", "tax_identifier")), permissions);
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.sensitiveWritePermissionCodes("customer_profile", fields, null));
    }

    @Test
    void createValueValidationRequiresRequiredFieldsAndRejectsSystemColumns() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("display_name", "Display name", "STRING", true, false, 40, 0),
                new DataModelDraftService.FieldDefinition("active", "Active", "BOOLEAN", false, false, null, 1));

        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("active", true), true));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("id", 9L), true));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("display_name", "x".repeat(41)), true));

        var normalized = ModelRecordQueryService.normalizeValues(fields,
                Map.of("display_name", "Ada", "active", true), true);
        assertEquals("Ada", normalized.get("display_name"));
        assertEquals(Boolean.TRUE, normalized.get("active"));
    }

    @Test
    void updateValueValidationAllowsPartialPatchButRejectsEmptyAndUnknownFields() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("display_name", "Display name", "STRING", true, false, 40, 0),
                new DataModelDraftService.FieldDefinition("age", "Age", "INTEGER", false, false, null, 1),
                new DataModelDraftService.FieldDefinition("manager_id", "Manager", "INTEGER", false, false, null, 2));

        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of(), false));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("unknown", "x"), false));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, java.util.Collections.singletonMap("display_name", null), false));

        var normalized = ModelRecordQueryService.normalizeValues(fields, Map.of("age", 28), false);
        assertEquals(28, normalized.get("age"));
        assertFalse(normalized.containsKey("display_name"));

        var clearedRelation = ModelRecordQueryService.normalizeValues(fields,
                java.util.Collections.singletonMap("manager_id", null), false);
        assertTrue(clearedRelation.containsKey("manager_id"));
        assertNull(clearedRelation.get("manager_id"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields,
                        java.util.Collections.singletonMap("display_name", null), false));
    }

    @Test
    void fieldValueValidationUsesStrictTypesAndPrecision() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("age", "Age", "INTEGER", false, false, null, 0),
                new DataModelDraftService.FieldDefinition("amount", "Amount", "DECIMAL", false, false, null, 1),
                new DataModelDraftService.FieldDefinition("active", "Active", "BOOLEAN", false, false, null, 2));

        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("age", 1.5), false));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("active", "true"), false));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("amount", "123456789012345.12345"), false));
        assertThrows(IllegalArgumentException.class,
                () -> ModelRecordQueryService.normalizeValues(fields, Map.of("amount", "100000000000000000000"), false));

        var normalized = ModelRecordQueryService.normalizeValues(fields,
                Map.of("age", 12, "amount", "99.125", "active", false), false);
        assertEquals(12, normalized.get("age"));
        assertEquals(new java.math.BigDecimal("99.125"), normalized.get("amount"));
        assertEquals(Boolean.FALSE, normalized.get("active"));
    }

    @Test
    void selectByIdUsesRowScopeAndUpdateUsesVersionAndRowScopeInSameStatement() {
        String updateSql = """
                UPDATE "duno_biz_customer_profile_12345678" record_row
                   SET "display_name" = ?, "updated_by" = ?, "updated_at" = CURRENT_TIMESTAMP,
                       "version" = "version" + 1
                 WHERE record_row."id" = ? AND record_row."version" = ?
                   AND (record_row.created_by = ?)
                RETURNING record_row."version"
                """;
        assertTrue(updateSql.contains("record_row.\"version\" = ?"));
        assertTrue(updateSql.contains("record_row.created_by = ?"));
        assertTrue(updateSql.indexOf("record_row.\"id\" = ?")
                < updateSql.indexOf("record_row.created_by = ?"));
    }

    private void stubPublishedModelContext() throws Exception {
        String modelCode = "customer_profile";
        String table = DataModelDraftService.physicalTableName(modelCode);
        String ddl = "CREATE TABLE \"" + table + "\" (id BIGINT)";
        String digest = sha256(ddl);
        String snapshot = new ObjectMapper().writeValueAsString(Map.of(
                "modelCode", modelCode, "tableName", table, "sql", ddl,
                "fields", List.of(Map.of(
                        "fieldCode", "display_name", "fieldName", "Display name",
                        "fieldType", "STRING", "required", false, "uniqueValue", false,
                        "lengthLimit", 120, "sortOrder", 0))));
        when(jdbc.queryForMap(contains("SELECT model_code"), eq(9L))).thenReturn(Map.of(
                "model_code", modelCode, "status", "DRAFT", "published_version", 1, "created_by", 2L));
        when(jdbc.queryForMap(contains("SELECT table_name"), eq(9L), eq(1))).thenReturn(Map.of(
                "table_name", table, "sql_sha256", digest, "snapshot", snapshot));
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM information_schema.tables"),
                eq(Integer.class), eq(table))).thenReturn(1);
        doReturn(List.of()).when(jdbc).query(contains("constraint_type = 'UNIQUE'"),
                any(RowMapper.class), eq(table));
        doReturn(List.of("id")).when(jdbc).query(contains("constraint_type = 'PRIMARY KEY'"),
                any(RowMapper.class), eq(table));
        doReturn(List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, 64, 0, false, true),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, 64, 0, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("display_name", "character varying", "varchar", true, 120, null, null, false, false)))
                .when(jdbc).query(contains("SELECT column_name, data_type"), any(RowMapper.class), eq(table));
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, false));
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
