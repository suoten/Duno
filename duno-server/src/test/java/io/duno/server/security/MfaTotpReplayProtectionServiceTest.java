package io.duno.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MfaTotpReplayProtectionServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final MfaTotpReplayProtectionService service = new MfaTotpReplayProtectionService(jdbc);

    @Test
    void consumesStepOnlyWhenAccountIsActiveAndMfaConfirmedAndStepIsNewer() {
        when(jdbc.update(contains("mfa_last_used_step = ?"), eq(120L), eq(7L), eq(120L))).thenReturn(1);
        assertTrue(service.consumeStep(7L, 120L));
        verify(jdbc).update(contains("mfa_enabled = TRUE"), eq(120L), eq(7L), eq(120L));
    }

    @Test
    void rejectsReplayAndConcurrentLoserWhenConditionalUpdateChangesNoRows() {
        when(jdbc.update(anyString(), anyLong(), anyLong(), anyLong())).thenReturn(0);
        assertFalse(service.consumeStep(7L, 120L));
    }

    @Test
    void rejectsInvalidIdentifiersAndStepsBeforeDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> service.consumeStep(0, 1));
        assertThrows(IllegalArgumentException.class, () -> service.consumeStep(7, -1));
        verifyNoInteractions(jdbc);
    }
}
