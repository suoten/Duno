package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import io.duno.server.identity.IdentityAccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupRetentionPolicyServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    @BeforeEach
    void grantAllScopeForPolicyTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @Test
    void rejectsMissingDuplicateOrOutOfRangeKindRulesBeforeWriting() {
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(IllegalArgumentException.class, () -> service.createVersion(
                List.of(new BackupRetentionPolicyService.PolicyRule("FULL", 30, 3)), "change"));
        assertThrows(IllegalArgumentException.class, () -> service.createVersion(List.of(
                new BackupRetentionPolicyService.PolicyRule("FULL", 0, 3),
                new BackupRetentionPolicyService.PolicyRule("INCREMENTAL", 14, 5),
                new BackupRetentionPolicyService.PolicyRule("SNAPSHOT", 7, 10)), "change"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsBlankChangeReason() {
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(IllegalArgumentException.class, () -> service.createVersion(List.of(
                new BackupRetentionPolicyService.PolicyRule("FULL", 30, 3),
                new BackupRetentionPolicyService.PolicyRule("INCREMENTAL", 14, 5),
                new BackupRetentionPolicyService.PolicyRule("SNAPSHOT", 7, 10)), " "));
        verifyNoInteractions(jdbc);
    }
    @Test
    void policyHistoryRequiresReadPermissionBeforeQuerying() {
        doThrow(new io.duno.server.identity.IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(io.duno.server.identity.PermissionCodes.Developer.MODEL_READ);
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(io.duno.server.identity.IdentityAccessDeniedException.class, () -> service.history(10));
        verifyNoInteractions(jdbc);
    }

    @Test
    void currentPolicyRequiresAllScopeBeforeDatabaseAccess() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(IdentityAccessDeniedException.class, service::current);
        verifyNoInteractions(jdbc);
    }

    @Test
    void policyChangesRequireAllScopeBeforeDatabaseAccess() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(IdentityAccessDeniedException.class, () -> service.createVersion(List.of(
                new BackupRetentionPolicyService.PolicyRule("FULL", 30, 3),
                new BackupRetentionPolicyService.PolicyRule("INCREMENTAL", 14, 5),
                new BackupRetentionPolicyService.PolicyRule("SNAPSHOT", 7, 10)), "change"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void policyHistoryBoundsLimitAfterAuthorization() {
        var service = new BackupRetentionPolicyService(jdbc, authorization, dataScopes);
        assertThrows(IllegalArgumentException.class, () -> service.history(201));
        verifyNoInteractions(jdbc);
    }

}
