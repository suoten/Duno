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
        public static final String MENU_READ = "security.menu.read";
        public static final String MENU_MANAGE = "security.menu.manage";

        private Security() {
        }
    }

    public static final class Developer {
        public static final String MODEL_READ = "developer.model.read";
        public static final String MODEL_MANAGE = "developer.model.manage";

        private Developer() {
        }
    }

    public static final class DataModel {
        public enum Action {
            READ, CREATE, UPDATE, DELETE
        }

        private DataModel() {
        }

        public static String fieldReadPermissionCode(String modelCode, String fieldCode) {
            return fieldPermissionCode(modelCode, fieldCode, "read");
        }

        public static String fieldWritePermissionCode(String modelCode, String fieldCode) {
            return fieldPermissionCode(modelCode, fieldCode, "write");
        }

        private static String fieldPermissionCode(String modelCode, String fieldCode, String action) {
            if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")
                    || fieldCode == null || !fieldCode.matches("[a-z][a-z0-9_]{0,62}")) {
                throw new IllegalArgumentException("数据模型或字段编码无效");
            }
            String fieldToken = fieldCode.substring(0, Math.min(24, fieldCode.length()))
                    + "_" + md5Prefix(modelCode + ":" + fieldCode);
            return "data." + modelCode + ".field." + fieldToken + "." + action;
        }

        private static String md5Prefix(String value) {
            try {
                byte[] digest = java.security.MessageDigest.getInstance("MD5")
                        .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return java.util.HexFormat.of().formatHex(digest).substring(0, 12);
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("MD5 不可用", impossible);
            }
        }

        public static String permissionCode(String modelCode, Action action) {
            if (modelCode == null || !modelCode.matches("[a-z][a-z0-9_]{1,62}")) {
                throw new IllegalArgumentException("数据模型编码无效");
            }
            if (action == null) {
                throw new IllegalArgumentException("数据模型操作不能为空");
            }
            return "data." + modelCode + "." + action.name().toLowerCase(java.util.Locale.ROOT);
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
