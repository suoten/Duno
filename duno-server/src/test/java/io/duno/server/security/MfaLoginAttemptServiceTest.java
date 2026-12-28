package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaLoginAttemptServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaLoginAttemptService service = new MfaLoginAttemptService(jdbc);

    @Test
    void reservesChallengeAttemptAtomically() {
        when(jdbc.update(contains("UPDATE duno_mfa_login_attempt"), eq(7L), eq(5))).thenReturn(1);
        service.reserveAttempt(7L);
        verify(jdbc).update(contains("ON CONFLICT (user_id) DO NOTHING"), eq(7L));
        verify(jdbc).update(contains("failed_attempts < ?"), eq(7L), eq(5));
    }

    @Test
    void rejectsWhenChallengeBudgetIsExhaustedWithoutWritingRolledBackLockState() {
        when(jdbc.update(contains("UPDATE duno_mfa_login_attempt"), eq(7L), eq(5))).thenReturn(0);
        assertThrows(MfaLoginRateLimitException.class, () -> service.reserveAttempt(7L));
        verify(jdbc, never()).update(contains("SET locked_until = COALESCE"), any(), any());
    }

    @Test
    void recordsRejectedChallengeAndAuditEvent() {
        service.recordFailure(7L);
        verify(jdbc).update(contains("failed_attempts >= ?"), eq(5), eq(7L));
        verify(jdbc).update(contains("MFA_LOGIN_FAILED"), eq(7L), eq(7L));
    }

    @Test
    void clearsOnlyLoginChallengeThrottleAfterSuccess() {
        service.recordSuccess(7L);
        verify(jdbc).update(contains("failed_attempts = 0"), eq(7L));
    }

    @Test
    void reservationsAndFailuresCommitIndependentlyButSuccessJoinsLoginTransaction() throws Exception {
        Transactional reserve = MfaLoginAttemptService.class
                .getMethod("reserveAttempt", long.class).getAnnotation(Transactional.class);
        Transactional failure = MfaLoginAttemptService.class
                .getMethod("recordFailure", long.class).getAnnotation(Transactional.class);
        Transactional success = MfaLoginAttemptService.class
                .getMethod("recordSuccess", long.class).getAnnotation(Transactional.class);

        assertNotNull(reserve);
        assertNotNull(failure);
        assertNotNull(success);
        assertEquals(Propagation.REQUIRES_NEW, reserve.propagation());
        assertEquals(Propagation.REQUIRES_NEW, failure.propagation());
        assertEquals(Propagation.REQUIRED, success.propagation());
    }

    @Test
    void rejectsInvalidUserIdentifiersBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.reserveAttempt(0));
        assertThrows(IllegalArgumentException.class, () -> service.recordFailure(-1));
        assertThrows(IllegalArgumentException.class, () -> service.recordSuccess(0));
        verifyNoInteractions(jdbc);
    }
}
