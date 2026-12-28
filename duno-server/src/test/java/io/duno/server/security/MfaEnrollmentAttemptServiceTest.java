package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaEnrollmentAttemptServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaEnrollmentAttemptService service = new MfaEnrollmentAttemptService(jdbc);

    @Test
    void allowsConfirmationWhenNoActiveLockExists() {
        when(jdbc.queryForObject(contains("locked_until > CURRENT_TIMESTAMP"), eq(Boolean.class), eq(7L)))
                .thenReturn(false);
        service.assertAllowed(7L);
    }

    @Test
    void blocksConfirmationWhileAccountIsLocked() {
        when(jdbc.queryForObject(contains("locked_until > CURRENT_TIMESTAMP"), eq(Boolean.class), eq(7L)))
                .thenReturn(true);
        assertThrows(MfaEnrollmentRateLimitException.class, () -> service.assertAllowed(7L));
    }

    @Test
    void recordsFailuresWithDatabaseWindowAndFiveAttemptThreshold() {
        service.recordFailure(7L);
        verify(jdbc).update(argThat(sql -> sql.contains("ON CONFLICT (user_id) DO UPDATE")
                && sql.contains("INTERVAL '15 minutes'")), eq(7L), eq(5), eq(5));
    }

    @Test
    void recordsFailedEnrollmentInIndependentSecurityAudit() {
        service.recordFailure(7L);
        verify(jdbc).update(contains("MFA_ENROLLMENT_FAILED"), eq(7L), eq(7L));
    }

    @Test
    void resetsFailureWindowAfterSuccessfulConfirmation() {
        service.recordSuccess(7L);
        verify(jdbc).update(contains("failed_attempts = 0"), eq(7L));
    }
}
