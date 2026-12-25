package io.duno.server.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Coordinates privileged-role assignment.
 *
 * <p>The actor id must come from a trusted, authenticated server-side principal.
 * This service deliberately does not expose an HTTP endpoint until authentication
 * and authorization are wired into the application.</p>
 */
@Service
public class PrivilegedRoleAssignmentService {
    private final JdbcTemplate jdbc;
    private final SeparationOfDutiesPolicy policy;
    private final TransactionTemplate auditTransaction;

    public PrivilegedRoleAssignmentService(
            JdbcTemplate jdbc,
            SeparationOfDutiesPolicy policy,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.policy = policy;
        this.auditTransaction = new TransactionTemplate(transactionManager);
        this.auditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public void assign(long actorUserId, long targetUserId, String requestedRoleCode) {
        // Serialize concurrent assignments for the same account.
        jdbc.queryForObject(
                "SELECT id FROM duno_user WHERE id = ? FOR UPDATE",
                Long.class,
                targetUserId);

        List<String> existingRoles = jdbc.queryForList("""
                SELECT r.role_code
                  FROM duno_user_role ur
                  JOIN duno_role r ON r.id = ur.role_id
                 WHERE ur.user_id = ?
                 ORDER BY r.role_code
                """, String.class, targetUserId);

        try {
            policy.assertCanAssign(Long.toString(targetUserId), existingRoles, requestedRoleCode);
        } catch (SeparationOfDutiesViolationException violation) {
            recordViolation(actorUserId, targetUserId, requestedRoleCode);
            throw violation;
        }

        Long roleId = jdbc.queryForObject(
                "SELECT id FROM duno_role WHERE role_code = ? AND privileged_sod = TRUE",
                Long.class,
                requestedRoleCode);

        jdbc.update("""
                INSERT INTO duno_user_role (user_id, role_id, assigned_by)
                VALUES (?, ?, ?)
                """, targetUserId, roleId, actorUserId);
    }

    private void recordViolation(long actorUserId, long targetUserId, String requestedRoleCode) {
        auditTransaction.executeWithoutResult(status -> jdbc.update("""
                INSERT INTO duno_security_event
                    (event_type, actor_user_id, subject_user_id, detail_json)
                VALUES ('PERM_SOD_VIOLATION', ?, ?, CAST(? AS jsonb))
                """, actorUserId, targetUserId,
                "{\"requestedRoleCode\":\"" + escapeJson(requestedRoleCode) + "\"}"));
    }

    private String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
