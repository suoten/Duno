package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupRetentionReservationServiceTest {
    @TempDir Path storageRoot;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);

    private BackupRetentionReservationService service() {
        return new BackupRetentionReservationService(jdbc, authorization, dataScopes, storageRoot.toString());
    }

    @Test
    void requiresManagePermissionBeforeReadingPolicyOrArtifact() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        assertThrows(IdentityAccessDeniedException.class, () -> service().reserve(1, 1));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidArtifactIdBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service().reserve(0, 1));
        verifyNoInteractions(jdbc);
    }

    @Test
    void refusesToReserveWhenStorageRootIsNotConfigured() {
        var unconfigured = new BackupRetentionReservationService(jdbc, authorization, dataScopes, "");
        assertThrows(IllegalStateException.class, () -> unconfigured.reserve(1, 1));
        verifyNoInteractions(jdbc);
    }

    @Test
    void listingRequiresReadPermissionBeforeQuerying() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        assertThrows(IdentityAccessDeniedException.class, () -> service().list(10));
        verifyNoInteractions(jdbc);
    }

    @Test
    void listingBoundsTheLimitAfterAuthorization() {
        assertThrows(IllegalArgumentException.class, () -> service().list(201));
        verifyNoInteractions(jdbc);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void derivesRetentionValuesFromCurrentPolicyAndRejectsStaleFileBeforeInsert() throws Exception {
        Files.writeString(storageRoot.resolve("backup.dump"), "changed bytes");
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "operator", "secret", java.util.List.of()));
        when(jdbc.queryForObject(eq("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'"),
                eq(Long.class), eq("operator"))).thenReturn(42L);
        when(jdbc.queryForObject(eq("SELECT created_by FROM duno_backup_artifact WHERE id = ?"),
                eq(Long.class), eq(9L))).thenReturn(42L);
        when(jdbc.queryForObject(contains("SELECT backup_kind FROM duno_backup_artifact"),
                eq(String.class), eq(9L))).thenReturn("FULL");
        when(jdbc.queryForObject(contains("FROM duno_backup_retention_evaluation"), eq(Long.class),
                eq(6L), eq(9L))).thenReturn(7L);
        when(jdbc.queryForObject(eq("SELECT MAX(version) FROM duno_backup_retention_policy_version"),
                eq(Long.class))).thenReturn(7L);
        when(jdbc.queryForObject(contains("FROM duno_backup_retention_policy_rule"), any(RowMapper.class),
                eq(7L), eq("FULL"))).thenReturn(new BackupRetentionReservationService.PolicyRule(45, 4));
        when(jdbc.queryForObject(contains("FROM duno_backup_artifact a"), any(RowMapper.class),
                eq(9L), eq(45), eq(4)))
                .thenReturn(new BackupRetentionReservationService.Artifact(
                        "local://backup.dump", "a".repeat(64), 10));
        try {
            assertThrows(IllegalStateException.class, () -> service().reserve(9, 6));
            verify(jdbc).queryForObject(contains("FROM duno_backup_artifact a"), any(RowMapper.class),
                    eq(9L), eq(45), eq(4));
            verify(jdbc, never()).queryForObject(contains("INSERT INTO duno_backup_retention_reservation"),
                    any(RowMapper.class), any(), any(), any(), any(), any());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void failsClosedWhenNoVersionedPolicyExists() {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "operator", "secret", java.util.List.of()));
        when(jdbc.queryForObject(eq("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'"),
                eq(Long.class), eq("operator"))).thenReturn(42L);
        when(jdbc.queryForObject(eq("SELECT created_by FROM duno_backup_artifact WHERE id = ?"),
                eq(Long.class), eq(9L))).thenReturn(42L);
        when(jdbc.queryForObject(contains("SELECT backup_kind FROM duno_backup_artifact"),
                eq(String.class), eq(9L))).thenReturn("FULL");
        when(jdbc.queryForObject(eq("SELECT MAX(version) FROM duno_backup_retention_policy_version"),
                eq(Long.class))).thenReturn(null);
        try {
            assertThrows(IllegalStateException.class, () -> service().reserve(9, 6));
            verify(jdbc, never()).queryForObject(contains("INSERT INTO duno_backup_retention_reservation"),
                    any(RowMapper.class), any(), any(), any(), any(), any());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
    @Test
    void refusesCandidatesNotPresentInASuccessfulEvaluation() {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "operator", "secret", java.util.List.of()));
        when(jdbc.queryForObject(eq("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'"),
                eq(Long.class), eq("operator"))).thenReturn(42L);
        when(jdbc.queryForObject(eq("SELECT created_by FROM duno_backup_artifact WHERE id = ?"),
                eq(Long.class), eq(9L))).thenReturn(42L);
        when(jdbc.queryForObject(contains("FROM duno_backup_retention_evaluation"), eq(Long.class),
                eq(6L), eq(9L))).thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));
        try {
            assertThrows(IllegalStateException.class, () -> service().reserve(9, 6));
            verify(jdbc, never()).queryForObject(eq("SELECT MAX(version) FROM duno_backup_retention_policy_version"),
                    eq(Long.class));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void refusesReservationsWhenEvaluationPolicyIsStale() {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "operator", "secret", java.util.List.of()));
        when(jdbc.queryForObject(eq("SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'"),
                eq(Long.class), eq("operator"))).thenReturn(42L);
        when(jdbc.queryForObject(eq("SELECT created_by FROM duno_backup_artifact WHERE id = ?"),
                eq(Long.class), eq(9L))).thenReturn(42L);
        when(jdbc.queryForObject(contains("FROM duno_backup_retention_evaluation"), eq(Long.class),
                eq(6L), eq(9L))).thenReturn(6L);
        when(jdbc.queryForObject(eq("SELECT MAX(version) FROM duno_backup_retention_policy_version"),
                eq(Long.class))).thenReturn(7L);
        try {
            assertThrows(IllegalStateException.class, () -> service().reserve(9, 6));
            verify(jdbc, never()).queryForObject(contains("FROM duno_backup_retention_policy_rule"),
                    any(RowMapper.class), any(), any());
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}

