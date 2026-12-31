package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DataModelDraftServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final DataModelDraftService service = new DataModelDraftService(jdbc, authorization, dataScopes);

    @BeforeEach
    void allowCurrentTestModelOwnerByDefault() {
        lenient().when(jdbc.queryForObject(
                eq("SELECT created_by FROM duno_data_model WHERE id = ?"), eq(Long.class), anyLong()))
                .thenReturn(1L);
        lenient().when(jdbc.queryForObject(
                eq("SELECT model_id FROM duno_data_model_migration_record WHERE id = ?"), eq(Long.class), anyLong()))
                .thenReturn(1L);
        lenient().when(jdbc.queryForObject(
                eq("SELECT model_id FROM duno_data_model_migration_task WHERE id = ?"), eq(Long.class), anyLong()))
                .thenReturn(1L);
    }

    @Test
    void blockedMigrationExecutionAttemptRejectsMalformedIdempotencyKeyBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.recordBlockedMigrationExecutionAttempt(1L, "bad"));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        verifyNoInteractions(jdbc);
    }

    @Test
    void migrationExecutionAttemptHistoryRejectsInvalidCursorBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.listMigrationExecutionAttempts(1L, -1L, 20));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        verifyNoInteractions(jdbc);
    }

    @Test
    void physicalIndexDriftComparisonChecksNamesColumnsOrderUniquenessAndUnexpectedIndexes() {
        String modelCode = "customer_profile";
        var expected = List.of(
                new DataModelDraftService.IndexDefinition("by_tenant_name",
                        List.of("tenant_id", "name"), false, 0),
                new DataModelDraftService.IndexDefinition("by_email",
                        List.of("email"), true, 1));
        var actual = List.of(
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_tenant_name"),
                        List.of("name", "tenant_id"), false, true, true, true, false, false, false),
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_email"),
                        List.of("email"), false, true, true, true, false, false, false),
                new DataModelDraftService.ActualIndex(
                        "legacy_lookup", List.of("legacy_code"), false, true, true, true, false, false, false));

        var drift = DataModelDraftService.comparePhysicalIndexes(modelCode, expected, actual);

        assertEquals(3, drift.size());
        assertTrue(drift.stream().anyMatch(item -> item.indexCode().equals("by_tenant_name")
                && item.status().equals("MISMATCH")
                && item.expectedFieldCodes().equals(List.of("tenant_id", "name"))
                && item.actualFieldCodes().equals(List.of("name", "tenant_id"))));
        assertTrue(drift.stream().anyMatch(item -> item.indexCode().equals("by_email")
                && item.status().equals("MISMATCH")
                && Boolean.TRUE.equals(item.expectedUnique())
                && Boolean.FALSE.equals(item.actualUnique())));
        assertTrue(drift.stream().anyMatch(item -> item.physicalName().equals("legacy_lookup")
                && item.status().equals("UNEXPECTED")));
    }

    @Test
    void physicalIndexDriftComparisonReportsMissingAndUnsupportedIndexShapes() {
        String modelCode = "customer_profile";
        var expected = List.of(
                new DataModelDraftService.IndexDefinition("by_missing", List.of("code"), false, 0),
                new DataModelDraftService.IndexDefinition("by_partial", List.of("email"), false, 1),
                new DataModelDraftService.IndexDefinition("by_include", List.of("tenant_id"), false, 2),
                new DataModelDraftService.IndexDefinition("by_invalid", List.of("name"), false, 3));
        var actual = List.of(
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_partial"),
                        List.of("email"), false, true, true, true, true, false, false),
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_include"),
                        List.of("tenant_id"), false, true, true, true, false, false, true),
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_invalid"),
                        List.of("name"), false, false, false, false, false, false, false));

        var drift = DataModelDraftService.comparePhysicalIndexes(modelCode, expected, actual);

        assertEquals(4, drift.size());
        assertTrue(drift.stream().anyMatch(item -> item.indexCode().equals("by_missing")
                && item.status().equals("MISSING")));
        assertEquals(3, drift.stream().filter(item -> item.status().equals("MISMATCH")).count());
    }

    @Test
    void physicalIndexDriftRejectsIndexesThatAreNotReadyOrLive() {
        String modelCode = "customer_profile";
        var expected = List.of(
                new DataModelDraftService.IndexDefinition("by_not_ready", List.of("code"), false, 0),
                new DataModelDraftService.IndexDefinition("by_not_live", List.of("email"), false, 1));
        var actual = List.of(
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_not_ready"),
                        List.of("code"), false, true, false, true, false, false, false),
                new DataModelDraftService.ActualIndex(
                        DataModelDraftService.physicalIndexName(modelCode, "by_not_live"),
                        List.of("email"), false, true, true, false, false, false, false));

        var drift = DataModelDraftService.comparePhysicalIndexes(modelCode, expected, actual);

        assertEquals(2, drift.size());
        assertTrue(drift.stream().allMatch(item -> item.status().equals("MISMATCH")));
    }

    @Test
    void schemaDriftComparisonAcceptsMatchingPostgresColumns() {
        var fields = List.of(new DataModelDraftService.FieldDefinition(
                "name", "名称", "STRING", true, false, 80, 0));
        var actual = List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, null, null, false, true),
                new DataModelDraftService.ActualColumn("name", "character varying", "varchar", false, 80, null, null, false, false),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false));

        assertTrue(DataModelDraftService.comparePhysicalColumns(fields, actual).isEmpty());
    }

    @Test
    void schemaDriftComparisonReportsMissingMismatchedAndUnexpectedColumns() {
        var fields = List.of(new DataModelDraftService.FieldDefinition(
                "name", "名称", "STRING", true, false, 80, 0),
                new DataModelDraftService.FieldDefinition(
                        "age", "年龄", "INTEGER", false, false, null, 1));
        var actual = List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("name", "text", "text", true, null, null, null, true, true),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("legacy_code", "text", "text", true, null, null, null, false, false));

        var drift = DataModelDraftService.comparePhysicalColumns(fields, actual);

        assertEquals(5, drift.size());
        var nameDrift = drift.stream().filter(item -> item.columnName().equals("name"))
                .findFirst().orElseThrow();
        assertEquals("MISMATCH", nameDrift.status());
        assertEquals(false, nameDrift.expectedUnique());
        assertEquals(true, nameDrift.actualUnique());
        assertEquals(false, nameDrift.expectedPrimaryKey());
        assertEquals(true, nameDrift.actualPrimaryKey());
        assertTrue(drift.stream().anyMatch(item ->
                item.columnName().equals("age") && item.status().equals("MISSING")));
        assertTrue(drift.stream().anyMatch(item ->
                item.columnName().equals("created_by") && item.status().equals("MISSING")));
        assertTrue(drift.stream().anyMatch(item ->
                item.columnName().equals("legacy_code") && item.status().equals("UNEXPECTED")));
        var primaryKeyDrift = drift.stream().filter(item -> item.columnName().equals("id"))
                .findFirst().orElseThrow();
        assertEquals("MISMATCH", primaryKeyDrift.status());
        assertEquals(true, primaryKeyDrift.expectedPrimaryKey());
        assertEquals(false, primaryKeyDrift.actualPrimaryKey());
    }

    @Test
    void schemaDriftComparisonDetectsUniqueConstraintAndDecimalPrecisionDrift() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "external_ref", "外部编号", "STRING", false, true, 64, 0),
                new DataModelDraftService.FieldDefinition(
                        "credit_limit", "信用额度", "DECIMAL", false, false, null, 1));
        var actual = List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, 64, 0, false, true),
                new DataModelDraftService.ActualColumn("external_ref", "character varying", "varchar", false, 64, null, null, false, false),
                new DataModelDraftService.ActualColumn("credit_limit", "numeric", "numeric", true, null, 12, 2, false, false),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false));

        var drift = DataModelDraftService.comparePhysicalColumns(fields, actual);

        assertEquals(2, drift.size());
        var unique = drift.stream().filter(item -> item.columnName().equals("external_ref"))
                .findFirst().orElseThrow();
        assertEquals(true, unique.expectedUnique());
        assertEquals(false, unique.actualUnique());
        var decimal = drift.stream().filter(item -> item.columnName().equals("credit_limit"))
                .findFirst().orElseThrow();
        assertEquals(18, decimal.expectedPrecision());
        assertEquals(12, decimal.actualPrecision());
        assertEquals(4, decimal.expectedScale());
        assertEquals(2, decimal.actualScale());
    }

    @Test
    void schemaDriftComparisonAcceptsMatchingUniqueAndDecimalContracts() {
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "external_ref", "外部编号", "STRING", false, true, 64, 0),
                new DataModelDraftService.FieldDefinition(
                        "credit_limit", "信用额度", "DECIMAL", false, false, null, 1));
        var actual = List.of(
                new DataModelDraftService.ActualColumn("id", "bigint", "int8", false, null, 64, 0, false, true),
                new DataModelDraftService.ActualColumn("external_ref", "character varying", "varchar", true, 64, null, null, true, false),
                new DataModelDraftService.ActualColumn("credit_limit", "numeric", "numeric", true, null, 18, 4, false, false),
                new DataModelDraftService.ActualColumn("created_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_by", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("version", "bigint", "int8", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("created_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false),
                new DataModelDraftService.ActualColumn("updated_at", "timestamp with time zone", "timestamptz", false, null, null, null, false, false));

        assertTrue(DataModelDraftService.comparePhysicalColumns(fields, actual).isEmpty());
    }

    @Test
    void schemaDriftInspectionRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service.schemaDrift(1L));
        verifyNoInteractions(jdbc);
    }

    @Test
    void modelDetailRejectsCreatorOutsideCurrentDataScopeBeforeReadingFields() {
        when(jdbc.queryForObject(
                "SELECT created_by FROM duno_data_model WHERE id = ?", Long.class, 9L)).thenReturn(99L);
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireUserWithinCurrentScope(99L);

        assertThrows(IdentityAccessDeniedException.class, () -> service.get(9L));
        verify(dataScopes).requireUserWithinCurrentScope(99L);
        verify(jdbc, never()).query(contains("FROM duno_data_model_field"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
    }

    @Test
    void migrationTaskInspectionRejectsOutOfScopeModelOwner() {
        when(jdbc.queryForObject(
                "SELECT model_id FROM duno_data_model_migration_task WHERE id = ?", Long.class, 7L))
                .thenReturn(1L);
        when(jdbc.queryForObject(
                "SELECT created_by FROM duno_data_model WHERE id = ?", Long.class, 1L))
                .thenReturn(99L);
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireUserWithinCurrentScope(99L);

        assertThrows(IdentityAccessDeniedException.class, () -> service.inspectMigrationTask(7L));
        verify(dataScopes).requireUserWithinCurrentScope(99L);
        verify(jdbc, never()).query(contains("FROM duno_data_model_migration_task t"),
                any(org.springframework.jdbc.core.ResultSetExtractor.class), any(Object[].class));
    }

    @Test
    void migrationTaskInspectionSelectsPersistedInstallManifestEvidence() {
        doReturn(null).when(jdbc).query(anyString(),
                any(org.springframework.jdbc.core.ResultSetExtractor.class), any(Object[].class));

        service.inspectMigrationTask(7L);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(),
                any(org.springframework.jdbc.core.ResultSetExtractor.class), any(Object[].class));
        assertTrue(sql.getValue().contains("t.install_manifest_sha256"));
        assertTrue(sql.getValue().contains("t.install_database_name"));
        assertTrue(sql.getValue().contains("t.install_schema_name"));
        assertTrue(sql.getValue().contains("t.install_manifest_snapshot::text AS install_manifest_snapshot"));
        assertTrue(sql.getValue().contains("t.install_manifest_bound_at"));
        assertTrue(sql.getValue().contains("AS install_manifest_statement_count"));
    }

    @Test
    void modelListUsesServerResolvedCreatorDepartmentScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of()).when(jdbc).query(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        service.list();

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("m.created_by = ?"));
        assertTrue(sql.getValue().contains("creator_user.department_id IN (SELECT id FROM actor_department_tree)"));
        assertFalse(sql.getValue().contains("OR TRUE"));
    }

    @Test
    void requiresReadPermissionBeforeListingModels() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, service::list);
        verifyNoInteractions(jdbc);
    }

    @Test
    void requiresManagePermissionBeforeCreatingModel() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.create("customer", "客户", "", List.of()));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUnsafeModelAndFieldIdentifiersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create("Customer;DROP_TABLE", "客户", "", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("created_at", "创建时间",
                                "DATETIME", false, false, null, 0))));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("name", "名称", "UNKNOWN",
                                false, false, null, 0))));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsDuplicateFieldCodesAndInvalidLengthRules() {
        var duplicate = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", true, false, 80, 0),
                new DataModelDraftService.FieldDefinition("name", "姓名", "STRING", false, false, 80, 1));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", duplicate));

        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("age", "年龄", "INTEGER",
                                false, false, 10, 0))));
        verifyNoInteractions(jdbc);
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsStaleDraftVersionBeforeChangingModelOrFields() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("model_admin", "n/a",
                        List.of(new SimpleGrantedAuthority("MFA_COMPLETE"))));
        when(jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, "model_admin")).thenReturn(9L);
        when(jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L)).thenReturn("DRAFT");
        when(jdbc.queryForObject("SELECT version FROM duno_data_model WHERE id = ?",
                Integer.class, 4L)).thenReturn(3);

        assertThrows(DataModelVersionConflictException.class,
                () -> service.update(4L, 2, "客户档案", "", List.of()));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
    }

    @Test
    void publishingRejectsStaleDraftVersionBeforeWritingARelease() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("model_admin", "n/a",
                        List.of(new SimpleGrantedAuthority("MFA_COMPLETE"))));
        when(jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, "model_admin")).thenReturn(9L);
        when(jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L)).thenReturn("DRAFT");
        when(jdbc.queryForObject("SELECT version FROM duno_data_model WHERE id = ?",
                Integer.class, 4L)).thenReturn(5);

        assertThrows(DataModelVersionConflictException.class, () -> service.publish(4L, 4));
        verify(jdbc, never()).update(contains("UPDATE duno_data_model"), any(Object[].class));
    }

    @Test
    void approvalDecisionRejectsInvalidRecordIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.decideMigrationPlan(0, true, ""));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        verifyNoInteractions(jdbc);
    }

    @Test
    void recordingMigrationPlanRejectsArchivedDraftBeforeReadingOrWritingSnapshot() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("model_admin", "n/a",
                        List.of(new SimpleGrantedAuthority("MFA_COMPLETE"))));
        when(jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L)).thenReturn("ARCHIVED");

        assertThrows(IdentityAccessDeniedException.class, () -> service.recordMigrationPlan(4L));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        verify(jdbc).queryForObject("SELECT created_by FROM duno_data_model WHERE id = ?",
                Long.class, 4L);
        verify(jdbc).queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L);
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void publishingArchivedDraftIsRejectedBeforeReleaseCreation() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("model_admin", "n/a",
                        List.of(new SimpleGrantedAuthority("MFA_COMPLETE"))));
        when(jdbc.queryForObject("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                Long.class, "model_admin")).thenReturn(9L);
        when(jdbc.queryForObject("SELECT status FROM duno_data_model WHERE id = ? FOR UPDATE",
                String.class, 4L)).thenReturn("ARCHIVED");

        assertThrows(IdentityAccessDeniedException.class, () -> service.publish(4L, 4));
        verify(jdbc, never()).update(contains("UPDATE duno_data_model"), any(Object[].class));
    }

    @Test
    void rendersDeterministicSafeCreateTablePreviewWithoutExecutingDdl() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 1, 2, java.time.Instant.EPOCH);
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("customer_name", "客户名称",
                        "STRING", true, false, 120, 0),
                new DataModelDraftService.FieldDefinition("external_ref", "外部编号",
                        "STRING", false, true, 64, 1),
                new DataModelDraftService.FieldDefinition("credit_limit", "信用额度",
                        "DECIMAL", false, false, null, 2));

        String tableName = DataModelDraftService.physicalTableName("customer_profile");
        String sql = DataModelDraftService.renderCreateTableSql(model, fields);

        assertEquals(tableName, DataModelDraftService.physicalTableName("customer_profile"));
        assertTrue(tableName.length() <= 63);
        assertTrue(sql.contains("CREATE TABLE \"" + tableName + "\""));
        assertTrue(sql.contains("\"customer_name\" VARCHAR(120) NOT NULL"));
        assertTrue(sql.contains("\"external_ref\" VARCHAR(64) UNIQUE"));
        assertTrue(sql.contains("\"credit_limit\" NUMERIC(18, 4)"));
        assertTrue(sql.contains("\"created_by\" BIGINT NOT NULL"));
        assertTrue(sql.contains("\"updated_by\" BIGINT NOT NULL"));
        assertTrue(sql.contains("\"version\" BIGINT NOT NULL DEFAULT 1"));
        assertFalse(sql.contains("\"tenant_id\""));
        assertFalse(sql.contains("\"deleted_at\""));
        assertTrue(sql.contains("\"created_at\" TIMESTAMPTZ"));
        assertFalse(sql.contains("DROP TABLE"));
    }

    @Test
    void rendersCompositeAndUniqueIndexesFromValidatedMetadata() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 1, 2, java.time.Instant.EPOCH);
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("tenant_code", "租户编码",
                        "STRING", true, false, 32, 0),
                new DataModelDraftService.FieldDefinition("external_ref", "外部编号",
                        "STRING", false, false, 64, 1));
        var indexes = List.of(
                new DataModelDraftService.IndexDefinition("ix_tenant_ref",
                        List.of("tenant_code", "external_ref"), false, 0),
                new DataModelDraftService.IndexDefinition("uq_tenant_ref",
                        List.of("tenant_code", "external_ref"), true, 1));

        String sql = DataModelDraftService.renderCreateTableSql(model, fields, indexes);

        assertTrue(sql.contains("CREATE INDEX \"duno_ix_"));
        assertTrue(sql.contains("CREATE UNIQUE INDEX \"duno_ix_"));
        assertTrue(sql.contains("ON \"" + DataModelDraftService.physicalTableName("customer_profile")
                + "\" (\"tenant_code\", \"external_ref\")"));
        assertTrue(DataModelDraftService.physicalIndexName("customer_profile", "ix_tenant_ref")
                .matches("duno_ix_[0-9a-f]{24}"));
    }

    @Test
    void rejectsIndexMetadataWithUnknownOrRepeatedFieldsAndDuplicateCodes() {
        var fields = List.of(new DataModelDraftService.FieldDefinition(
                "name", "名称", "STRING", false, false, 80, 0));
        assertThrows(IllegalArgumentException.class, () -> DataModelDraftService.validateIndexes(fields,
                List.of(new DataModelDraftService.IndexDefinition("by_missing", List.of("missing"), false, 0))));
        assertThrows(IllegalArgumentException.class, () -> DataModelDraftService.validateIndexes(fields,
                List.of(new DataModelDraftService.IndexDefinition("by_name", List.of("name", "name"), false, 0))));
        assertThrows(IllegalArgumentException.class, () -> DataModelDraftService.validateIndexes(fields,
                List.of(new DataModelDraftService.IndexDefinition("by_name", List.of("name"), false, 0),
                        new DataModelDraftService.IndexDefinition("by_name", List.of("name"), true, 1))));
    }

    @Test
    void previewRejectsArchivedModels() {
        DataModelDraftService serviceSpy = spy(service);
        var summary = new DataModelDraftService.ModelSummary(7L, "customer_profile",
                "客户档案", "", "ARCHIVED", 2, 0, java.time.Instant.EPOCH);
        doReturn(new DataModelDraftService.ModelDetail(summary, List.of(), List.of()))
                .when(serviceSpy).get(7L);

        assertThrows(IdentityAccessDeniedException.class, () -> serviceSpy.preview(7L));
    }

    @Test
    void releaseSnapshotIntegrityRequiresMatchingTableAndSqlDigest() throws Exception {
        String snapshot = """
                {"tableName":"duno_biz_customer_profile_12345678","sql":"CREATE TABLE test (id BIGINT);"}
                """;
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest("CREATE TABLE test (id BIGINT);".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        assertTrue(DataModelDraftService.verifyReleaseSnapshot(
                "duno_biz_customer_profile_12345678", digest, snapshot));
        assertFalse(DataModelDraftService.verifyReleaseSnapshot(
                "duno_biz_other_12345678", digest, snapshot));
        assertFalse(DataModelDraftService.verifyReleaseSnapshot(
                "duno_biz_customer_profile_12345678", "0".repeat(64), snapshot));
        assertFalse(DataModelDraftService.verifyReleaseSnapshot(
                "duno_biz_customer_profile_12345678", digest, "{invalid"));
    }

    @Test
    void migrationTaskInspectionRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);

        assertThrows(IdentityAccessDeniedException.class, () -> service.inspectMigrationTask(12L));
        verifyNoInteractions(jdbc);
    }

    @Test
    void migrationTaskInspectionRejectsInvalidIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.inspectMigrationTask(0L));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        verifyNoInteractions(jdbc);
    }

    @Test
    void migrationTaskCancellationRejectsInvalidIdBeforeResolvingActorOrDatabase() {
        assertThrows(IllegalArgumentException.class, () -> service.cancelMigrationTask(0L));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        verifyNoInteractions(jdbc);
    }

    @Test
    void migrationTaskInspectionAlwaysFailsClosedUntilDdlExecutionIsImplemented() {
        var validPrepared = DataModelDraftService.migrationTaskInspectionBlockers(
                true, true, true, true, "PREPARED", false);
        assertEquals(1, validPrepared.size());
        assertEquals("平台尚未开放真实 DDL 执行", validPrepared.get(0));

        var invalid = DataModelDraftService.migrationTaskInspectionBlockers(
                false, false, false, false, false, "CANCELLED", false);
        assertTrue(invalid.contains("迁移任务与原始计划快照摘要不一致"));
        assertTrue(invalid.contains("迁移审批不存在、已失效或已过期"));
        assertTrue(invalid.contains("审批人与迁移计划创建者必须是不同用户"));
        assertTrue(invalid.contains("迁移任务创建者必须同时区别于计划创建者和审批人"));
        assertTrue(invalid.contains("模型草稿或已发布版本已变化"));
        assertTrue(invalid.contains("任务当前状态不是 PREPARED"));
        assertTrue(invalid.contains("平台尚未开放真实 DDL 执行"));

        var unsafeSwitch = DataModelDraftService.migrationTaskInspectionBlockers(
                true, true, true, true, "PREPARED", true);
        assertTrue(unsafeSwitch.contains("检测到执行开关异常开启"));
        assertTrue(unsafeSwitch.contains("平台尚未开放真实 DDL 执行"));
    }

    @Test
    void migrationTaskInspectionRequiresIndependentApprovalActor() {
        var blockers = DataModelDraftService.migrationTaskInspectionBlockers(
                true, false, false, true, true, "PREPARED", false);
        assertTrue(blockers.contains("审批人与迁移计划创建者必须是不同用户"));
        assertTrue(blockers.contains("迁移审批不存在、已失效或已过期"));

        var independentApproval = DataModelDraftService.migrationTaskInspectionBlockers(
                true, true, true, true, true, "PREPARED", false);
        assertFalse(independentApproval.contains("审批人与迁移计划创建者必须是不同用户"));
    }

    @Test
    void migrationTaskEventPaginationHasBoundedLimitsAndNonNegativeCursor() {
        assertTrue(DataModelDraftService.isMigrationTaskEventPageValid(0, 1));
        assertTrue(DataModelDraftService.isMigrationTaskEventPageValid(42, 100));
        assertTrue(DataModelDraftService.isMigrationTaskEventPageValid(42, 200));
        assertFalse(DataModelDraftService.isMigrationTaskEventPageValid(-1, 100));
        assertFalse(DataModelDraftService.isMigrationTaskEventPageValid(0, 0));
        assertFalse(DataModelDraftService.isMigrationTaskEventPageValid(0, 201));
    }

    @Test
    void migrationPreflightHistoryPaginationHasBoundedLimitsAndNonNegativeCursor() {
        assertTrue(DataModelDraftService.isMigrationPreflightHistoryPageValid(0, 1));
        assertTrue(DataModelDraftService.isMigrationPreflightHistoryPageValid(42, 50));
        assertTrue(DataModelDraftService.isMigrationPreflightHistoryPageValid(42, 200));
        assertFalse(DataModelDraftService.isMigrationPreflightHistoryPageValid(-1, 50));
        assertFalse(DataModelDraftService.isMigrationPreflightHistoryPageValid(0, 0));
        assertFalse(DataModelDraftService.isMigrationPreflightHistoryPageValid(0, 201));
    }

    @Test
    void migrationTaskCancellationOnlyAllowsPreparedTasksWithExecutionDisabled() {
        assertTrue(DataModelDraftService.isMigrationTaskCancellationAllowed("PREPARED", false));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed("RUNNING", false));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed("SUCCEEDED", false));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed("FAILED", false));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed("CANCELLED", false));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed("PREPARED", true));
        assertFalse(DataModelDraftService.isMigrationTaskCancellationAllowed(null, false));
    }

    @Test
    void migrationTaskInspectionTreatsMissingOrSelfApprovalAsNotIndependent() {
        assertFalse(DataModelDraftService.isMigrationApprovalIndependent(null, 10L));
        assertFalse(DataModelDraftService.isMigrationApprovalIndependent(10L, 10L));
        assertTrue(DataModelDraftService.isMigrationApprovalIndependent(11L, 10L));
    }

    @Test
    void releaseContractBindingMustMatchExactImmutableReleaseIdentityAndDigest() {
        String table = DataModelDraftService.physicalTableName("customer_profile");
        String sql = "CREATE TABLE \"" + table + "\" (\"id\" BIGINT PRIMARY KEY);";
        String digest = sha256ForTest(sql);
        String snapshot = "{\"tableName\":\"" + table + "\",\"sql\":\""
                + sql.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";

        assertTrue(DataModelDraftService.isReleaseContractBindingValid(
                0, null, null, null, null, null, null));
        assertTrue(DataModelDraftService.isReleaseContractBindingValid(
                2, 2, digest, table, digest, table, snapshot));
        assertFalse(DataModelDraftService.isReleaseContractBindingValid(
                2, 1, digest, table, digest, table, snapshot));
        assertFalse(DataModelDraftService.isReleaseContractBindingValid(
                2, 2, "a".repeat(64), table, digest, table, snapshot));
        assertFalse(DataModelDraftService.isReleaseContractBindingValid(
                2, 2, digest, table, digest, "duno_biz_other_12345678", snapshot));
        assertFalse(DataModelDraftService.isReleaseContractBindingValid(
                2, null, null, null, null, null, null));
        assertFalse(DataModelDraftService.isReleaseContractBindingValid(
                0, 1, digest, table, digest, table, snapshot));
    }

    @Test
    void migrationTaskCreatorMustDifferFromBothPlanAuthorAndApprover() {
        assertTrue(DataModelDraftService.isMigrationTaskCreatorIndependent(30L, 10L, 20L));
        assertFalse(DataModelDraftService.isMigrationTaskCreatorIndependent(10L, 10L, 20L));
        assertFalse(DataModelDraftService.isMigrationTaskCreatorIndependent(20L, 10L, 20L));

        var blockers = DataModelDraftService.migrationTaskInspectionBlockers(
                true, true, true, false, true, "PREPARED", false);
        assertTrue(blockers.contains("迁移任务创建者必须同时区别于计划创建者和审批人"));
    }

    @Test
    void existingMigrationTaskIsReusableOnlyWhileAllSafetyGatesRemainValid() {
        assertTrue(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, true, true, "PREPARED", false));
        assertTrue(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, true, true, "CANCELLED", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                false, true, true, true, "PREPARED", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, false, true, true, "PREPARED", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, false, true, "PREPARED", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, true, false, "PREPARED", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, true, true, "RUNNING", false));
        assertFalse(DataModelDraftService.isExistingMigrationTaskConsistent(
                true, true, true, true, "PREPARED", true));
    }

    @Test
    void migrationTaskPreparationRequiresAllIndependentSafetyGates() {
        assertTrue(DataModelDraftService.isMigrationTaskPreparationAllowed(true, true, true));
        assertFalse(DataModelDraftService.isMigrationTaskPreparationAllowed(false, true, true));
        assertFalse(DataModelDraftService.isMigrationTaskPreparationAllowed(true, false, true));
        assertFalse(DataModelDraftService.isMigrationTaskPreparationAllowed(true, true, false));
        assertFalse(DataModelDraftService.isMigrationTaskPreparationAllowed(false, false, false));
    }

    @Test
    void migrationApprovalIsUsableOnlyWhileApprovedSnapshotAndDraftRemainCurrent() throws Exception {
        String snapshot = "{\"tableName\":\"duno_biz_customer_profile_12345678\",\"fromRelease\":2}";
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var now = java.time.Instant.parse("2026-12-28T08:00:00Z");
        var expiry = now.plusSeconds(60);

        assertTrue(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot, digest, expiry, "DRAFT", 4, 4, 2, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "REJECTED", snapshot, digest, null, "DRAFT", 4, 4, 2, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot, digest, now, "DRAFT", 4, 4, 2, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot, digest, expiry, "ARCHIVED", 4, 4, 2, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot, digest, expiry, "DRAFT", 5, 4, 2, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot, digest, expiry, "DRAFT", 4, 4, 3, 2, now));
        assertFalse(DataModelDraftService.isMigrationApprovalUsable(
                "APPROVED", snapshot + " ", digest, expiry, "DRAFT", 4, 4, 2, 2, now));
    }

    @Test
    void migrationRecordDigestDetectsSnapshotTampering() throws Exception {
        String snapshot = "{\"tableName\":\"duno_biz_customer_profile_12345678\",\"fromRelease\":2}";
        String digest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(DataModelDraftService.verifyMigrationPlanSnapshot(snapshot, digest));
        assertFalse(DataModelDraftService.verifyMigrationPlanSnapshot(snapshot + " ", digest));
        assertFalse(DataModelDraftService.verifyMigrationPlanSnapshot(snapshot, "x".repeat(64)));
        assertFalse(DataModelDraftService.verifyMigrationPlanSnapshot(null, digest));
    }

    @Test
    void migrationPlanOnlySuggestsNullableAdditionsAndFlagsDestructiveChanges() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 4, 3, java.time.Instant.EPOCH);
        var previous = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", true, false, 80, 0),
                new DataModelDraftService.FieldDefinition("legacy_code", "旧编号", "STRING", false, false, 32, 1));
        var current = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", true, false, 80, 0),
                new DataModelDraftService.FieldDefinition("email", "邮箱", "STRING", false, false, 160, 1),
                new DataModelDraftService.FieldDefinition("status", "状态", "STRING", true, false, 20, 2));

        var plan = DataModelDraftService.buildMigrationPlan(model, 2, previous, current);

        assertEquals(2, plan.fromRelease());
        assertEquals(1, plan.safeSqlSuggestions().size());
        assertTrue(plan.safeSqlSuggestions().stream().anyMatch(sql -> sql.contains("\"email\" VARCHAR(160)")));
        assertTrue(plan.changes().stream().anyMatch(change ->
                change.fieldCode().equals("status") && change.risk().equals("REQUIRES_BACKFILL")));
        assertTrue(plan.changes().stream().anyMatch(change ->
                change.fieldCode().equals("legacy_code") && change.risk().equals("DESTRUCTIVE")));
        assertTrue(plan.manualReviewRequired());
    }

    @Test
    void migrationPlanDoesNotAutoAddUniqueColumns() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 3, 2, java.time.Instant.EPOCH);
        var previous = List.of(new DataModelDraftService.FieldDefinition(
                "name", "名称", "STRING", false, false, 80, 0));
        var current = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", false, false, 80, 0),
                new DataModelDraftService.FieldDefinition("external_ref", "外部编号",
                        "STRING", false, true, 64, 1));

        var plan = DataModelDraftService.buildMigrationPlan(model, 1, previous, current);

        assertTrue(plan.safeSqlSuggestions().isEmpty());
        assertTrue(plan.manualReviewRequired());
        assertTrue(plan.changes().stream().anyMatch(change ->
                change.fieldCode().equals("external_ref") && change.risk().equals("REQUIRES_REVIEW")));
    }

    @Test
    void migrationPlanClassifiesIndexAddRemoveAndDefinitionChanges() {
        var previous = List.of(
                new DataModelDraftService.IndexDefinition("by_name", List.of("name"), false, 0),
                new DataModelDraftService.IndexDefinition("by_tenant", List.of("tenant_code", "name"), true, 1));
        var current = List.of(
                new DataModelDraftService.IndexDefinition("by_name", List.of("name", "status"), false, 0),
                new DataModelDraftService.IndexDefinition("by_email", List.of("email"), true, 1));

        var changes = DataModelDraftService.compareIndexDefinitions(previous, current);

        assertEquals(3, changes.size());
        assertTrue(changes.stream().anyMatch(change -> change.operation().equals("MODIFY")
                && change.indexCode().equals("by_name")
                && change.previousFieldCodes().equals(List.of("name"))
                && change.nextFieldCodes().equals(List.of("name", "status"))));
        assertTrue(changes.stream().anyMatch(change -> change.operation().equals("ADD")
                && change.indexCode().equals("by_email") && change.nextUnique()));
        assertTrue(changes.stream().anyMatch(change -> change.operation().equals("REMOVE")
                && change.indexCode().equals("by_tenant") && change.risk().equals("DESTRUCTIVE")));
        assertTrue(changes.stream().allMatch(change -> change.risk().equals("REQUIRES_REVIEW")
                || change.risk().equals("DESTRUCTIVE")));
    }

    @Test
    void migrationPlanFlagsIndexChangesForReviewWithoutGeneratingIndexDdl() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 4, 2, java.time.Instant.EPOCH);
        var fields = List.of(
                new DataModelDraftService.FieldDefinition("name", "名称", "STRING", false, false, 80, 0),
                new DataModelDraftService.FieldDefinition("email", "邮箱", "STRING", false, false, 160, 1));
        var previousIndexes = List.of(new DataModelDraftService.IndexDefinition(
                "by_name", List.of("name"), false, 0));
        var currentIndexes = List.of(new DataModelDraftService.IndexDefinition(
                "by_email", List.of("email"), true, 0));

        var plan = DataModelDraftService.buildMigrationPlan(model, 2, fields, fields,
                previousIndexes, currentIndexes);

        assertEquals(2, plan.indexChanges().size());
        assertTrue(plan.manualReviewRequired());
        assertTrue(plan.safeSqlSuggestions().isEmpty());
    }

    @Test
    void migrationPlanClassifiesForeignKeyAddModifyAndRemoveAsReviewedChanges() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 5, 2, java.time.Instant.EPOCH);
        var fields = List.of(new DataModelDraftService.FieldDefinition(
                "account_id", "账户", "INTEGER", false, false, null, 0));
        var previous = List.of(
                new DataModelDraftService.ModelRelationDefinition(
                        "account_ref", 2L, "account_id", "id", "NO ACTION", "NO ACTION", 0),
                new DataModelDraftService.ModelRelationDefinition(
                        "obsolete_ref", 5L, "account_id", "id", "NO ACTION", "NO ACTION", 1));
        var current = List.of(
                new DataModelDraftService.ModelRelationDefinition(
                        "account_ref", 3L, "account_id", "id", "CASCADE", "NO ACTION", 0),
                new DataModelDraftService.ModelRelationDefinition(
                        "owner_ref", 4L, "account_id", "id", "RESTRICT", "RESTRICT", 1));

        var plan = DataModelDraftService.buildMigrationPlan(model, 3, fields, fields,
                List.of(), List.of(), previous, current);

        assertEquals(3, plan.relationChanges().size());
        assertTrue(plan.relationChanges().stream().anyMatch(change ->
                change.operation().equals("MODIFY") && change.relationCode().equals("account_ref")));
        assertTrue(plan.relationChanges().stream().anyMatch(change ->
                change.operation().equals("ADD") && change.relationCode().equals("owner_ref")));
        assertTrue(plan.relationChanges().stream().anyMatch(change ->
                change.operation().equals("REMOVE") && change.relationCode().equals("obsolete_ref")
                        && change.risk().equals("DESTRUCTIVE")));
        assertTrue(plan.manualReviewRequired());
        assertTrue(plan.safeSqlSuggestions().isEmpty());
    }

    @Test
    void firstMigrationPlanNeverSuggestsExecutableDdl() {
        var model = new DataModelDraftService.ModelSummary(1L, "customer_profile",
                "客户档案", "", "DRAFT", 1, 1, java.time.Instant.EPOCH);
        var current = List.of(new DataModelDraftService.FieldDefinition(
                "name", "名称", "STRING", false, false, 80, 0));

        var plan = DataModelDraftService.buildMigrationPlan(model, 0, List.of(), current);

        assertTrue(plan.safeSqlSuggestions().isEmpty());
        assertTrue(plan.manualReviewRequired());
    }

    @Test
    void rejectsUnsafeModelCodeWhenGeneratingPhysicalTableName() {
        assertThrows(IllegalArgumentException.class,
                () -> DataModelDraftService.physicalTableName("customer;drop"));
    }

    @Test
    void rejectsNullFieldEntriesAndNegativeSortOrdersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", java.util.Arrays.asList(
                        new DataModelDraftService.FieldDefinition("name", "名称", "STRING",
                                false, false, null, 0), null)));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", List.of(
                        new DataModelDraftService.FieldDefinition("name", "名称", "STRING",
                                false, false, null, -1))));
        verifyNoInteractions(jdbc);
    }

    @Test
    void enforcesTheOneHundredFieldLimit() {
        var fields = java.util.stream.IntStream.range(0, 101)
                .mapToObj(i -> new DataModelDraftService.FieldDefinition(
                        "field_" + i, "字段" + i, "STRING", false, false, null, i))
                .toList();
        assertThrows(IllegalArgumentException.class,
                () -> service.create("customer", "客户", "", fields));
        verifyNoInteractions(jdbc);
    }
    @Test
    void persistedMigrationPreflightSnapshotMustMatchPlanDigestAndRemainFailClosed() {
        String planDigest = "a".repeat(64);
        String snapshot = """
                {"planSha256":"%s","integrityVerified":true,"approvalValid":true,"draftCurrent":true,"reviewReady":true,"executionEnabled":false}
                """.formatted(planDigest).strip();
        String digest = sha256ForTest(snapshot);

        assertTrue(DataModelDraftService.verifyMigrationPreflightSnapshot(
                snapshot, digest, planDigest));
        assertFalse(DataModelDraftService.verifyMigrationPreflightSnapshot(
                snapshot + " ", digest, planDigest));
        assertFalse(DataModelDraftService.verifyMigrationPreflightSnapshot(
                snapshot, digest, "b".repeat(64)));
    }

    @Test
    void preflightHistorySeparatesSnapshotIntegrityFromReadiness() {
        String planDigest = "d".repeat(64);
        String blockedSnapshot = """
                {"recordId":7,"modelId":9,"planSha256":"%s","integrityVerified":true,"approvalValid":false,"draftCurrent":true,"reviewReady":false,"executionEnabled":false,"blockers":["审批已失效"]}
                """.formatted(planDigest).strip();
        String digest = sha256ForTest(blockedSnapshot);

        assertTrue(DataModelDraftService.verifyMigrationPreflightHistorySnapshot(
                blockedSnapshot, digest, planDigest, 7, 9));
        assertFalse(DataModelDraftService.verifyMigrationPreflightHistorySnapshot(
                blockedSnapshot, digest, planDigest, 7, 10));
        assertFalse(DataModelDraftService.verifyMigrationPreflightHistorySnapshot(
                blockedSnapshot + " ", digest, planDigest, 7, 9));
        String invalidPlanIntegrity = blockedSnapshot.replace("\"integrityVerified\":true",
                "\"integrityVerified\":false");
        assertFalse(DataModelDraftService.verifyMigrationPreflightHistorySnapshot(
                invalidPlanIntegrity, sha256ForTest(invalidPlanIntegrity), planDigest, 7, 9));
        assertFalse(DataModelDraftService.verifyMigrationPreflightSnapshot(
                blockedSnapshot, digest, planDigest));
    }

    @Test
    void persistedMigrationPreflightSnapshotRejectsExecutionEnabledOrBlockedEvidence() {
        String planDigest = "c".repeat(64);
        String executable = """
                {"planSha256":"%s","integrityVerified":true,"approvalValid":true,"draftCurrent":true,"reviewReady":true,"executionEnabled":true}
                """.formatted(planDigest).strip();
        String blocked = """
                {"planSha256":"%s","integrityVerified":true,"approvalValid":true,"draftCurrent":true,"reviewReady":false,"executionEnabled":false}
                """.formatted(planDigest).strip();

        assertFalse(DataModelDraftService.verifyMigrationPreflightSnapshot(
                executable, sha256ForTest(executable), planDigest));
        assertFalse(DataModelDraftService.verifyMigrationPreflightSnapshot(
                blocked, sha256ForTest(blocked), planDigest));
    }

    @Test
    void crudContractIsDerivedFromReleaseMetadataAndExcludesUnsafeDeleteOperation() {
        var model = new DataModelDraftService.ModelSummary(
                9L, "customer_profile", "Customer profile", null, "DRAFT", 3, 2,
                java.time.Instant.parse("2026-12-31T00:00:00Z"));
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", true, false, 120, 0),
                new DataModelDraftService.FieldDefinition(
                        "is_active", "Active", "BOOLEAN", false, false, null, 1));
        var relations = List.of(new DataModelDraftService.ModelRelationDefinition(
                "owner", 12L, "owner_id", "id", "RESTRICT", "RESTRICT", 0));

        var contract = DataModelDraftService.buildCrudContract(
                model, 2, "duno_biz_customer_profile_a1b2c3d4",
                "a".repeat(64), fields, relations);

        assertEquals("/api/v1/data/customer_profile", contract.basePath());
        assertEquals(4, contract.operations().size());
        assertEquals(List.of("LIST", "READ", "CREATE", "UPDATE"),
                contract.operations().stream().map(
                        DataModelDraftService.CrudOperationContract::operation).toList());
        assertTrue(contract.operations().stream().noneMatch(op -> "DELETE".equals(op.operation())));
        assertEquals("string", contract.fields().get(0).jsonType());
        assertTrue(contract.fields().get(0).requiredOnCreate());
        assertEquals(120, contract.fields().get(0).maxLength());
        assertEquals("boolean", contract.fields().get(1).jsonType());
        assertEquals(12L, contract.relations().get(0).targetModelId());
        assertTrue(contract.notes().stream().anyMatch(note -> note.contains("不注册运行时路由")));
    }

    @Test
    void crudContractRejectsUnsupportedTypesAndInvalidReleaseDigest() {
        var model = new DataModelDraftService.ModelSummary(
                9L, "customer_profile", "Customer profile", null, "DRAFT", 3, 1,
                java.time.Instant.parse("2026-12-31T00:00:00Z"));
        var unsupported = List.of(new DataModelDraftService.FieldDefinition(
                "payload", "Payload", "JSON", false, false, null, 0));
        assertThrows(IllegalArgumentException.class, () ->
                DataModelDraftService.buildCrudContract(
                        model, 1, "duno_biz_customer_profile_a1b2c3d4",
                        "a".repeat(64), unsupported, List.of()));
        assertThrows(IllegalArgumentException.class, () ->
                DataModelDraftService.buildCrudContract(
                        model, 1, "duno_biz_customer_profile_a1b2c3d4",
                        "invalid", List.of(), List.of()));
    }

    @Test
    void crudSourcePreviewGeneratesDeterministicJavaTypeScriptAndVueScaffolds() {
        var model = new DataModelDraftService.ModelSummary(
                9L, "customer_profile", "Customer profile", null, "DRAFT", 3, 2,
                java.time.Instant.parse("2026-12-31T00:00:00Z"));
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", true, false, 120, 0),
                new DataModelDraftService.FieldDefinition(
                        "is_active", "Active", "BOOLEAN", false, false, null, 1),
                new DataModelDraftService.FieldDefinition(
                        "registered_on", "Registered on", "DATE", false, false, null, 2),
                new DataModelDraftService.FieldDefinition(
                        "tax_identifier", "Tax identifier", "STRING", false, false, 80, 3, true));
        var contract = DataModelDraftService.buildCrudContract(
                model, 2, "duno_biz_customer_profile_a1b2c3d4",
                "a".repeat(64), fields, List.of());

        var first = DataModelDraftService.buildCrudSourcePreview(contract);
        var second = DataModelDraftService.buildCrudSourcePreview(contract);

        assertEquals(List.of("CustomerProfileRecord.java", "CustomerProfileApi.ts",
                        "CustomerProfileList.vue"),
                first.files().stream().map(DataModelDraftService.GeneratedSourceFile::fileName).toList());
        assertEquals(first.files(), second.files());
        assertTrue(first.files().get(0).content().contains("String display_name"));
        assertTrue(first.files().get(0).content().contains("Boolean is_active"));
        assertTrue(first.files().get(0).content().contains("LocalDate registered_on"));
        assertTrue(first.files().get(1).content().contains("display_name: string"));
        assertTrue(first.files().get(1).content().contains("is_active?: boolean"));
        assertTrue(first.files().get(2).content().contains("props.api.list"));
        assertTrue(first.files().get(2).content().contains("row.display_name"));
        assertFalse(first.files().get(2).content().contains("row.tax_identifier"));
        assertTrue(first.files().get(1).content().contains("tax_identifier?: string"));
        assertTrue(first.files().get(1).content().contains("redactedFields: string[]"));
        first.files().forEach(source ->
                assertEquals(sha256ForTest(source.content()), source.sha256()));
        assertTrue(first.notes().stream().anyMatch(note -> note.contains("不会写入仓库")));
    }

    @Test
    void crudSourcePreviewRejectsInvalidModelIdentifiers() {
        var invalid = new DataModelDraftService.CrudContract(
                9L, "Bad-Model", "Invalid", 1, "table", "a".repeat(64), "/api",
                List.of(), List.of(), List.of(), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> DataModelDraftService.buildCrudSourcePreview(invalid));
    }

    @Test
    void openApiPreviewExportsReleaseBoundOpenApi31SchemasAndPermissions() throws Exception {
        var model = new DataModelDraftService.ModelSummary(
                9L, "customer_profile", "Customer profile", null, "DRAFT", 3, 2,
                java.time.Instant.parse("2026-12-31T00:00:00Z"));
        var fields = List.of(
                new DataModelDraftService.FieldDefinition(
                        "display_name", "Display name", "STRING", true, false, 120, 0),
                new DataModelDraftService.FieldDefinition(
                        "is_active", "Active", "BOOLEAN", false, false, null, 1),
                new DataModelDraftService.FieldDefinition(
                        "registered_on", "Registered on", "DATE", false, false, null, 2),
                new DataModelDraftService.FieldDefinition(
                        "tax_identifier", "Tax identifier", "STRING", false, false, 80, 3, true));
        var contract = DataModelDraftService.buildCrudContract(
                model, 2, "duno_biz_customer_profile_a1b2c3d4",
                "a".repeat(64), fields, List.of());

        var first = DataModelDraftService.buildOpenApiPreview(contract);
        var second = DataModelDraftService.buildOpenApiPreview(contract);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(first.document());

        assertEquals("3.1.0", json.path("openapi").asText());
        assertEquals("release-2", json.path("info").path("version").asText());
        assertEquals("data.customer_profile.read",
                json.path("paths").path("/api/v1/data/customer_profile")
                        .path("get").path("x-duno-required-permission").asText());
        assertEquals(0, json.path("paths").path("/api/v1/data/customer_profile")
                .path("get").path("parameters").get(0).path("schema").path("minimum").asInt());
        assertEquals("CreateRecord",
                json.path("paths").path("/api/v1/data/customer_profile")
                        .path("post").path("requestBody").path("content")
                        .path("application/json").path("schema").path("$ref").asText()
                        .replace("#/components/schemas/", ""));
        assertTrue(json.path("paths").path("/api/v1/data/customer_profile")
                .path("post").path("parameters").isMissingNode());
        assertEquals("int64", json.path("paths").path("/api/v1/data/customer_profile/{id}")
                .path("get").path("parameters").get(0).path("schema").path("format").asText());
        assertTrue(json.path("components").path("schemas").path("CreateRecord")
                .path("required").toString().contains("display_name"));
        assertEquals(120, json.path("components").path("schemas").path("CreateRecord")
                .path("properties").path("display_name").path("maxLength").asInt());
        assertEquals("date", json.path("components").path("schemas").path("CreateRecord")
                .path("properties").path("registered_on").path("format").asText());
        assertTrue(json.path("components").path("schemas").path("Record")
                .path("properties").path("tax_identifier").path("x-duno-sensitive").asBoolean());
        assertTrue(json.path("components").path("schemas").path("CreateRecord")
                .path("properties").path("tax_identifier").path("x-duno-read-permission").asText()
                .startsWith("data.customer_profile.field."));
        assertFalse(first.document().contains("\"delete\""));
        assertEquals(first.document(), second.document());
        assertEquals(sha256ForTest(first.document()), first.documentSha256());
        assertEquals("a".repeat(64), first.releaseSha256());
    }

    @Test
    void sensitivityChangesAreClassifiedAsSecurityReviewWithoutDdlSuggestions() {
        var model = new DataModelDraftService.ModelSummary(
                9L, "customer_profile", "Customer profile", null, "DRAFT", 3, 2,
                java.time.Instant.parse("2026-12-31T00:00:00Z"));
        var previous = List.of(new DataModelDraftService.FieldDefinition(
                "tax_identifier", "Tax identifier", "STRING", false, false, 80, 0));
        var current = List.of(new DataModelDraftService.FieldDefinition(
                "tax_identifier", "Tax identifier", "STRING", false, false, 80, 0, true));

        var plan = DataModelDraftService.buildMigrationPlan(model, 1, previous, current);

        assertTrue(plan.manualReviewRequired());
        assertEquals("SECURITY", plan.changes().get(0).operation());
        assertTrue(plan.changes().get(0).explanation().contains("字段级"));
        assertTrue(plan.safeSqlSuggestions().isEmpty());
    }

    @Test
    void openApiPreviewRejectsInvalidModelIdentifier() {
        var invalid = new DataModelDraftService.CrudContract(
                9L, "Invalid-Model", "Invalid", 1, "table", "a".repeat(64), "/api",
                List.of(), List.of(), List.of(), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> DataModelDraftService.buildOpenApiPreview(invalid));
    }

    private static String sha256ForTest(String value) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

}
