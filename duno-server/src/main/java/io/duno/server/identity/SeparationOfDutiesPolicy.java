package io.duno.server.identity;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

@Component
public class SeparationOfDutiesPolicy {
    public Set<PrivilegedRole> validateExclusiveRoles(Collection<String> roleCodes) {
        EnumSet<PrivilegedRole> roles = EnumSet.noneOf(PrivilegedRole.class);
        for (String code : roleCodes) {
            PrivilegedRole.fromCode(code).ifPresent(roles::add);
        }
        if (roles.size() > 1) {
            throw new SeparationOfDutiesViolationException("同一用户不能同时拥有多个三员分立角色");
        }
        return Set.copyOf(roles);
    }

    public void assertCanAssign(String targetUserId, Collection<String> existingRoleCodes,
                                String requestedRoleCode) {
        PrivilegedRole requested = PrivilegedRole.fromCode(requestedRoleCode)
                .orElseThrow(() -> new IllegalArgumentException("未知的三员分立角色"));
        Set<PrivilegedRole> existing = validateExclusiveRoles(existingRoleCodes);
        if (!existing.isEmpty() && !existing.contains(requested)) {
            throw new SeparationOfDutiesViolationException("目标用户已拥有其他三员分立角色，拒绝本次分配");
        }
    }
}
