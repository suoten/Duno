package io.duno.server.navigation;

import io.duno.server.identity.PermissionAuthorizationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PageRegistryServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final PageRegistryService service = new PageRegistryService(jdbc, authorization);

    @Test
    void rejectsExternalAndTraversalRoutesBeforeWriting() {
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PageRegistryService.PageWrite("reports", "https://evil.example/app", "overview", "报表")));
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PageRegistryService.PageWrite("reports", "/app/%2e%2e/admin", "overview", "报表")));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void rejectsComponentsThatAreNotBundledInTheAllowlist() {
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new PageRegistryService.PageWrite("reports", "/app/reports", "remote-script", "报表")));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void refusesToDisablePageReferencedByAnActiveMenu() {
        when(jdbc.queryForObject(contains("SELECT COUNT(*) FROM duno_menu_item"),
                eq(Integer.class), eq("overview"))).thenReturn(1);

        assertThrows(IllegalArgumentException.class,
                () -> service.changeStatus("overview", 0, "DISABLED"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void rejectsUnknownStatus() {
        assertThrows(IllegalArgumentException.class,
                () -> service.changeStatus("overview", 0, "PENDING"));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
