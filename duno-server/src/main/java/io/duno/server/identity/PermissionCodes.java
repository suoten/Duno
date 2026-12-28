package io.duno.server.identity;

/**
 * Canonical permission identifiers used by the server-side authorization layer.
 *
 * <p>Keep these values aligned with the permission catalog seeded by Flyway.
 * Permission checks must still query current database grants; these constants
 * are identifiers, not grants or a replacement for authorization.</p>
 */
public final class PermissionCodes {
    private PermissionCodes() {
    }

    public static final class Identity {
        public static final String USER_READ = "identity.user.read";
        public static final String USER_MANAGE = "identity.user.manage";
        public static final String USER_UNLOCK = "identity.user.unlock";
        public static final String DEPARTMENT_READ = "identity.department.read";
        public static final String DEPARTMENT_MANAGE = "identity.department.manage";
        public static final String POSITION_READ = "identity.position.read";
        public static final String POSITION_MANAGE = "identity.position.manage";

        private Identity() {
        }
    }

    public static final class Security {
        public static final String ROLE_READ = "security.role.read";
        public static final String ROLE_MANAGE = "security.role.manage";
        public static final String PERMISSION_MANAGE = "security.permission.manage";

        private Security() {
        }
    }

    public static final class Developer {
        public static final String MODEL_READ = "developer.model.read";
        public static final String MODEL_MANAGE = "developer.model.manage";

        private Developer() {
        }
    }

    public static final class Audit {
        public static final String EVENT_READ = "audit.event.read";
        public static final String EVENT_EXPORT = "audit.event.export";
        public static final String CHAIN_VERIFY = "audit.chain.verify";

        private Audit() {
        }
    }
}
