package io.duno.verify;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Independent, read-only SHA-256 verifier for Duno's PostgreSQL audit chain.
 * The database supplies canonical JSONB text; this process computes SHA-256 itself.
 */
public final class AuditVerifyCli {
    private static final String GENESIS = "0".repeat(64);
    private static final Pattern INLINE_JDBC_CREDENTIALS = Pattern.compile(
            "(?i)(?:[?&;](?:user|password|sslpassword)=)|//[^/@:]+:[^/@]+@");
    private static final Pattern URL_PASSWORD_VALUE = Pattern.compile(
            "(?i)(password|sslpassword)=([^&\\s]+)");
    private static final Pattern URL_USER_INFO = Pattern.compile("//([^:/@]+):([^/@]+)@");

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
        Options options;
        try {
            options = parseOptions(args);
        } catch (IllegalArgumentException invalid) {
            usage(invalid.getMessage());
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
        String checkpointHash = null;
        try (Connection connection = DriverManager.getConnection(options.url(), user, password)) {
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
                    if (position != expectedPosition) return fail(checked, position, "CHAIN_POSITION_GAP");
                    if (!previousHash.equals(storedPrevious)) return fail(checked, position, "PREVIOUS_HASH_MISMATCH");
                    String calculated = sha256(rows.getString("canonical_payload"));
                    if (!calculated.equals(storedHash)) return fail(checked, position, "EVENT_HASH_MISMATCH");
                    previousHash = storedHash;
                    expectedPosition++;
                    if (options.checkpoint() != null && position == options.checkpoint().chainPosition()) {
                        checkpointHash = storedHash;
                    }
                }
            }
            connection.rollback();
            System.out.println("AUDIT_CHAIN_VALID");
            System.out.println("checked_events=" + checked);
            System.out.println("last_hash=" + previousHash);

            if (options.checkpoint() != null) {
                AuditCheckpoint checkpoint = options.checkpoint();
                if (checkpoint.chainPosition() > checked) {
                    return checkpointFail("CHECKPOINT_CHAIN_SHORTER_THAN_ANCHOR",
                            checkpoint.chainPosition(), checked);
                }
                String actual = checkpoint.chainPosition() == 0 ? GENESIS : checkpointHash;
                if (actual == null || !actual.equals(checkpoint.headHash())) {
                    return checkpointFail("CHECKPOINT_HASH_MISMATCH",
                            checkpoint.chainPosition(), checked);
                }
                System.out.println("CHECKPOINT_MATCH");
                System.out.println("checkpoint_position=" + checkpoint.chainPosition());
            } else if (options.checkpointOut() != null) {
                AuditCheckpoint checkpoint = new AuditCheckpoint(checked, previousHash, Instant.now());
                Files.writeString(Path.of(options.checkpointOut()), checkpoint.serialize(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                System.out.println("CHECKPOINT_EXPORTED");
                System.out.println("checkpoint_position=" + checked);
            }
            return 0;
        } catch (java.nio.file.FileAlreadyExistsException exists) {
            System.err.println("CHECKPOINT_OUTPUT_EXISTS");
            return 3;
        } catch (Exception failure) {
            System.err.println("AUDIT_CHAIN_ERROR: " + safeMessage(failure));
            return 3;
        }
    }

    static Options parseOptions(String[] args) {
        String url = null;
        String checkpointPath = null;
        String checkpointOut = null;
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 >= args.length || args[i + 1].isBlank() || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("参数缺失或为空：" + args[i]);
            }
            switch (args[i]) {
                case "--url" -> {
                    if (url != null) throw new IllegalArgumentException("重复参数：--url");
                    url = args[i + 1];
                }
                case "--checkpoint" -> {
                    if (checkpointPath != null) throw new IllegalArgumentException("重复参数：--checkpoint");
                    checkpointPath = args[i + 1];
                }
                case "--checkpoint-out" -> {
                    if (checkpointOut != null) throw new IllegalArgumentException("重复参数：--checkpoint-out");
                    checkpointOut = args[i + 1];
                }
                default -> throw new IllegalArgumentException("未知参数：" + args[i]);
            }
        }
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("必须提供 PostgreSQL JDBC URL：--url jdbc:postgresql://host:5432/database");
        }
        if (INLINE_JDBC_CREDENTIALS.matcher(url).find()) {
            throw new IllegalArgumentException("JDBC URL 不得内嵌用户名或密码；请使用 DUNO_DB_USER/DUNO_DB_PASSWORD");
        }
        if (checkpointPath != null && checkpointOut != null) {
            throw new IllegalArgumentException("--checkpoint 与 --checkpoint-out 不能同时使用");
        }
        AuditCheckpoint checkpoint = null;
        if (checkpointPath != null) {
            try {
                checkpoint = AuditCheckpoint.parse(Files.readString(Path.of(checkpointPath), StandardCharsets.UTF_8));
            } catch (java.io.IOException failure) {
                throw new IllegalArgumentException("无法读取检查点文件：" + failure.getMessage(), failure);
            }
        }
        return new Options(url, checkpoint, checkpointOut);
    }

    record Options(String url, AuditCheckpoint checkpoint, String checkpointOut) { }

    private static int checkpointFail(String code, long anchor, long current) {
        System.err.println("CHECKPOINT_MISMATCH");
        System.err.println("failure_code=" + code);
        System.err.println("checkpoint_position=" + anchor);
        System.err.println("current_position=" + current);
        return 1;
    }

    private static int fail(long checked, long position, String code) {
        System.err.println("AUDIT_CHAIN_INVALID");
        System.err.println("checked_events=" + checked);
        System.err.println("first_invalid_position=" + position);
        System.err.println("failure_code=" + code);
        return 1;
    }

    static String sha256(String payload) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    static String safeMessage(Exception failure) {
        String message = failure.getMessage();
        if (message == null) return failure.getClass().getSimpleName();
        String sanitized = URL_USER_INFO.matcher(message).replaceAll("$1:<redacted>@");
        sanitized = URL_PASSWORD_VALUE.matcher(sanitized).replaceAll("$1=<redacted>");
        return sanitized.replaceAll("[\\r\\n]+", " ");
    }

    private static void usage(String error) {
        System.err.println(error);
        usage();
    }

    private static void usage() {
        System.out.println("Duno 独立审计链核验工具");
        System.out.println("用法：java -jar duno-verify-cli.jar --url jdbc:postgresql://HOST:5432/DB [--checkpoint FILE | --checkpoint-out FILE]");
        System.out.println("凭据通过 DUNO_DB_USER 与 DUNO_DB_PASSWORD 环境变量提供。");
    }
}
