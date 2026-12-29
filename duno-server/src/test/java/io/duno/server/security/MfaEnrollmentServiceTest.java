package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import org.springframework.jdbc.core.RowMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaEnrollmentServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final TotpService totp = new TotpService();
    private final MfaSecretEncryptionService encryption = mock(MfaSecretEncryptionService.class);
    private final MfaEnrollmentAttemptService attempts = mock(MfaEnrollmentAttemptService.class);
    private final MfaRecoveryCodeService recoveryCodes = mock(MfaRecoveryCodeService.class);
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
    private final MfaEnrollmentService service =
            new MfaEnrollmentService(jdbc, totp, encryption, attempts, recoveryCodes, clock);

    @Test
    void beginStoresEncryptedPendingSeedAndReturnsTenMinuteExpiry() {
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, null, null, null));
        when(encryption.encrypt(anyString())).thenReturn("v1.encrypted");
        when(jdbc.update(contains("SET mfa_secret_ciphertext = NULL"), eq("v1.encrypted"),
                any(java.sql.Timestamp.class), eq(12L))).thenReturn(1);

        MfaEnrollmentService.Enrollment result = service.begin("alice");
        assertTrue(result.secret().matches("[A-Z2-7]{32}"));
        assertTrue(result.provisioningUri().startsWith("otpauth://totp/Duno:alice?"));
        assertEquals(clock.instant().plusSeconds(600), result.expiresAt());
        verify(jdbc).update(contains("SET mfa_secret_ciphertext = NULL"), eq("v1.encrypted"),
                any(java.sql.Timestamp.class), eq(12L));
        verify(jdbc).update(contains("MFA_ENROLLMENT_STARTED"), eq(12L), eq(12L), any(java.sql.Timestamp.class), eq(false));
    }

    @Test
    void confirmMovesPendingSecretToActiveColumnAndLeavesMfaDisabled() {
        String secret = totp.generateSecret();
        String ciphertext = "v1.pending";
        String code = totp.codeAt(secret, clock.instant(), 6);
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, null, ciphertext, clock.instant().plusSeconds(600)));
        when(encryption.decrypt(ciphertext)).thenReturn(secret);
        when(jdbc.update(contains("SET mfa_secret_ciphertext = mfa_pending_secret_ciphertext"),
                anyLong(), eq(12L), eq(ciphertext))).thenReturn(1);

        assertDoesNotThrow(() -> service.confirm("alice", code));
        verify(attempts).reserveAttempt(12L);
        verify(attempts).recordSuccess(12L);
        verify(jdbc).update(contains("mfa_enabled = FALSE"), anyLong(), eq(12L), eq(ciphertext));
        verify(jdbc).update(contains("MFA_ENROLLMENT_CONFIRMED"), eq(12L), eq(12L));
    }

    @Test
    void rejectsExpiredEnrollmentWithoutDecryptingOrUpdating() {
        String ciphertext = "v1.pending";
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, null, ciphertext, clock.instant().minusSeconds(1)));
        assertThrows(IllegalStateException.class, () -> service.confirm("alice", "123456"));
        verify(encryption, never()).decrypt(anyString());
        verify(jdbc, never()).update(contains("SET mfa_secret_ciphertext = mfa_pending_secret_ciphertext"),
                anyLong(), anyLong(), anyString());
    }

    @Test
    void rejectsInvalidCodeWithoutChangingEnrollment() {
        String ciphertext = "v1.pending";
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, null, ciphertext, clock.instant().plusSeconds(600)));
        when(encryption.decrypt(ciphertext)).thenReturn(totp.generateSecret());
        assertThrows(IllegalArgumentException.class, () -> service.confirm("alice", "000000"));
        verify(attempts).reserveAttempt(12L);
        verify(attempts).recordFailure(12L);
        verify(jdbc, never()).update(contains("SET mfa_secret_ciphertext = mfa_pending_secret_ciphertext"),
                anyLong(), anyLong(), anyString());
    }

    @Test
    void rejectsAlreadyEnabledAccountAtEnrollmentStart() {
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, true, null, "v1.pending", null));
        assertThrows(IllegalStateException.class, () -> service.begin("alice"));
        verify(encryption, never()).encrypt(anyString());
    }

    @Test
    void statusDistinguishesPendingConfirmedAndEnabledStates() {
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, clock.instant(), null, null));

        MfaEnrollmentService.MfaStatus status = service.status("alice");

        assertFalse(status.enabled());
        assertTrue(status.confirmed());
        assertFalse(status.pending());
        assertNull(status.pendingExpiresAt());
    }

    @Test
    void activationConsumesFreshTotpEnablesMfaAndIssuesRecoveryCodes() {
        String secret = totp.generateSecret();
        String ciphertext = "v1.active";
        String code = totp.codeAt(secret, clock.instant(), 6);
        var activeAccount = new MfaEnrollmentService.Account(
                12L, "ACTIVE", false, clock.instant(), ciphertext, null, null);
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(activeAccount);
        when(encryption.decrypt(ciphertext)).thenReturn(secret);
        when(jdbc.update(contains("SET mfa_enabled = TRUE"), anyLong(), eq(12L), eq(ciphertext), anyLong()))
                .thenReturn(1);
        when(recoveryCodes.rotate(12L)).thenReturn(java.util.List.of("A".repeat(32), "B".repeat(32)));

        var result = service.activate("alice", code);

        assertEquals(2, result.size());
        verify(attempts).reserveAttempt(12L);
        verify(attempts).recordSuccess(12L);
        verify(recoveryCodes).rotate(12L);
        verify(jdbc).update(contains("MFA_ENABLED"), eq(12L), eq(12L));
    }

    @Test
    void invalidActivationCodeRecordsFailureWithoutEnablingMfa() {
        String secret = totp.generateSecret();
        String ciphertext = "v1.active";
        String wrongCode = totp.codeAt(secret, clock.instant().minusSeconds(3600), 6);
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(new MfaEnrollmentService.Account(
                        12L, "ACTIVE", false, clock.instant(), ciphertext, null, null));
        when(encryption.decrypt(ciphertext)).thenReturn(secret);

        assertThrows(IllegalArgumentException.class, () -> service.activate("alice", wrongCode));

        verify(attempts).reserveAttempt(12L);
        verify(attempts).recordFailure(12L);
        verify(jdbc, never()).update(contains("SET mfa_enabled = TRUE"),
                anyLong(), anyLong(), anyString(), anyLong());
        verifyNoInteractions(recoveryCodes);
    }

    @Test
    void activationCannotReuseTheTotpStepAlreadyConsumedDuringEnrollmentConfirmation() {
        String secret = totp.generateSecret();
        String ciphertext = "v1.active";
        String sameStepCode = totp.codeAt(secret, clock.instant(), 6);
        when(jdbc.queryForObject(contains("WHERE username = ?"), any(RowMapper.class), eq("alice")))
                .thenReturn(new MfaEnrollmentService.Account(
                        12L, "ACTIVE", false, clock.instant(), ciphertext, null, null));
        when(encryption.decrypt(ciphertext)).thenReturn(secret);
        when(jdbc.update(contains("SET mfa_enabled = TRUE"), anyLong(), eq(12L), eq(ciphertext), anyLong()))
                .thenReturn(0);

        assertThrows(IllegalArgumentException.class, () -> service.activate("alice", sameStepCode));

        verify(attempts).reserveAttempt(12L);
        verify(attempts).recordFailure(12L);
        verifyNoInteractions(recoveryCodes);
    }

    @Test
    void canRestartConfirmedButInactiveEnrollmentWithANewSecret() {
        when(jdbc.queryForObject(contains("FOR UPDATE"), any(RowMapper.class), eq("alice")))
                .thenReturn(account(12L, false, clock.instant(), "v1.pending", clock.instant().plusSeconds(600)));
        when(encryption.encrypt(anyString())).thenReturn("v1.replacement");
        when(jdbc.update(contains("SET mfa_secret_ciphertext = NULL"),
                eq("v1.replacement"), any(Timestamp.class), eq(12L))).thenReturn(1);

        MfaEnrollmentService.Enrollment restarted = service.begin("alice");

        assertFalse(restarted.secret().isBlank());
        verify(encryption).encrypt(restarted.secret());
        verify(jdbc).update(contains("mfa_confirmed_at = NULL"), eq("v1.replacement"),
                any(Timestamp.class), eq(12L));
        verify(jdbc).update(contains("'restarted', ?"), eq(12L), eq(12L), any(Timestamp.class), eq(true));
    }

    private static MfaEnrollmentService.Account account(long id, boolean enabled, Instant confirmedAt,
                                                          String ciphertext, Instant expiresAt) {
        return new MfaEnrollmentService.Account(id, "ACTIVE", enabled, confirmedAt, null, ciphertext, expiresAt);
    }
}
