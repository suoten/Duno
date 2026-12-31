package io.duno.server.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserSessionRegistryServiceTest {
    private JdbcTemplate jdbc;
    private UserSessionRegistryService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        service = new UserSessionRegistryService(jdbc);
    }

    @Test
    void hashesSessionIdentifiersWithSha256WithoutPersistingRawIdentifier() {
        String first = UserSessionRegistryService.digest("servlet-session-secret");
        String second = UserSessionRegistryService.digest("servlet-session-secret");
        assertEquals(64, first.length());
        assertTrue(first.matches("[0-9a-f]{64}"));
        assertEquals(first, second);
        assertNotEquals(first, UserSessionRegistryService.digest("another-session"));
    }

    @Test
    void registersOnlyFullyAuthenticatedActiveUserAndNeverReactivatesRevokedDigest() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("alice"))).thenReturn(7L);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        assertTrue(service.touch("alice", "raw-session-id", 900, "192.0.2.10", "Duno Browser"));
        verify(jdbc).update(argThat((String sql) -> sql.contains("ON CONFLICT (session_id_hash)")
                && sql.contains("duno_user_session.revoked_at IS NULL")
                && sql.contains("duno_user_session.user_id = EXCLUDED.user_id")),
                any(Object[].class));
    }

    @Test
    void returnsFalseWhenConcurrentRevocationWinsTheRegistrationRace() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("alice"))).thenReturn(7L);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

        assertFalse(service.touch("alice", "raw-session-id", 900, "192.0.2.10", "Duno Browser"));
    }

    @Test
    void purgesOnlyOneBoundedBatchUsingConcurrentSafeRowLocks() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(4);

        assertEquals(4, service.purgeExpired(90, 500));

        verify(jdbc).update(argThat((String sql) -> sql.contains("FOR UPDATE SKIP LOCKED")
                && sql.contains("expires_at < CURRENT_TIMESTAMP")
                && sql.contains("revoked_at IS NOT NULL")), eq(90), eq(90), eq(500));
    }

    @Test
    void rejectsUnsafeSessionRetentionAndBatchConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> service.purgeExpired(0, 100));
        assertThrows(IllegalArgumentException.class, () -> service.purgeExpired(3651, 100));
        assertThrows(IllegalArgumentException.class, () -> service.purgeExpired(90, 0));
        assertThrows(IllegalArgumentException.class, () -> service.purgeExpired(90, 5001));
        verifyNoInteractions(jdbc);
    }

    @Test
    void revocationIsAccountScopedAndCreatesAnAuditEvent() {
        when(jdbc.update(contains("UPDATE duno_user_session"), any(Object[].class))).thenReturn(1);

        assertTrue(service.revoke(7L, "a".repeat(64)));

        verify(jdbc).update(contains("WHERE user_id = ?"), eq(7L), eq("a".repeat(64)));
        verify(jdbc).update(contains("USER_SESSION_REVOKED"), eq(7L), eq(7L), eq("a".repeat(12)));
    }

    @Test
    void doesNotAuditUnknownOrAlreadyRevokedSession() {
        when(jdbc.update(contains("UPDATE duno_user_session"), any(Object[].class))).thenReturn(0);

        assertFalse(service.revoke(7L, "b".repeat(64)));

        verify(jdbc, never()).update(contains("USER_SESSION_REVOKED"), any(Object[].class));
    }
}
