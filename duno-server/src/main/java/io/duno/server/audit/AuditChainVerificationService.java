package io.duno.server.audit;

import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/** Verifies the append-only audit chain without exposing event payloads or cryptographic material. */
@Service
public class AuditChainVerificationService {
    private static final String GENESIS_HASH = "0".repeat(64);
    private final JdbcTemplate jdbc;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;

    public AuditChainVerificationService(JdbcTemplate jdbc, PermissionAuthorizationService authorization, UserDataScopeService dataScopes) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
    }

    @Transactional(readOnly = true)
    public VerificationResult verify() {
        authorization.requireCurrentUserPermission(PermissionCodes.Audit.CHAIN_VERIFY);
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("全局审计哈希链核验仅允许 ALL 数据范围账户执行");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT chain_position, previous_hash, event_hash,
                       duno_audit_event_digest(id, event_type, actor_user_id, subject_user_id,
                                               detail_json, occurred_at, previous_hash) AS calculated_hash
                  FROM duno_security_event
                 ORDER BY chain_position ASC
                """);
        String expectedPrevious = GENESIS_HASH;
        long expectedPosition = 1;
        for (Map<String, Object> row : rows) {
            long position = ((Number) row.get("chain_position")).longValue();
            String actualPrevious = normalizeHash(row.get("previous_hash"));
            String actualHash = normalizeHash(row.get("event_hash"));
            String calculatedHash = normalizeHash(row.get("calculated_hash"));
            if (position != expectedPosition || !expectedPrevious.equals(actualPrevious)
                    || !actualHash.equals(calculatedHash)) {
                return new VerificationResult(false, rows.size(), position,
                        position != expectedPosition ? "CHAIN_POSITION_GAP"
                                : !expectedPrevious.equals(actualPrevious) ? "PREVIOUS_HASH_MISMATCH"
                                : "EVENT_HASH_MISMATCH");
            }
            expectedPrevious = actualHash;
            expectedPosition++;
        }
        return new VerificationResult(true, rows.size(), null, null);
    }

    private static String normalizeHash(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    public record VerificationResult(boolean valid, long checkedEvents,
                                     Long firstInvalidPosition, String failureCode) { }
}
