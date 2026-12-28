package io.duno.verify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;

/**
 * Independent, read-only SHA-256 verifier for Duno's PostgreSQL audit chain.
 * The database supplies canonical JSONB text; this process computes SHA-256 itself.
 */
public final class AuditVerifyCli {
    private static final String GENESIS = "0".repeat(64);

    private AuditVerifyCli() { }

    public static void main(String[] args) {
        int exit = run(args);
        if (exit != 0) System.exit(exit);
    }

    static int run(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            usage();
            return 0;
        }
        String url = option(args, "--url");
        if (url == null || !url.startsWith("jdbc:postgresql:") || hasUnknownOrDuplicateOptions(args)) {
            usage("必须提供 PostgreSQL JDBC URL：--url jdbc:postgresql://host:5432/database");
            return 2;
        }
        String user = env("DUNO_DB_USER");
        String password = env("DUNO_DB_PASSWORD");
        if (user == null || password == null) {
            usage("请设置 DUNO_DB_USER 和 DUNO_DB_PASSWORD 环境变量");
            return 2;
        }

        long checked = 0;
        long expectedPosition = 1;
        String previousHash = GENESIS;
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("""
                    SELECT chain_position, previous_hash, event_hash,
                           jsonb_build_object(
                               'id', id,
                               'eventType', event_type,
                               'actorUserId', actor_user_id,
                               'subjectUserId', subject_user_id,
                               'detail', detail_json,
                               'occurredAt', to_char(occurred_at AT TIME ZONE 'UTC',
                                                     'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                               'previousHash', previous_hash
                           )::text AS canonical_payload
                      FROM duno_security_event
                     ORDER BY chain_position ASC
                    """)) {
                while (rows.next()) {
                    checked++;
                    long position = rows.getLong("chain_position");
                    String storedPrevious = trim(rows.getString("previous_hash"));
                    String storedHash = trim(rows.getString("event_hash"));
                    if (position != expectedPosition) {
                        return fail(checked, position, "CHAIN_POSITION_GAP");
                    }
                    if (!previousHash.equals(storedPrevious)) {
                        return fail(checked, position, "PREVIOUS_HASH_MISMATCH");
                    }
                    String calculated = sha256(rows.getString("canonical_payload"));
                    if (!calculated.equals(storedHash)) {
                        return fail(checked, position, "EVENT_HASH_MISMATCH");
                    }
                    previousHash = storedHash;
                    expectedPosition++;
                }
            }
            connection.rollback();
            System.out.println("AUDIT_CHAIN_VALID");
            System.out.println("checked_events=" + checked);
            System.out.println("last_hash=" + previousHash);
            return 0;
        } catch (Exception failure) {
            System.err.println("AUDIT_CHAIN_ERROR: " + safeMessage(failure));
            return 3;
        }
    }

    private static int fail(long checked, long position, String code) {
        System.err.println("AUDIT_CHAIN_INVALID");
        System.err.println("checked_events=" + checked);
        System.err.println("first_invalid_position=" + position);
        System.err.println("failure_code=" + code);
        return 1;
    }

    static String sha256(String payload) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(payload.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    static String option(String[] args, String name) {
        String value = null;
        for (int i = 0; i < args.length; i++) {
            if (name.equals(args[i])) {
                if (value != null || i + 1 >= args.length || args[i + 1].startsWith("--")
                        || args[i + 1].isBlank()) {
                    return null;
                }
                value = args[++i];
            }
        }
        return value;
    }

    private static boolean hasUnknownOrDuplicateOptions(String[] args) {
        if (args.length != 2 || !"--url".equals(args[0]) || args[1].startsWith("--")) {
            return true;
        }
        return false;
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String safeMessage(Exception failure) {
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName()
                : message.replaceAll("[\\r\\n]+", " ");
    }

    private static void usage(String error) {
        System.err.println(error);
        usage();
    }

    private static void usage() {
        System.out.println("Duno 独立审计链核验工具");
        System.out.println("用法：java -jar duno-verify-cli.jar --url jdbc:postgresql://HOST:5432/DB");
        System.out.println("凭据通过 DUNO_DB_USER 与 DUNO_DB_PASSWORD 环境变量提供。");
    }
}
