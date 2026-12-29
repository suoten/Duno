package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupArtifactServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final BackupArtifactService service = new BackupArtifactService(jdbc, authorization);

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
    void listingRequiresReadPermissionBeforeDatabaseAccess() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service.list(50));
        verifyNoInteractions(jdbc);
    }
}
