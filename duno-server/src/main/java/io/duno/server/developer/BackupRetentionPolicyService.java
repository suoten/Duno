package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class BackupRetentionPolicyService {
    private static final Set<String> KINDS = Set.of("FULL", "INCREMENTAL", "SNAPSHOT");
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public BackupRetentionPolicyService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public PolicyVersion current() {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireAllScope();
        return loadCurrent();
    }

    @Transactional(readOnly = true)
    public List<PolicyVersion> history(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        requireAllScope();
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        List<Long> versions = jdbc.query("""
            SELECT version FROM duno_backup_retention_policy_version
             ORDER BY version DESC LIMIT ?
            """, (rs, rowNum) -> rs.getLong("version"), limit);
        return versions.stream().map(this::load).toList();
    }

    @Transactional(readOnly = true)
    public PolicyVersion currentForSystem() {
        return loadCurrent();
    }

    @Transactional
    public PolicyVersion createVersion(List<PolicyRule> rules, String reason) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        requireAllScope();
        validate(rules, reason);
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(730202)", Object.class);
        long actor = actorId();
        Long version = jdbc.queryForObject("""
            INSERT INTO duno_backup_retention_policy_version(change_reason, changed_by)
            VALUES (?, ?) RETURNING version
            """, Long.class, reason.trim(), actor);
        for (PolicyRule rule : rules) {
            jdbc.update("""
                INSERT INTO duno_backup_retention_policy_rule
                    (policy_version, backup_kind, minimum_age_days, retain_latest_per_kind)
                VALUES (?, ?, ?, ?)
                """, version, rule.backupKind(), rule.minimumAgeDays(), rule.retainLatestPerKind());
        }
        return load(version);
    }

    private void requireAllScope() {
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("全平台备份保留策略仅允许 ALL 数据范围账户访问");
        }
    }

    private PolicyVersion loadCurrent() {
        Long version = jdbc.queryForObject(
                "SELECT MAX(version) FROM duno_backup_retention_policy_version", Long.class);
        if (version == null) throw new IllegalStateException("备份保留策略尚未初始化");
        return load(version);
    }

    private PolicyVersion load(long version) {
        VersionMeta meta = jdbc.queryForObject("""
            SELECT version, change_reason, changed_by, created_at
              FROM duno_backup_retention_policy_version WHERE version = ?
            """, (rs, rowNum) -> {
                long changed = rs.getLong("changed_by");
                Long changedBy = rs.wasNull() ? null : changed;
                return new VersionMeta(rs.getLong("version"), rs.getString("change_reason"),
                        changedBy, rs.getTimestamp("created_at").toInstant());
            }, version);
        List<PolicyRule> rules = jdbc.query("""
            SELECT backup_kind, minimum_age_days, retain_latest_per_kind
              FROM duno_backup_retention_policy_rule
             WHERE policy_version = ? ORDER BY backup_kind
            """, (rs, rowNum) -> new PolicyRule(rs.getString("backup_kind"),
                rs.getInt("minimum_age_days"), rs.getInt("retain_latest_per_kind")), version);
        if (rules.size() != KINDS.size()
                || !rules.stream().map(PolicyRule::backupKind).collect(Collectors.toSet()).equals(KINDS)) {
            throw new IllegalStateException("备份保留策略规则不完整，拒绝使用");
        }
        return new PolicyVersion(meta.version(), meta.changeReason(), meta.changedBy(), meta.createdAt(), rules);
    }

    private void validate(List<PolicyRule> rules, String reason) {
        if (rules == null || rules.size() != KINDS.size()
                || !rules.stream().map(PolicyRule::backupKind).collect(Collectors.toSet()).equals(KINDS)) {
            throw new IllegalArgumentException("必须且只能为 FULL、INCREMENTAL、SNAPSHOT 各提供一条策略");
        }
        if (rules.stream().anyMatch(r -> r.minimumAgeDays() < 1 || r.minimumAgeDays() > 3650
                || r.retainLatestPerKind() < 1 || r.retainLatestPerKind() > 100)) {
            throw new IllegalArgumentException("保留天数必须在1到3650之间，保留数量必须在1到100之间");
        }
        if (reason == null || reason.isBlank() || reason.trim().length() > 500) {
            throw new IllegalArgumentException("策略变更原因必须在1到500个字符之间");
        }
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'", Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    private record VersionMeta(long version, String changeReason, Long changedBy, Instant createdAt) { }
    public record PolicyRule(String backupKind, int minimumAgeDays, int retainLatestPerKind) { }
    public record PolicyVersion(long version, String changeReason, Long changedBy, Instant createdAt,
            List<PolicyRule> rules) { }
}
