package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupQuarantineServiceTest {
    @TempDir Path root;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private BackupQuarantineService service() {
        return new BackupQuarantineService(jdbc, authorization, dataScopes, root.toString(), java.time.Duration.ofHours(24), transactions);
    }

    @Test
    void quarantineRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().quarantine(12, 4));
        verifyNoInteractions(jdbc);
        verifyNoInteractions(transactions);
    }

    @Test
    void rejectsInvalidArtifactIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().quarantine(0, 4));
        verifyNoInteractions(jdbc);
        verifyNoInteractions(transactions);
    }

    @Test
    void rejectsMissingStorageRootBeforeDatabaseAccess() {
        BackupQuarantineService unconfigured =
                new BackupQuarantineService(jdbc, authorization, dataScopes, "", java.time.Duration.ofHours(24), transactions);
        assertThrows(IllegalStateException.class, () -> unconfigured.quarantine(12, 4));
        verifyNoInteractions(jdbc);
        verifyNoInteractions(transactions);
    }

    @Test
    void rejectsInvalidEvaluationIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().quarantine(12, 0));
        verifyNoInteractions(jdbc);
        verifyNoInteractions(transactions);
    }

    @Test
    void fileRestoreRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().restore(7));
        verifyNoInteractions(jdbc);
        verifyNoInteractions(transactions);
    }

    @Test
    void integrityVerificationRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().verifyIntegrity(7));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidQuarantineIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().verifyIntegrity(0));
        verifyNoInteractions(jdbc);
    }

    @Test
    void schedulerRejectsInvalidIntegrityAgeWithoutDatabaseAccess() {
        BackupQuarantineService invalid =
                new BackupQuarantineService(jdbc, authorization, dataScopes, root.toString(), java.time.Duration.ZERO, transactions);
        assertThrows(IllegalStateException.class, invalid::verifyStaleQuarantinedFiles);
        verifyNoInteractions(jdbc);
    }

    @Test
    void historyRequiresReadPermissionBeforeQuerying() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service().list(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void historyQueryIsRestrictedToArtifactOwnersInCurrentScope() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(java.util.List.of()).when(jdbc).query(anyString(),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));

        assertTrue(service().list(20).isEmpty());

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
        assertTrue(sql.getValue().contains("JOIN duno_backup_artifact"));
        assertTrue(sql.getValue().contains("owner.id = ?"));
        assertTrue(sql.getValue().contains("actor_department_tree"));
    }

    @Test
    void historyFailsClosedWhenCurrentScopeCannotBeResolved() {
        when(dataScopes.currentUserScope()).thenReturn(null);
        assertThrows(IdentityAccessDeniedException.class, () -> service().list(20));
        verify(jdbc, never()).query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
    }

    @Test
    void historyLimitIsBoundedAfterAuthorization() {
        assertThrows(IllegalArgumentException.class, () -> service().list(201));
        verifyNoInteractions(jdbc);
    }
}
