package io.duno.server.identity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
        when(jdbc.queryForObject(anyString(), eq(Long.class), anyLong())).thenReturn(42L);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class)))
                .thenAnswer(invocation -> invocation.<String>getArgument(0).contains("FROM duno_user u")
                        ? java.util.List.of("sec_admin") : java.util.List.of());
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("sys_admin"))).thenReturn(7L);

        assertDoesNotThrow(() -> service.assign(10L, 42L, "sys_admin"));

        verify(jdbc).update(contains("INSERT INTO duno_user_role"), eq(42L), eq(7L), eq(10L));
    }

    @Test
    void rejectsActorWithoutActiveSecurityAdministratorRole() {
        doReturn(java.util.List.of()).when(jdbc).queryForList(anyString(), eq(String.class), any(Object[].class));

        org.junit.jupiter.api.Assertions.assertThrows(IdentityAccessDeniedException.class,
                () -> service.assign(10L, 42L, "sys_admin"));
        verify(jdbc, never()).update(anyString(), any(), any(), any());
    }
}
