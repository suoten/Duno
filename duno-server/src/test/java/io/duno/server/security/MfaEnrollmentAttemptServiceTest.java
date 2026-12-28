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

class MfaEnrollmentAttemptServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaEnrollmentAttemptService service = new MfaEnrollmentAttemptService(jdbc);

    @Test
    void reservesAttemptAtomicallyBeforeCodeVerification() {
        when(jdbc.update(contains("UPDATE duno_mfa_enrollment_attempt"), eq(7L), eq(5))).thenReturn(1);
        service.reserveAttempt(7L);
        verify(jdbc).update(contains("ON CONFLICT (user_id) DO NOTHING"), eq(7L));
        verify(jdbc).update(contains("failed_attempts < ?"), eq(7L), eq(5));
    }

    @Test
    void rejectsAndLocksWhenAttemptBudgetIsExhausted() {
        when(jdbc.update(contains("UPDATE duno_mfa_enrollment_attempt"), eq(7L), eq(5))).thenReturn(0);
        assertThrows(MfaEnrollmentRateLimitException.class, () -> service.reserveAttempt(7L));
        verify(jdbc, never()).update(contains("SET locked_until = COALESCE"), any(), any());
    }

    @Test
    void recordsFailureAndAuditAfterInvalidCode() {
        service.recordFailure(7L);
        verify(jdbc).update(contains("failed_attempts >= ?"), eq(5), eq(7L));
        verify(jdbc).update(contains("MFA_ENROLLMENT_FAILED"), eq(7L), eq(7L));
    }

    @Test
    void onlyFailureReservationAndFailureRecordingUseIndependentTransactions() throws Exception {
        Transactional reserve = MfaEnrollmentAttemptService.class
                .getMethod("reserveAttempt", long.class).getAnnotation(Transactional.class);
        Transactional failure = MfaEnrollmentAttemptService.class
                .getMethod("recordFailure", long.class).getAnnotation(Transactional.class);
        Transactional success = MfaEnrollmentAttemptService.class
                .getMethod("recordSuccess", long.class).getAnnotation(Transactional.class);

        assertNotNull(reserve);
        assertNotNull(failure);
        assertNotNull(success);
        assertEquals(Propagation.REQUIRES_NEW, reserve.propagation());
        assertEquals(Propagation.REQUIRES_NEW, failure.propagation());
        assertEquals(Propagation.REQUIRED, success.propagation());
    }

    @Test
    void resetsFailureWindowAfterSuccessfulConfirmation() {
        service.recordSuccess(7L);
        verify(jdbc).update(contains("failed_attempts = 0"), eq(7L));
    }
}
