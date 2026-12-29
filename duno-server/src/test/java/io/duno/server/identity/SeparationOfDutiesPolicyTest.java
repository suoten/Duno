package io.duno.server.identity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SeparationOfDutiesPolicyTest {
    private final SeparationOfDutiesPolicy policy = new SeparationOfDutiesPolicy();

    @Test
    void acceptsSinglePrivilegedRole() {
        assertEquals(Set.of(PrivilegedRole.SYS_ADMIN),
                policy.validateExclusiveRoles(List.of("sys_admin")));
    }

    @Test
    void rejectsMultiplePrivilegedRoles() {
        assertThrows(SeparationOfDutiesViolationException.class,
                () -> policy.validateExclusiveRoles(List.of("sys_admin", "audit_admin")));
    }

    @Test
    void allowsMultipleOrdinaryRolesWithoutTreatingThemAsPrivileged() {
        assertTrue(policy.validateExclusiveRoles(List.of("operator", "report_viewer")).isEmpty());
    }

    @Test
    void allowsOrdinaryRolesAlongsideOnePrivilegedRole() {
        assertEquals(Set.of(PrivilegedRole.SYS_ADMIN),
                policy.validateExclusiveRoles(List.of("operator", "report_viewer", "sys_admin")));
    }

    @Test
    void rejectsChangingExistingPrivilegedRole() {
        assertThrows(SeparationOfDutiesViolationException.class,
                () -> policy.assertCanAssign(List.of("sec_admin", "operator"), "sys_admin"));
    }

    @Test
    void rejectsUnknownRequestedRole() {
        assertThrows(IllegalArgumentException.class,
                () -> policy.assertCanAssign(List.of(), "root"));
    }
}
