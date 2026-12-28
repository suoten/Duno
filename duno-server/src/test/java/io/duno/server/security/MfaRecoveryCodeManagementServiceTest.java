package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaRecoveryCodeManagementServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaLoginChallengeService challenges = mock(MfaLoginChallengeService.class);
    private final MfaRecoveryCodeService recoveryCodes = mock(MfaRecoveryCodeService.class);
    private final MfaEnrollmentService enrollment = mock(MfaEnrollmentService.class);
    private final MfaRecoveryCodeManagementService service =
            new MfaRecoveryCodeManagementService(jdbc, challenges, recoveryCodes, enrollment);

    @Test
    void rotationRequiresFreshFactorAndReplacesCodesForAuthenticatedAccount() {
        when(jdbc.queryForObject(contains("mfa_enabled = TRUE"), eq(Long.class), eq("alice")))
                .thenReturn(73L);
        when(challenges.verify(73L, "123456")).thenReturn(true);
        java.util.List<String> issued = java.util.List.of("A".repeat(32), "B".repeat(32));
        when(recoveryCodes.rotate(73L)).thenReturn(issued);

        assertEquals(issued, service.rotate("alice", "123456"));

        verify(challenges).verify(73L, "123456");
        verify(recoveryCodes).rotate(73L);
        verify(challenges).recordSuccessfulFactorUse(73L);
    }

    @Test
    void invalidFactorCannotRotateOrResetThrottle() {
        when(jdbc.queryForObject(contains("mfa_enabled = TRUE"), eq(Long.class), eq("alice")))
                .thenReturn(73L);
        when(challenges.verify(73L, "000000")).thenReturn(false);

        assertThrows(IllegalArgumentException.class, () -> service.rotate("alice", "000000"));

        verify(challenges).verify(73L, "000000");
        verifyNoInteractions(recoveryCodes);
        verify(challenges, never()).recordSuccessfulFactorUse(anyLong());
    }

    @Test
    void inactiveMfaAccountIsRejectedBeforeFactorVerification() {
        when(jdbc.queryForObject(contains("mfa_enabled = TRUE"), eq(Long.class), eq("alice")))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        assertThrows(IllegalStateException.class, () -> service.rotate("alice", "123456"));

        verifyNoInteractions(challenges, recoveryCodes);
    }

    @Test
    void lostAuthenticatorCanBeResetWithUnusedRecoveryProofAndFreshEnrollmentStarts() {
        when(jdbc.queryForObject(contains("mfa_enabled = TRUE"), eq(Long.class), eq("alice")))
                .thenReturn(73L);
        when(challenges.verify(73L, "A".repeat(32))).thenReturn(true);
        when(jdbc.update(contains("SET mfa_enabled = FALSE"), eq(73L))).thenReturn(1);
        when(enrollment.begin("alice")).thenReturn(
                new MfaEnrollmentService.Enrollment("NEWSECRET", "otpauth://new", java.time.Instant.now()));

        var result = service.resetAuthenticator("alice", "A".repeat(32));

        assertEquals("NEWSECRET", result.secret());
        verify(recoveryCodes).revokeAll(73L);
        verify(challenges).recordSuccessfulFactorUse(73L);
        verify(enrollment).begin("alice");
        verify(jdbc).update(contains("MFA_AUTHENTICATOR_RESET"), eq(73L), eq(73L));
    }

    @Test
    void invalidFactorCannotResetAuthenticatorOrRevokeRecoveryCodes() {
        when(jdbc.queryForObject(contains("mfa_enabled = TRUE"), eq(Long.class), eq("alice")))
                .thenReturn(73L);
        when(challenges.verify(73L, "bad")).thenReturn(false);

        assertThrows(IllegalArgumentException.class, () -> service.resetAuthenticator("alice", "bad"));

        verifyNoInteractions(recoveryCodes, enrollment);
        verify(jdbc, never()).update(contains("SET mfa_enabled = FALSE"), anyLong());
    }

    @Test
    void authenticatorResetRunsInsideOneTransaction() throws Exception {
        assertNotNull(MfaRecoveryCodeManagementService.class
                .getMethod("resetAuthenticator", String.class, String.class)
                .getAnnotation(Transactional.class));
    }

    @Test
    void rotationRunsInsideOneTransaction() throws Exception {
        assertNotNull(MfaRecoveryCodeManagementService.class
                .getMethod("rotate", String.class, String.class)
                .getAnnotation(Transactional.class));
    }
}
