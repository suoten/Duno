package io.duno.server.developer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ModelRecordQueryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final ModelRecordQueryService service = new ModelRecordQueryService(jdbc, authorization, dataScopes);

    @Test
    void rejectsInvalidPagingBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.list(0, 1, 20));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 1, 101));
        assertThrows(IllegalArgumentException.class, () -> service.list(1, 1_000_001, 20));
        verifyNoInteractions(jdbc, authorization, dataScopes);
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
                        "lengthLimit", 120, "sortOrder", 0))));
        when(jdbc.queryForMap(contains("SELECT model_code"), eq(9L))).thenReturn(Map.of(
                "model_code", modelCode, "status", "DRAFT", "published_version", 1, "created_by", 2L));
        when(jdbc.queryForMap(contains("SELECT table_name"), eq(9L), eq(1))).thenReturn(Map.of(
                "table_name", table, "sql_sha256", digest, "snapshot", snapshot));
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM information_schema.tables"),
                eq(Integer.class), eq(table))).thenReturn(1);
        when(jdbc.queryForList(contains("SELECT column_name"), eq(String.class), eq(table)))
                .thenReturn(List.of("id", "created_by", "updated_by", "version",
                        "created_at", "updated_at", "display_name"));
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
        verify(authorization).requireDataModelPermission(modelCode, PermissionCodes.DataModel.Action.READ);
        verify(dataScopes).requireUserWithinCurrentScope(2L);
        verify(jdbc).queryForObject(contains("record_row.created_by = ?"), eq(Long.class),
                any(Object[].class));
        verify(jdbc).queryForList(contains("record_row.created_by = ?"), any(Object[].class));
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

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
