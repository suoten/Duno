package io.duno.server.identity;

import java.util.Arrays;
import java.util.Optional;

public enum PrivilegedRole {
    SYS_ADMIN("sys_admin", "系统管理员"),
    SEC_ADMIN("sec_admin", "安全保密管理员"),
    AUDIT_ADMIN("audit_admin", "安全审计员");

    private final String code;
    private final String displayName;

    PrivilegedRole(String code, String displayName) {
        this.code = code;
        this.displayName = displayName;
    }

    public String code() { return code; }
    public String displayName() { return displayName; }

    public static Optional<PrivilegedRole> fromCode(String code) {
        return Arrays.stream(values()).filter(role -> role.code.equals(code)).findFirst();
    }
}
