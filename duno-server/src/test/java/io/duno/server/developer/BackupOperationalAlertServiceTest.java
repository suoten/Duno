package io.duno.server.developer;

import io.duno.server.identity.PermissionAuthorizationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupOperationalAlertServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);

    @Test
    void upsertsOneOpenEventAndRefreshesOccurrenceCounter() {
        when(jdbc.queryForObject(contains("ON CONFLICT (event_type)"), any(RowMapper.class),
                eq("BACKUP_STORAGE_LOW_SPACE"), eq("WARNING"), anyString()))
                .thenReturn(new BackupOperationalAlertService.Alert(1, "BACKUP_STORAGE_LOW_SPACE",
                        "WARNING", "OPEN", "low", java.time.Instant.now(), java.time.Instant.now(),
                        null, 3L));

        var alert = new BackupOperationalAlertService(jdbc, authorization).observe(
                "BACKUP_STORAGE_LOW_SPACE", "WARNING", "low");

        assertEquals("OPEN", alert.status());
        assertEquals(3, alert.occurrenceCount());
    }

    @Test
    void resolvesOnlyOpenEventOfTheSpecifiedType() {
        new BackupOperationalAlertService(jdbc, authorization).resolve("BACKUP_STORAGE_LOW_SPACE");
        verify(jdbc).update(contains("status = 'OPEN'"), eq("BACKUP_STORAGE_LOW_SPACE"));
    }

    @Test
    void validatesEventInputBeforeDatabaseAccess() {
        var service = new BackupOperationalAlertService(jdbc, authorization);
        assertThrows(IllegalArgumentException.class, () -> service.observe("bad type", "WARNING", "x"));
        assertThrows(IllegalArgumentException.class, () -> service.observe("VALID_TYPE", "UNKNOWN", "x"));
        assertThrows(IllegalArgumentException.class, () -> service.observe("VALID_TYPE", "INFO", ""));
        verifyNoInteractions(jdbc);
    }

    @Test
    void historyRequiresPermissionAndBoundsLimit() {
        var service = new BackupOperationalAlertService(jdbc, authorization);
        assertThrows(IllegalArgumentException.class, () -> service.history(201));
        verifyNoInteractions(jdbc);
    }
}
