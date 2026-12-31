package io.duno.server.audit;

import io.duno.server.audit.AuditEventExportService.AuditRow;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuditEventExportServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService dataScopes = mock(UserDataScopeService.class);
    private final AuditEventExportService service = new AuditEventExportService(jdbc, authorization, dataScopes);

    @BeforeEach
    void grantAllScopeForExistingAuditTests() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, true, false, false));
    }

    @Test
    void requiresDedicatedExportPermissionBeforeReadingAuditData() {
        doThrow(new IdentityAccessDeniedException("denied")).when(authorization)
                .requireCurrentUserPermission(PermissionCodes.Audit.EVENT_EXPORT);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.exportCsv(null, null, null, null, null));
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsInvalidDateRangeBeforeQueryingDatabase() {
        Instant from = Instant.parse("2026-12-28T12:00:00Z");
        Instant to = Instant.parse("2026-12-28T11:00:00Z");

        assertThrows(IllegalArgumentException.class,
                () -> service.exportCsv(null, null, null, from, to));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.EVENT_EXPORT);
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsOverlongFiltersBeforeQueryingDatabase() {
        assertThrows(IllegalArgumentException.class,
                () -> service.exportCsv("x".repeat(81), null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.exportCsv(null, "x".repeat(65), null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.exportCsv(null, null, "x".repeat(65), null, null));
        verifyNoInteractions(jdbc);
    }

    @Test
    void csvEscapesQuotesAndNeutralizesSpreadsheetFormulas() {
        String csv = AuditEventExportService.renderCsv(List.of(new AuditRow(
                7L, "USER_CREATED", 2L, "=HYPERLINK(\"https://evil.invalid\")", "Alice \"Admin\"",
                3L, "+SUM(1,1)", "Bob", "{\"note\":\"safe\"}",
                Instant.parse("2026-12-28T12:00:00Z"))));

        assertTrue(csv.startsWith("\uFEFF"));
        assertTrue(csv.contains("\"'=HYPERLINK(\"\"https://evil.invalid\"\")\""));
        assertTrue(csv.contains("\"Alice \"\"Admin\"\"\""));
        assertTrue(csv.contains("\"'+SUM(1,1)\""));
        assertTrue(csv.endsWith("\r\n"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void exportsUtf8CsvUsingTheRequestedFilters() {
        AuditRow row = new AuditRow(17L, "LOGIN_SUCCEEDED", 4L, "alice", "Alice",
                9L, "bob", "Bob", "{\"method\":\"PASSWORD\"}",
                Instant.parse("2026-12-28T12:00:00Z"));
        doReturn(List.of(row)).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));
        Instant from = Instant.parse("2026-12-28T00:00:00Z");
        Instant to = Instant.parse("2026-12-28T23:59:59Z");

        byte[] exported = service.exportCsv(" LOGIN_SUCCEEDED ", " alice ", " ", from, to);
        String csv = new String(exported, java.nio.charset.StandardCharsets.UTF_8);

        assertTrue(csv.startsWith("\uFEFF"));
        assertTrue(csv.contains("LOGIN_SUCCEEDED"));
        assertTrue(csv.contains("alice"));
        assertTrue(csv.contains("bob"));
        assertTrue(csv.contains("{\"\"method\"\":\"\"PASSWORD\"\"}"));
        verify(authorization).requireCurrentUserPermission(PermissionCodes.Audit.EVENT_EXPORT);
        verify(jdbc).query(contains("LIMIT ?"), any(RowMapper.class), any(Object[].class));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void refusesExportsLargerThanTenThousandRows() {
        List<AuditRow> oversized = java.util.Collections.nCopies(
                AuditEventExportService.MAX_EXPORT_ROWS + 1,
                new AuditRow(1L, "LOGIN", null, null, null, null, null, null, "{}", Instant.EPOCH));
        doReturn(oversized).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));

        assertThrows(IllegalArgumentException.class,
                () -> service.exportCsv(null, null, null, null, null));
        verify(jdbc).query(anyString(), any(RowMapper.class),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(10001));
    }
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void appliesActorAndSubjectDataScopeToAuditCsvExport() {
        when(dataScopes.currentUserScope()).thenReturn(
                new UserDataScopeService.UserScope(7L, 20L, false, false, true));
        doReturn(List.of()).when(jdbc).query(anyString(), any(RowMapper.class), any(Object[].class));

        service.exportCsv(null, null, null, null, null);

        verify(jdbc).query(argThat((String sql) -> sql.contains("actor_department_tree")
                && sql.contains("e.actor_user_id IS NOT NULL") && sql.contains("e.subject_user_id IS NULL")),
                any(RowMapper.class), any(Object[].class));
        verify(dataScopes).currentUserScope();
    }

}
