package io.duno.server.identity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PrivilegedRoleAssignmentServiceTest {
    private JdbcTemplate jdbc;
    private PrivilegedRoleAssignmentService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new PrivilegedRoleAssignmentService(
                jdbc, new SeparationOfDutiesPolicy(), transactionManager);
    }

    @Test
    void assignsPrivilegedRoleWhenTargetHasNoConflictingRole() {
        stubSuccessfulAssignmentLookups();

        assertDoesNotThrow(() -> service.assign(10L, 42L, "sys_admin"));

        verify(jdbc).update(contains("INSERT INTO duno_user_role"), eq(42L), eq(7L), eq(10L));
    }

    @Test
    void rejectsActorWithoutActiveSecurityAdministratorRole() {
        doAnswer(invocation -> 0)
                .when(jdbc).queryForObject(contains("COUNT(*)"), eq(Integer.class), any(Object[].class));

        assertThrows(IdentityAccessDeniedException.class,
                () -> service.assign(10L, 42L, "sys_admin"));
        verify(jdbc, never()).update(anyString(), any(), any(), any());
        verify(jdbc, never()).queryForObject(contains("FOR UPDATE"), eq(Long.class), any(Object[].class));
    }

    @Test
    void repeatedAssignmentOfSamePrivilegedRoleIsIdempotent() {
        doAnswer(invocation -> 1)
                .when(jdbc).queryForObject(contains("COUNT(*)"), eq(Integer.class), any(Object[].class));
        doAnswer(invocation -> 42L)
                .when(jdbc).queryForObject(contains("FOR UPDATE"), eq(Long.class), any(Object[].class));
        doReturn(java.util.List.of("sys_admin"))
                .when(jdbc).queryForList(contains("ORDER BY r.role_code"), eq(String.class), any(Object[].class));

        assertDoesNotThrow(() -> service.assign(10L, 42L, "sys_admin"));

        verify(jdbc, never()).update(contains("INSERT INTO duno_user_role"), any(), any(), any());
        verify(jdbc, never()).queryForObject(contains("privileged_sod"), eq(Long.class), any(Object[].class));
    }

    private void stubSuccessfulAssignmentLookups() {
        doAnswer(invocation -> 1)
                .when(jdbc).queryForObject(contains("COUNT(*)"), eq(Integer.class), any(Object[].class));
        doAnswer(invocation -> 42L)
                .when(jdbc).queryForObject(contains("FOR UPDATE"), eq(Long.class), any(Object[].class));
        doAnswer(invocation -> 7L)
                .when(jdbc).queryForObject(contains("privileged_sod"), eq(Long.class), any(Object[].class));
    }
}
