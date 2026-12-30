package io.duno.server.developer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

class BackupOperationalAlertSlaSchedulerTest {
    private final BackupOperationalAlertSlaService sla = mock(BackupOperationalAlertSlaService.class);
    private final BackupOperationalAlertSlaScheduler scheduler = new BackupOperationalAlertSlaScheduler(sla);

    @Test
    void logsAndContinuesWhenNoAlertsAreOverdue() {
        when(sla.escalateOverdueAlerts()).thenReturn(0);
        assertDoesNotThrow(scheduler::escalateOverdueAlerts);
        verify(sla).escalateOverdueAlerts();
    }

    @Test
    void isolatesDatabaseFailureSoNextScheduledCycleCanRetry() {
        when(sla.escalateOverdueAlerts()).thenThrow(new IllegalStateException("database unavailable"));
        assertDoesNotThrow(scheduler::escalateOverdueAlerts);
        verify(sla).escalateOverdueAlerts();
    }
}
