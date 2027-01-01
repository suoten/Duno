package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelCleanupTaskServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final ModelCleanupTaskService service =
            new ModelCleanupTaskService(jdbc, authorization, dataScopes);

    @Test
    void rejectsInvalidTaskAndAuthorizationIdsBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.create(0, 1, "prepare"));
        assertThrows(IllegalArgumentException.class, () -> service.create(1, 0, "prepare"));
        assertThrows(IllegalArgumentException.class, () -> service.get(1, 0));
        assertThrows(IllegalArgumentException.class, () -> service.appendEvent(1, 0,
                "CREATED", "PREPARING", "start"));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void rejectsBlankOrOversizedNotesBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.create(1, 1, " "));
        assertThrows(IllegalArgumentException.class, () -> service.create(1, 1, "x".repeat(1001)));
        assertThrows(IllegalArgumentException.class, () -> service.appendEvent(1, 1,
                "CREATED", "PREPARING", ""));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void rejectsUnknownLifecycleStatesBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.appendEvent(1, 1,
                "EXECUTING", "SUCCEEDED", "not supported"));
        assertThrows(IllegalArgumentException.class, () -> service.appendEvent(1, 1,
                "CREATED", "EXECUTING", "must remain disabled"));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }

    @Test
    void allowsOnlyPreparationAndExplicitBlockingOrCancellationTransitions() {
        assertTrue(ModelCleanupTaskService.allowed("CREATED", "PREPARING"));
        assertTrue(ModelCleanupTaskService.allowed("CREATED", "BLOCKED"));
        assertTrue(ModelCleanupTaskService.allowed("CREATED", "CANCELLED"));
        assertTrue(ModelCleanupTaskService.allowed("PREPARING", "PREPARED"));
        assertTrue(ModelCleanupTaskService.allowed("PREPARING", "BLOCKED"));
        assertTrue(ModelCleanupTaskService.allowed("PREPARING", "CANCELLED"));
        assertTrue(ModelCleanupTaskService.allowed("PREPARED", "BLOCKED"));
        assertTrue(ModelCleanupTaskService.allowed("PREPARED", "CANCELLED"));

        List<String> terminalOrExecutorStates = List.of(
                "EXECUTING", "FAILED", "RECOVERY", "SUCCEEDED", "DELETED");
        for (String state : terminalOrExecutorStates) {
            assertFalse(ModelCleanupTaskService.allowed("PREPARED", state), state);
            assertFalse(ModelCleanupTaskService.allowed("CREATED", state), state);
        }
        assertFalse(ModelCleanupTaskService.allowed("PREPARED", "PREPARING"));
        assertFalse(ModelCleanupTaskService.allowed("PREPARING", "CREATED"));
        assertFalse(ModelCleanupTaskService.allowed("CANCELLED", "PREPARING"));
        verifyNoInteractions(jdbc, authorization, dataScopes);
    }
}
