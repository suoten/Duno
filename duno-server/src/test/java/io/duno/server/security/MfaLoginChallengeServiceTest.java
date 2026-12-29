package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaLoginChallengeServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaLoginAttemptService attempts = mock(MfaLoginAttemptService.class);
    private final MfaTotpReplayProtectionService replay = mock(MfaTotpReplayProtectionService.class);
    private final MfaRecoveryCodeService recovery = mock(MfaRecoveryCodeService.class);
    private final MfaSecretEncryptionService encryption = mock(MfaSecretEncryptionService.class);
    private final TotpService totp = mock(TotpService.class);
    private final MfaLoginChallengeService service =
            new MfaLoginChallengeService(jdbc, attempts, replay, recovery, encryption, totp);

    @Test
    void acceptsFreshTotpAndRecordsFactorVerification() {
        when(jdbc.queryForObject(contains("mfa_secret_ciphertext"), eq(String.class), eq(9L)))
                .thenReturn("encrypted-seed");
        when(encryption.decrypt("encrypted-seed")).thenReturn("BASE32SECRET");
        when(totp.matchingStep(eq("BASE32SECRET"), eq("123456"), any()))
                .thenReturn(OptionalLong.of(123L));
        when(replay.consumeStep(9L, 123L)).thenReturn(true);

        assertTrue(service.verify(9L, "123456"));

        verify(attempts).reserveAttempt(9L);
        verify(replay).consumeStep(9L, 123L);
        verify(recovery, never()).consume(anyLong(), anyString());
        verify(attempts, never()).recordSuccess(anyLong());
        verify(attempts, never()).recordFailure(anyLong());
        verify(jdbc).update(contains("MFA_FACTOR_VERIFIED"), eq(9L), eq(9L), eq("TOTP"));
        verify(jdbc, never()).update(contains("last_login_at"), anyLong());
    }

    @Test
    void rejectsReplayedTotpAndRecordsFailure() {
        when(jdbc.queryForObject(contains("mfa_secret_ciphertext"), eq(String.class), eq(9L)))
                .thenReturn("encrypted-seed");
        when(encryption.decrypt("encrypted-seed")).thenReturn("BASE32SECRET");
        when(totp.matchingStep(eq("BASE32SECRET"), eq("123456"), any()))
                .thenReturn(OptionalLong.of(123L));
        when(replay.consumeStep(9L, 123L)).thenReturn(false);

        assertFalse(service.verify(9L, "123456"));

        verify(attempts).recordFailure(9L);
        verify(attempts, never()).recordSuccess(anyLong());
    }

    @Test
    void acceptsRecoveryCodeThroughAtomicOneTimeConsumer() {
        when(recovery.consume(9L, "A".repeat(32))).thenReturn(true);

        assertTrue(service.verify(9L, "A".repeat(32)));

        verify(recovery).consume(9L, "A".repeat(32));
        verify(replay, never()).consumeStep(anyLong(), anyLong());
        verify(attempts, never()).recordSuccess(anyLong());
        verify(jdbc).update(contains("MFA_FACTOR_VERIFIED"), eq(9L), eq(9L), eq("RECOVERY_CODE"));
        verify(jdbc, never()).update(contains("last_login_at"), anyLong());
    }

    @Test
    void rejectsInvalidCodeAndRecordsFailure() {
        assertFalse(service.verify(9L, "not-a-code"));

        verify(attempts).reserveAttempt(9L);
        verify(attempts).recordFailure(9L);
        verify(attempts, never()).recordSuccess(anyLong());
        verifyNoInteractions(replay, recovery, encryption, totp);
    }

    @Test
    void rejectsWhenConfirmedMfaSecretIsUnavailable() {
        when(jdbc.queryForObject(contains("mfa_secret_ciphertext"), eq(String.class), eq(9L)))
                .thenThrow(new EmptyResultDataAccessException(1));

        assertFalse(service.verify(9L, "123456"));

        verify(attempts).recordFailure(9L);
        verify(replay, never()).consumeStep(anyLong(), anyLong());
    }

    @Test
    void rateLimitedChallengeStopsBeforeReadingOrVerifyingAnyFactor() {
        doThrow(new MfaLoginRateLimitException()).when(attempts).reserveAttempt(9L);

        assertThrows(MfaLoginRateLimitException.class, () -> service.verify(9L, "123456"));

        verify(attempts).reserveAttempt(9L);
        verify(attempts, never()).recordFailure(anyLong());
        verify(attempts, never()).recordSuccess(anyLong());
        verifyNoInteractions(jdbc, replay, recovery, encryption, totp);
    }

    @Test
    void rejectsInvalidUserIdentifierBeforeReservingAttempt() {
        assertThrows(IllegalArgumentException.class, () -> service.verify(0, "123456"));
        verifyNoInteractions(attempts);
    }
}
