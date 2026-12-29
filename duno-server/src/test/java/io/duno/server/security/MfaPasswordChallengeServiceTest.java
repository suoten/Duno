package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.sql.ResultSet;
import java.sql.Timestamp;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaPasswordChallengeServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final MfaChallengeSessionService sessions = mock(MfaChallengeSessionService.class);
    private final MfaPasswordChallengeService service =
            new MfaPasswordChallengeService(jdbc, passwords, sessions);

    @Test
    void wrongPasswordRecordsFailureAndNeverCreatesChallenge() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L), null);
        when(passwords.matches("wrong", "encoded")).thenReturn(false);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "wrong", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verify(jdbc).update(contains("failed_login_count"), eq("alice"));
        verify(jdbc).update(contains("locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP"), eq("alice"));
        verifyNoInteractions(sessions);
    }

    @Test
    void unknownUsernameStillPerformsDummyPasswordHashVerification() {
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq("nobody")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));
        when(passwords.encode(anyString())).thenReturn("dummy-encoded");
        when(passwords.matches("guess", "dummy-encoded")).thenReturn(false);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("nobody", "guess", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verify(passwords).encode(anyString());
        verify(passwords).matches("guess", "dummy-encoded");
        verifyNoInteractions(sessions);
    }

    @Test
    void nonMfaAccountCannotEnterMfaChallengeFlow() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", false, null, null);
        when(passwords.matches("correct", "encoded")).thenReturn(true);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "correct", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verifyNoInteractions(sessions);
    }

    @Test
    void wrongPasswordForNonMfaAccountDoesNotDoubleCountDedicatedMfaFailures() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", false, null, null);
        when(passwords.matches("wrong", "encoded")).thenReturn(false);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "wrong", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verify(jdbc, never()).update(anyString(), (Object[]) any());
        verifyNoInteractions(sessions);
    }

    @Test
    void lockedAccountCannotEnterMfaChallengeFlow() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L),
                Timestamp.from(java.time.Instant.now().plusSeconds(600)));
        when(passwords.matches("correct", "encoded")).thenReturn(true);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "correct", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verifyNoInteractions(sessions);
    }

    @Test
    void wrongPasswordDuringActiveLockDoesNotIncrementOrExtendLock() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L),
                Timestamp.from(java.time.Instant.now().plusSeconds(600)));
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "wrong", request, response));

        verify(passwords).matches("wrong", "encoded");
        verifyNoInteractions(sessions);
        verify(jdbc, never()).update(anyString(), (Object[]) any());
    }

    @Test
    void inactiveAccountStillPerformsPasswordHashVerificationButCannotStartChallenge() throws Exception {
        stubAccount(91L, "alice", "encoded", "SUSPENDED", true, new Timestamp(1L), null);
        when(passwords.matches("correct", "encoded")).thenReturn(true);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "correct", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verify(passwords).matches("correct", "encoded");
        verifyNoInteractions(sessions);
        verify(jdbc, never()).update(anyString(), (Object[]) any());
    }

    @Test
    void mfaAccountWithoutConfirmedFactorCannotStartChallenge() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, null, null);
        when(passwords.matches("correct", "encoded")).thenReturn(true);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "correct", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        verify(passwords).matches("correct", "encoded");
        verifyNoInteractions(sessions);
    }

    @Test
    void passwordFailureCounterUsesAtomicFiveFailureFifteenMinuteLockout() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L), null);
        when(passwords.matches("wrong", "encoded")).thenReturn(false);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "wrong", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq("alice"));
        assertTrue(sql.getValue().contains("failed_login_count + 1 >= 5"));
        assertTrue(sql.getValue().contains("INTERVAL '15 minutes'"));
        assertTrue(sql.getValue().contains("locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP"));
    }

    @Test
    void firstFailureAfterExpiredLockResetsCounterBeforeCountingAgain() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L),
                Timestamp.from(java.time.Instant.now().minusSeconds(60)));
        when(passwords.matches("wrong", "encoded")).thenReturn(false);

        assertThrows(MfaAuthenticationException.class,
                () -> service.begin("alice", "wrong", mock(jakarta.servlet.http.HttpServletRequest.class),
                        mock(jakarta.servlet.http.HttpServletResponse.class)));

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq("alice"));
        assertTrue(sql.getValue().contains("WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN 1"));
        assertTrue(sql.getValue().contains("WHEN locked_until IS NOT NULL AND locked_until <= CURRENT_TIMESTAMP THEN NULL"));
        verifyNoInteractions(sessions);
    }

    @Test
    void validMfaPasswordCreatesOnlyRestrictedChallengeSession() throws Exception {
        stubAccount(91L, "alice", "encoded", "ACTIVE", true, new Timestamp(1L), null);
        when(passwords.matches("correct", "encoded")).thenReturn(true);
        var request = mock(jakarta.servlet.http.HttpServletRequest.class);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);

        assertDoesNotThrow(() -> service.begin("alice", "correct", request, response));

        verify(sessions).begin(request, response, 91L, "alice");
        verify(jdbc, never()).update(anyString(), (Object[]) any());
    }

    private void stubAccount(long id, String username, String hash, String status,
                             boolean mfaEnabled, Timestamp confirmedAt, Timestamp lockedUntil) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(id);
        when(rs.getString("username")).thenReturn(username);
        when(rs.getString("password_hash")).thenReturn(hash);
        when(rs.getString("status")).thenReturn(status);
        when(rs.getBoolean("mfa_enabled")).thenReturn(mfaEnabled);
        when(rs.getTimestamp("mfa_confirmed_at")).thenReturn(confirmedAt);
        when(rs.getTimestamp("locked_until")).thenReturn(lockedUntil);
        when(jdbc.queryForObject(anyString(), any(RowMapper.class), eq(username)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    return mapper.mapRow(rs, 0);
                });
    }
}
