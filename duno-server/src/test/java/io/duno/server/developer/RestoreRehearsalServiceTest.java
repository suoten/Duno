package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestoreRehearsalServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final RestoreRehearsalService service = new RestoreRehearsalService(jdbc, authorization, dataScopes);

    @Test
    void recordingRequiresManagePermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class,
                () -> service.record(1, "staging", "PASS", "evidence/run-1", ""));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidRehearsalMetadata() {
        assertThrows(IllegalArgumentException.class,
                () -> RestoreRehearsalService.validateInput(0, "staging", "PASS", "evidence/1", ""));
        assertThrows(IllegalArgumentException.class,
                () -> RestoreRehearsalService.validateInput(1, " ", "PASS", "evidence/1", ""));
        assertThrows(IllegalArgumentException.class,
                () -> RestoreRehearsalService.validateInput(1, "staging", "UNKNOWN", "evidence/1", ""));
        assertThrows(IllegalArgumentException.class,
                () -> RestoreRehearsalService.validateInput(1, "staging", "PASS", "../private", ""));
    }

    @Test
    void acceptsExplicitOperatorReportedOutcomesAndEvidenceReferences() {
        assertDoesNotThrow(() -> RestoreRehearsalService.validateInput(
                4, "staging-eu", "PASS", "s3://evidence/rehearsal-2026-01", "restore completed"));
        assertDoesNotThrow(() -> RestoreRehearsalService.validateInput(
                4, "isolated", "INCOMPLETE", "vault://evidence/run_2", ""));
    }

    @Test
    void listingRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.list(1, 20));
        verifyNoInteractions(jdbc);
    }
}
