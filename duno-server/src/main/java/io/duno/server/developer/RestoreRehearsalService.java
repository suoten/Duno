package io.duno.server.developer;

import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class RestoreRehearsalService {
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,511}");
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public RestoreRehearsalService(JdbcTemplate jdbc, PermissionAuthorizationService authorization,
                                   UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional
    public RestoreRehearsal record(long artifactId, String environment, String result,
                                   String evidenceReference, String notes) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_MANAGE);
        validateInput(artifactId, environment, result, evidenceReference, notes);
        long actor = actorId();
        ArtifactWitness witness = findAttestedArtifact(artifactId);
        dataScopes.requireUserWithinCurrentScope(witness.createdBy());
        if (!"ATTESTED".equals(witness.status())) {
            throw new IllegalStateException("只有已提交匹配摘要与大小见证的备份记录可以登记恢复演练");
        }
        if (witness.attestedBy() == actor) {
            throw new IdentityAccessDeniedException("恢复演练记录人必须独立于备份完整性见证人");
        }
        RestoreRehearsal rehearsal = jdbc.queryForObject("""
                INSERT INTO duno_restore_rehearsal
                    (backup_artifact_id, environment_name, reported_result,
                     evidence_reference, notes, recorded_by)
                VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id, backup_artifact_id, environment_name, reported_result,
                          evidence_reference, notes, recorded_by, recorded_at
                """, (rs, rowNum) -> new RestoreRehearsal(rs.getLong("id"),
                rs.getLong("backup_artifact_id"), rs.getString("environment_name"),
                rs.getString("reported_result"), rs.getString("evidence_reference"),
                rs.getString("notes"), rs.getLong("recorded_by"),
                rs.getTimestamp("recorded_at").toInstant()),
                artifactId, environment.trim(), result.toUpperCase(Locale.ROOT),
                evidenceReference, notes == null ? "" : notes.trim(), actor);
        jdbc.update("""
                INSERT INTO duno_security_event (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('RESTORE_REHEARSAL_RECORDED', ?, ?, jsonb_build_object(
                    'backupArtifactId', ?, 'rehearsalId', ?, 'reportedResult', ?,
                    'verificationMode', 'OPERATOR_REPORTED'))
                """, actor, actor, artifactId, rehearsal.id(), rehearsal.reportedResult());
        return rehearsal;
    }

    @Transactional(readOnly = true)
    public List<RestoreRehearsal> list(long artifactId, int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (artifactId < 1 || limit < 1 || limit > 200) {
            throw new IllegalArgumentException("备份记录 ID 或分页大小无效");
        }
        requireArtifactWithinCurrentScope(artifactId);
        return jdbc.query("""
                SELECT id, backup_artifact_id, environment_name, reported_result,
                       evidence_reference, notes, recorded_by, recorded_at
                  FROM duno_restore_rehearsal
                 WHERE backup_artifact_id = ?
                 ORDER BY id DESC LIMIT ?
                """, (rs, rowNum) -> new RestoreRehearsal(rs.getLong("id"),
                rs.getLong("backup_artifact_id"), rs.getString("environment_name"),
                rs.getString("reported_result"), rs.getString("evidence_reference"),
                rs.getString("notes"), rs.getLong("recorded_by"),
                rs.getTimestamp("recorded_at").toInstant()), artifactId, limit);
    }

    private ArtifactWitness findAttestedArtifact(long id) {
        try {
            return jdbc.queryForObject("""
                    SELECT attested_by, status, created_by FROM duno_backup_artifact
                     WHERE id = ? FOR SHARE
                    """, (rs, rowNum) -> new ArtifactWitness(rs.getLong("attested_by"),
                    rs.getString("status"), rs.getLong("created_by")), id);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
    }

    private void requireArtifactWithinCurrentScope(long artifactId) {
        Long creatorId;
        try {
            creatorId = jdbc.queryForObject(
                    "SELECT created_by FROM duno_backup_artifact WHERE id = ?", Long.class, artifactId);
        } catch (EmptyResultDataAccessException missing) {
            throw new IllegalArgumentException("备份记录不存在");
        }
        if (creatorId == null) {
            throw new IdentityAccessDeniedException("备份记录缺少有效创建者，已拒绝访问");
        }
        dataScopes.requireUserWithinCurrentScope(creatorId);
    }

    private long actorId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()
                || auth.getName() == null || auth.getName().isBlank() || "anonymousUser".equals(auth.getName())) {
            throw new IdentityAccessDeniedException("需要有效的登录身份");
        }
        try {
            Long id = jdbc.queryForObject(
                    "SELECT id FROM duno_user WHERE username = ? AND status = 'ACTIVE'",
                    Long.class, auth.getName());
            if (id == null) throw new IdentityAccessDeniedException("当前操作者账户不可用");
            return id;
        } catch (EmptyResultDataAccessException missing) {
            throw new IdentityAccessDeniedException("当前操作者账户不可用");
        }
    }

    static void validateInput(long artifactId, String environment, String result,
                              String evidenceReference, String notes) {
        if (artifactId < 1) throw new IllegalArgumentException("备份记录 ID 无效");
        if (environment == null || environment.isBlank() || environment.length() > 80
                || !environment.equals(environment.trim())) {
            throw new IllegalArgumentException("演练环境名称不能为空且不能超过80个字符");
        }
        if (result == null || !List.of("PASS", "FAIL", "INCOMPLETE")
                .contains(result.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("演练结果仅支持 PASS、FAIL 或 INCOMPLETE");
        }
        if (evidenceReference == null || !REFERENCE.matcher(evidenceReference).matches()
                || evidenceReference.contains("..")) {
            throw new IllegalArgumentException("证据引用格式无效");
        }
        if (notes != null && notes.length() > 2000) {
            throw new IllegalArgumentException("演练备注不能超过2000个字符");
        }
    }

    private record ArtifactWitness(long attestedBy, String status, long createdBy) { }
    public record RestoreRehearsal(long id, long backupArtifactId, String environmentName,
                                   String reportedResult, String evidenceReference, String notes,
                                   long recordedBy, Instant recordedAt) { }
}
