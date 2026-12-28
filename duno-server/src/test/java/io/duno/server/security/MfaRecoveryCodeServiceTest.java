package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaRecoveryCodeServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaRecoveryCodeService service = new MfaRecoveryCodeService(jdbc);

    @Test
    void issuesTenUniqueHighEntropyCodesAndStoresOnlyTheirDigests() {
        when(jdbc.queryForObject(contains("mfa_confirmed_at IS NOT NULL"), eq(Long.class), eq(8L)))
                .thenReturn(8L);
        List<String> codes = service.rotate(8L);
        assertEquals(10, codes.size());
        assertEquals(10, new HashSet<>(codes).size());
        assertTrue(codes.stream().allMatch(code -> code.matches("[A-Za-z0-9_-]{32}")));
        verify(jdbc, times(10)).update(contains("INSERT INTO duno_mfa_recovery_code"), eq(8L), argThat(
                digest -> digest instanceof String value && value.matches("[0-9a-f]{64}")));
        verify(jdbc).update(contains("MFA_RECOVERY_CODES_ROTATED"), eq(8L), eq(10));
    }

    @Test
    void refusesToIssueCodesUntilMfaIsEnabledAndConfirmed() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq(8L)))
                .thenThrow(new EmptyResultDataAccessException(1));
        assertThrows(IllegalStateException.class, () -> service.rotate(8L));
        verify(jdbc, never()).update(contains("INSERT INTO duno_mfa_recovery_code"), any(Object[].class));
    }

    @Test
    void consumesRecoveryCodeWithSingleConditionalUpdateAndAuditsSuccess() {
        String code = "Abcdefghijklmnopqrstuvwx12345678";
        when(jdbc.update(contains("SET used_at = CURRENT_TIMESTAMP"), eq(8L), anyString())).thenReturn(1);
        assertTrue(service.consume(8L, code));
        verify(jdbc).update(contains("used_at IS NULL AND revoked_at IS NULL"), eq(8L), argThat(
                digest -> digest instanceof String value && value.matches("[0-9a-f]{64}")));
        verify(jdbc).update(contains("MFA_RECOVERY_CODE_USED"), eq(8L));
    }

    @Test
    void rejectsMalformedCodesWithoutDatabaseAccess() {
        assertFalse(service.consume(8L, "not-a-recovery-code"));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidUserIdentifiers() {
        assertThrows(IllegalArgumentException.class, () -> service.rotate(0));
        assertThrows(IllegalArgumentException.class, () -> service.consume(0, "Abcdefghijklmnopqrstuvwx12345678"));
        verifyNoInteractions(jdbc);
    }
}
