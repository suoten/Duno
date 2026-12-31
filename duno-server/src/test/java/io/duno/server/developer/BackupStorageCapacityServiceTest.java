package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.UserDataScopeService;
import io.duno.server.identity.IdentityAccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupStorageCapacityServiceTest {
    @TempDir Path root;

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    @BeforeEach
    void grantAllScopeForCapacityTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @Test
    void reportsFilesystemAndRegisteredArtifactUsageSeparately() {
        when(jdbc.query(contains("GROUP BY status"), any(RowMapper.class)))
                .thenReturn(List.of(
                        new BackupStorageCapacityService.ArtifactStatusUsage("ATTESTED", 3, 900L),
                        new BackupStorageCapacityService.ArtifactStatusUsage("REGISTERED", 2, 300L)));

        var result = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(),
                1, 15).inspect();

        assertTrue(result.configured());
        assertTrue(List.of("HEALTHY", "LOW_SPACE").contains(result.status()));
        assertTrue(result.filesystemTotalBytes() >= result.filesystemUsableBytes());
        assertEquals(5, result.registeredLocalArtifacts());
        assertEquals(1200, result.registeredLocalBytes());
        assertEquals(3, result.attestedLocalArtifacts());
        assertEquals(900, result.attestedLocalBytes());
        assertTrue(result.scopeNote().contains("并非 Duno 独占容量"));
        verify(authorization).requireCurrentUserPermission(
                io.duno.server.identity.PermissionCodes.Developer.MODEL_READ);
    }

    @Test
    void reportsUnconfiguredStorageWithoutLosingDatabaseInventory() {
        when(jdbc.query(contains("GROUP BY status"), any(RowMapper.class)))
                .thenReturn(List.of(new BackupStorageCapacityService.ArtifactStatusUsage("REGISTERED", 1, 42L)));

        var result = new BackupStorageCapacityService(jdbc, authorization, dataScopes, "", 0, 15).inspect();

        assertEquals("UNCONFIGURED", result.status());
        assertEquals(1, result.registeredLocalArtifacts());
        assertEquals(42, result.registeredLocalBytes());
        assertEquals(0, result.filesystemTotalBytes());
    }

    @Test
    void persistsCapacitySamplesAndPrunesHistoryOlderThanNinetyDays() {
        when(jdbc.query(contains("GROUP BY status"), any(RowMapper.class)))
                .thenReturn(List.of(new BackupStorageCapacityService.ArtifactStatusUsage("ATTESTED", 1, 64L)));

        var service = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(), 0, 15);
        var result = service.recordSample();

        assertNotNull(result.measuredAt());
        verify(jdbc).update(contains("INSERT INTO duno_backup_storage_capacity_sample"),
                eq(result.status()), eq(result.filesystemTotalBytes()), eq(result.filesystemUsableBytes()),
                eq(result.filesystemUsedBytes()), eq(result.filesystemFreePercent()),
                eq(1L), eq(64L), eq(1L), eq(64L), any(java.sql.Timestamp.class));
        verify(jdbc).update(contains("INTERVAL '90 days'"));
    }

    @Test
    void capacityInspectionRequiresAllDataScopeBeforeReadingFilesystemOrDatabase() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        var service = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(), 0, 15);
        assertThrows(IdentityAccessDeniedException.class, service::inspect);
        verifyNoInteractions(jdbc);
    }

    @Test
    void capacityHistoryRequiresAllDataScopeBeforeQuery() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        var service = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(), 0, 15);
        assertThrows(IdentityAccessDeniedException.class, () -> service.history(20));
        verifyNoInteractions(jdbc);
    }

    @Test
    void validatesHistoryLimitBeforeQuery() {
        var service = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(), 0, 15);
        assertThrows(IllegalArgumentException.class, () -> service.history(1001));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidCapacityThresholdConfiguration() {
        var service = new BackupStorageCapacityService(jdbc, authorization, dataScopes, root.toString(), -1, 15);
        assertThrows(IllegalStateException.class, service::inspect);
        verifyNoInteractions(jdbc);
    }
}
