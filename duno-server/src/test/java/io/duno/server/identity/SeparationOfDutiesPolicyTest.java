package io.duno.server.identity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SeparationOfDutiesPolicyTest {
    private final SeparationOfDutiesPolicy policy = new SeparationOfDutiesPolicy();

    @Test
    void acceptsSinglePrivilegedRole() {
        assertEquals(1, policy.validateExclusiveRoles(List.of("sys_admin")).size());
    }

    @Test
    void rejectsMultiplePrivilegedRoles() {
        assertThrows(SeparationOfDutiesViolationException.class,
                () -> policy.validateExclusiveRoles(List.of("sys_admin", "audit_admin")));
    }

    @Test
    void rejectsChangingExistingPrivilegedRole() {
        assertThrows(SeparationOfDutiesViolationException.class,
                () -> policy.assertCanAssign("user-1", List.of("sec_admin"), "sys_admin"));
    }

    @Test
    void rejectsUnknownRequestedRole() {
        assertThrows(IllegalArgumentException.class,
                () -> policy.assertCanAssign("user-1", List.of(), "root"));
    }
}
