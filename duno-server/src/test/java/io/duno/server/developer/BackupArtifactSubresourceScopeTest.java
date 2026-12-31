package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupArtifactSubresourceScopeTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    @Test
    void fileVerificationRejectsAnArtifactOutsideCurrentScopeBeforeReadingEvidence() {
        when(jdbc.queryForObject(
                "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, 4L))
                .thenReturn(99L);
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireUserWithinCurrentScope(99L);
        BackupArtifactVerificationService service =
                new BackupArtifactVerificationService(jdbc, authorization, dataScopes, "/tmp/duno-backups");

        assertThrows(IdentityAccessDeniedException.class, () -> service.list(4L, 20));
        verify(jdbc, never()).query(contains("FROM duno_backup_verification"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
    }

    @Test
    void archiveInspectionRejectsAnArtifactOutsideCurrentScopeBeforeReadingEvidence() {
        when(jdbc.queryForObject(
                "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, 4L))
                .thenReturn(99L);
        doThrow(new IdentityAccessDeniedException("out of scope"))
                .when(dataScopes).requireUserWithinCurrentScope(99L);
        BackupArchiveInspectionService service = new BackupArchiveInspectionService(
                jdbc, authorization, dataScopes, "/tmp/duno-backups", "pg_restore",
                1024, Duration.ofMinutes(2));

        assertThrows(IdentityAccessDeniedException.class, () -> service.list(4L, 20));
        verify(jdbc, never()).query(contains("FROM duno_backup_archive_inspection"),
                any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class));
    }
}
