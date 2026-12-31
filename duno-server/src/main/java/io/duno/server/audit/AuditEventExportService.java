package io.duno.server.audit;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Bounded CSV export for audit administrators. Export permission is independent from read permission. */
@Service
public class AuditEventExportService {
    public static final int MAX_EXPORT_ROWS = 10_000;

    private static final String EXPORT_SQL = """
            WITH RECURSIVE actor_department_tree(id) AS (SELECT id FROM duno_department WHERE id = ? UNION SELECT child.id FROM duno_department child JOIN actor_department_tree parent ON child.parent_id = parent.id WHERE child.status = 'ACTIVE') SELECT e.id, e.event_type, e.actor_user_id, e.subject_user_id,
                   actor.username AS actor_username, actor.display_name AS actor_display_name,
                   subject.username AS subject_username, subject.display_name AS subject_display_name,
                   e.detail_json::text AS detail_json, e.occurred_at
              FROM duno_security_event e
              LEFT JOIN duno_user actor ON actor.id = e.actor_user_id
              LEFT JOIN duno_user subject ON subject.id = e.subject_user_id
             WHERE (? IS NULL OR e.event_type = ?)
               AND (? IS NULL OR LOWER(actor.username) = LOWER(?))
               AND (? IS NULL OR LOWER(subject.username) = LOWER(?))
               AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at >= CAST(? AS timestamptz))
               AND (CAST(? AS timestamptz) IS NULL OR e.occurred_at <= CAST(? AS timestamptz))
               AND (? = TRUE OR (e.actor_user_id IS NOT NULL AND (e.actor_user_id = ? OR (? = TRUE AND actor.department_id = ?) OR (? = TRUE AND actor.department_id IN (SELECT id FROM actor_department_tree))) AND (e.subject_user_id IS NULL OR subject.id = ? OR (? = TRUE AND subject.department_id = ?) OR (? = TRUE AND subject.department_id IN (SELECT id FROM actor_department_tree)))))
             ORDER BY e.occurred_at DESC, e.id DESC
             LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public AuditEventExportService(JdbcTemplate jdbc, PermissionAuthorizationService authorization, UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public byte[] exportCsv(String eventType, String actorUsername, String subjectUsername,
                            Instant from, Instant to) {
        authorization.requireCurrentUserPermission(PermissionCodes.Audit.EVENT_EXPORT);
        String type = normalize(eventType);
        String actor = normalize(actorUsername);
        String subject = normalize(subjectUsername);
        if (type != null && type.length() > 80) throw new IllegalArgumentException("事件类型长度不能超过80");
        if (actor != null && actor.length() > 64) throw new IllegalArgumentException("操作者用户名长度不能超过64");
        if (subject != null && subject.length() > 64) throw new IllegalArgumentException("关联用户用户名长度不能超过64");
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("结束时间不能早于开始时间");
        }

        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        Timestamp fromTimestamp = from == null ? null : Timestamp.from(from);
        Timestamp toTimestamp = to == null ? null : Timestamp.from(to);
        List<AuditRow> rows = jdbc.query(EXPORT_SQL, rowMapper(),
                scope.departmentId(), scope.all(), scope.actorId(), scope.department(), scope.departmentId(),
                scope.departmentTree(), scope.actorId(), scope.department(), scope.departmentId(), scope.departmentTree(),
                type, type, actor, actor, subject, subject,
                fromTimestamp, fromTimestamp, toTimestamp, toTimestamp, MAX_EXPORT_ROWS + 1);
        if (rows.size() > MAX_EXPORT_ROWS) {
            throw new IllegalArgumentException("单次最多导出10,000条审计记录，请缩小时间范围或增加筛选条件");
        }
        return renderCsv(rows).getBytes(StandardCharsets.UTF_8);
    }

    static String renderCsv(List<AuditRow> rows) {
        StringBuilder csv = new StringBuilder("\uFEFF");
        appendRow(csv, "事件ID", "发生时间", "事件类型", "操作者ID", "操作者用户名", "操作者姓名",
                "关联用户ID", "关联用户名", "关联用户姓名", "事件详情JSON");
        for (AuditRow row : rows) {
            appendRow(csv, Long.toString(row.id()),
                    row.occurredAt() == null ? "" : row.occurredAt().toString(),
                    row.eventType(), nullable(row.actorUserId()), row.actorUsername(), row.actorDisplayName(),
                    nullable(row.subjectUserId()), row.subjectUsername(), row.subjectDisplayName(), row.detailJson());
        }
        return csv.toString();
    }

    private static void appendRow(StringBuilder csv, String... values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) csv.append(',');
            String value = values[i] == null ? "" : values[i];
            String leadingTrimmed = value.stripLeading();
            if (!leadingTrimmed.isEmpty() && "=+-@".indexOf(leadingTrimmed.charAt(0)) >= 0) {
                value = "'" + value;
            }
            csv.append('"').append(value.replace("\"", "\"\"")).append('"');
        }
        csv.append("\r\n");
    }

    private static RowMapper<AuditRow> rowMapper() {
        return (rs, rowNum) -> {
            long actorId = rs.getLong("actor_user_id");
            Long actor = rs.wasNull() ? null : actorId;
            long subjectId = rs.getLong("subject_user_id");
            Long subject = rs.wasNull() ? null : subjectId;
            Timestamp occurredAt = rs.getTimestamp("occurred_at");
            return new AuditRow(rs.getLong("id"), rs.getString("event_type"), actor,
                    rs.getString("actor_username"), rs.getString("actor_display_name"), subject,
                    rs.getString("subject_username"), rs.getString("subject_display_name"),
                    rs.getString("detail_json"), occurredAt == null ? null : occurredAt.toInstant());
        };
    }

    private static String nullable(Long value) {
        return value == null ? "" : value.toString();
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    record AuditRow(long id, String eventType, Long actorUserId,
                    String actorUsername, String actorDisplayName,
                    Long subjectUserId, String subjectUsername, String subjectDisplayName,
                    String detailJson, Instant occurredAt) {
    }
}
