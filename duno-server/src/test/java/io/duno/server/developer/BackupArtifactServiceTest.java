package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupArtifactServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final BackupArtifactService service = new BackupArtifactService(jdbc, authorization, dataScopes);

    @Test
    void registrationRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.register("s3://bucket/backup-1", "a".repeat(64), 100, "FULL"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsUnsafeOrIncompleteBackupManifest() {
        assertThrows(IllegalArgumentException.class,
                () -> BackupArtifactService.validateManifest("../secret", "a".repeat(64), 100, "FULL"));
        assertThrows(IllegalArgumentException.class,
                () -> BackupArtifactService.validateManifest("s3://bucket/backup", "bad", 100, "FULL"));
        assertThrows(IllegalArgumentException.class,
                () -> BackupArtifactService.validateManifest("s3://bucket/backup", "a".repeat(64), 0, "FULL"));
        assertThrows(IllegalArgumentException.class,
                () -> BackupArtifactService.validateManifest("s3://bucket/backup", "a".repeat(64), 100, "UNKNOWN"));
    }

    @Test
    void acceptsOnlySupportedManifestKindsAndSafeReferences() {
        assertDoesNotThrow(() -> BackupArtifactService.validateManifest(
                "s3://bucket/path/backup-01.dump", "b".repeat(64), 1024, "FULL"));
        assertDoesNotThrow(() -> BackupArtifactService.validateManifest(
                "vault://cluster/snapshot_02", "c".repeat(64), 2048, "INCREMENTAL"));
    }

    @Test
    void listingFiltersArtifactsByCreatorDataScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(java.util.List.of()).when(jdbc).query(
                anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        service.list(50);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<Object[]> args = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), args.capture());
        Object[] actualArgs = args.getValue();
        if (actualArgs.length == 1 && actualArgs[0] instanceof Object[] nested) actualArgs = nested;
        assertArrayEquals(new Object[]{20L, false, 7L, false, 20L, true, 50}, actualArgs);
        assertTrue(sql.getValue().contains("a.created_by = ?"));
        assertTrue(sql.getValue().contains("creator_user.department_id IN (SELECT id FROM actor_department_tree)"));
    }

    @Test
    void listingRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.list(50));
        verifyNoInteractions(jdbc);
    }
}
