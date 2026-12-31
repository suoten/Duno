package io.duno.server.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserDataScopeServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final UserDataScopeService service = new UserDataScopeService(jdbc, authorization);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void combinesActiveRoleScopesAsUnion() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("alice")))
                .thenReturn(7L);
        when(jdbc.queryForObject(contains("SELECT department_id"), eq(Long.class), eq(7L)))
                .thenReturn(20L);
        when(jdbc.queryForMap(anyString(), eq(7L))).thenReturn(java.util.Map.of(
                "can_all", false, "can_department", true, "can_department_tree", true));

        UserDataScopeService.UserScope scope = service.currentUserScope();

        assertEquals(7L, scope.actorId());
        assertEquals(20L, scope.departmentId());
        assertFalse(scope.all());
        assertTrue(scope.department());
        assertTrue(scope.departmentTree());
        verify(jdbc).queryForMap(anyString(), eq(7L));
    }

    @Test
    void departmentTreeTraversalUsesCycleSafeRecursiveUnion() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("alice")))
                .thenReturn(7L);
        when(jdbc.queryForObject(contains("SELECT department_id"), eq(Long.class), eq(7L)))
                .thenReturn(20L);
        when(jdbc.queryForMap(anyString(), eq(7L))).thenReturn(java.util.Map.of(
                "can_all", false, "can_department", false, "can_department_tree", true));
        when(jdbc.queryForObject(contains("WITH RECURSIVE actor_department_tree"),
                eq(Integer.class), eq(20L), eq(30L))).thenReturn(1);

        service.requireDepartmentWithinCurrentScope(30L);

        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Integer.class), eq(20L), eq(30L));
        assertTrue(sql.getValue().contains("\\n                        UNION\\n"));
        assertFalse(sql.getValue().contains("UNION ALL"));
    }

    @Test
    void departmentTreeScopeRejectsDepartmentsOutsideTheVisibleSubtree() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()));
        when(jdbc.queryForObject(contains("SELECT id FROM duno_user"), eq(Long.class), eq("alice")))
                .thenReturn(7L);
        when(jdbc.queryForObject(contains("SELECT department_id"), eq(Long.class), eq(7L)))
                .thenReturn(20L);
        when(jdbc.queryForMap(anyString(), eq(7L))).thenReturn(java.util.Map.of(
                "can_all", false, "can_department", false, "can_department_tree", true));
        when(jdbc.queryForObject(contains("WITH RECURSIVE actor_department_tree"),
                eq(Integer.class), eq(20L), eq(99L))).thenReturn(0);

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.requireDepartmentWithinCurrentScope(99L));
    }

    @Test
    void rejectsAnonymousIdentityBeforeReadingScope() {
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("test", "anonymousUser",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));

        assertThrows(IdentityAccessDeniedException.class, service::currentUserScope);
        verifyNoInteractions(jdbc);
    }
}
