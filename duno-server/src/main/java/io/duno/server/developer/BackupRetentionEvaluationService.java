package io.duno.server.developer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import io.duno.server.identity.IdentityAccessDeniedException;
import io.duno.server.identity.UserDataScopeService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class BackupRetentionEvaluationService {
    private static final int CANDIDATE_PAGE_LIMIT = 200;
    private final JdbcTemplate jdbc;
    private final BackupRetentionService retention;
    private final BackupRetentionPolicyService policies;
    private final PermissionAuthorizationService authorization;
    private final UserDataScopeService dataScopes;
    private final ObjectMapper objectMapper;

    public BackupRetentionEvaluationService(JdbcTemplate jdbc, BackupRetentionService retention,
            BackupRetentionPolicyService policies, PermissionAuthorizationService authorization,
            UserDataScopeService dataScopes, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.retention = retention;
        this.policies = policies;
        this.authorization = authorization;
        this.dataScopes = dataScopes;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public EvaluationRun evaluate() {
        BackupRetentionPolicyService.PolicyVersion policy = policies.currentForSystem();
        List<BackupRetentionService.RetentionCandidate> candidates = new ArrayList<>();
        Map<String, long[]> reasons = new LinkedHashMap<>();
        long totalArtifacts = 0;
        long databaseEligibleCount = 0;
        long databaseEligibleBytes = 0;
        int[] limits = {67, 67, 66};
        for (int i = 0; i < policy.rules().size(); i++) {
            BackupRetentionPolicyService.PolicyRule rule = policy.rules().get(i);
            BackupRetentionService.RetentionPlan plan = retention.previewForSystem(rule.backupKind(),
                    rule.minimumAgeDays(), rule.retainLatestPerKind(), limits[i]);
            totalArtifacts += plan.totalArtifacts();
            databaseEligibleCount += plan.databaseEligibleCandidateCount();
            databaseEligibleBytes += plan.databaseEligibleBytes();
            candidates.addAll(plan.candidates());
            for (BackupRetentionService.RetentionReasonCount reason : plan.reasonBreakdown()) {
                long[] aggregate = reasons.computeIfAbsent(reason.reason(), ignored -> new long[2]);
                aggregate[0] += reason.artifactCount();
                aggregate[1] += reason.totalSizeBytes();
            }
        }
        candidates.sort(java.util.Comparator.comparing(BackupRetentionService.RetentionCandidate::createdAt)
                .reversed().thenComparing(BackupRetentionService.RetentionCandidate::artifactId).reversed());
        Set<Long> current = candidates.stream().filter(BackupRetentionService.RetentionCandidate::eligible)
                .map(BackupRetentionService.RetentionCandidate::artifactId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        PreviousSnapshot previous = jdbc.query("""
            SELECT id, candidate_snapshot::text AS candidate_snapshot
              FROM duno_backup_retention_evaluation
             WHERE status = 'SUCCEEDED'
             ORDER BY evaluated_at DESC, id DESC LIMIT 1
            """, (rs, rowNum) -> new PreviousSnapshot(rs.getLong("id"),
                parseIds(rs.getString("candidate_snapshot")))).stream().findFirst().orElse(null);
        Set<Long> added = new LinkedHashSet<>(current);
        Set<Long> removed = new LinkedHashSet<>();
        if (previous != null) {
            added.removeAll(previous.candidateIds());
            removed.addAll(previous.candidateIds());
            removed.removeAll(current);
        }
        List<BackupRetentionService.RetentionReasonCount> reasonList = reasons.entrySet().stream()
                .map(e -> new BackupRetentionService.RetentionReasonCount(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();
        int minimumAge = policy.rules().stream().mapToInt(BackupRetentionPolicyService.PolicyRule::minimumAgeDays).min().orElseThrow();
        int retainLatest = policy.rules().stream().mapToInt(BackupRetentionPolicyService.PolicyRule::retainLatestPerKind).min().orElseThrow();
        String policyJson = writeJson(policy.rules());
        String reasonJson = writeJson(reasonList);
        String candidateJson = writeJson(new ArrayList<>(current));
        String addedJson = writeJson(new ArrayList<>(added));
        String removedJson = writeJson(new ArrayList<>(removed));
        return jdbc.queryForObject("""
            INSERT INTO duno_backup_retention_evaluation
                (status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                 total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                 file_verified_candidate_count, reason_breakdown, candidate_snapshot,
                 added_candidate_ids, removed_candidate_ids, policy_version, policy_snapshot)
            VALUES ('SUCCEEDED', ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?::jsonb)
            RETURNING id, status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                      total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                      file_verified_candidate_count, reason_breakdown::text,
                      candidate_snapshot::text, added_candidate_ids::text, removed_candidate_ids::text,
                      error_code, evaluated_at, policy_version, policy_snapshot::text
            """, this::mapRun, minimumAge, retainLatest, CANDIDATE_PAGE_LIMIT,
                totalArtifacts, databaseEligibleCount, databaseEligibleBytes,
                candidates.stream().filter(BackupRetentionService.RetentionCandidate::eligible).count(),
                reasonJson, candidateJson, addedJson, removedJson, policy.version(), policyJson);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(RuntimeException failure) {
        String code = failure.getClass().getSimpleName();
        if (code.length() > 64) code = code.substring(0, 64);
        jdbc.update("""
            INSERT INTO duno_backup_retention_evaluation
                (status, minimum_age_days, retain_latest_per_kind, candidate_page_limit, error_code)
            VALUES ('FAILED', 30, 3, 200, ?)
            """, code);
    }

    @Transactional(readOnly = true)
    public List<EvaluationRun> history(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        UserDataScopeService.UserScope scope = dataScopes.currentUserScope();
        if (scope == null || !scope.all()) {
            throw new IdentityAccessDeniedException("保留策略评估是全平台聚合证据，仅允许 ALL 数据范围账户查看");
        }
        return jdbc.query("""
            SELECT id, status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                   total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                   file_verified_candidate_count, reason_breakdown::text,
                   candidate_snapshot::text, added_candidate_ids::text, removed_candidate_ids::text,
                   error_code, evaluated_at, policy_version, policy_snapshot::text
              FROM duno_backup_retention_evaluation
             ORDER BY evaluated_at DESC, id DESC LIMIT ?
            """, this::mapRun, limit);
    }

    private EvaluationRun mapRun(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Timestamp measured = rs.getTimestamp("evaluated_at");
        return new EvaluationRun(rs.getLong("id"), rs.getString("status"),
                rs.getInt("minimum_age_days"), rs.getInt("retain_latest_per_kind"),
                rs.getInt("candidate_page_limit"), rs.getLong("total_artifacts"),
                rs.getLong("database_eligible_candidate_count"), rs.getLong("database_eligible_bytes"),
                rs.getLong("file_verified_candidate_count"), rs.getString("reason_breakdown"),
                rs.getString("candidate_snapshot"), rs.getString("added_candidate_ids"),
                rs.getString("removed_candidate_ids"), rs.getString("error_code"),
                measured == null ? null : measured.toInstant(), rs.getLong("policy_version"),
                rs.getString("policy_snapshot"));
    }

    private Set<Long> parseIds(String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            Set<Long> ids = new LinkedHashSet<>();
            if (node != null && node.isArray()) node.forEach(item -> {
                if (item.canConvertToLong()) ids.add(item.longValue());
            });
            return ids;
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Previous retention candidate snapshot is invalid", invalid);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Could not serialize retention evaluation", invalid);
        }
    }

    private record PreviousSnapshot(long id, Set<Long> candidateIds) { }
    public record EvaluationRun(long id, String status, int minimumAgeDays, int retainLatestPerKind,
            int candidatePageLimit, long totalArtifacts, long databaseEligibleCandidateCount,
            long databaseEligibleBytes, long fileVerifiedCandidateCount, String reasonBreakdownJson,
            String candidateSnapshotJson, String addedCandidateIdsJson, String removedCandidateIdsJson,
            String errorCode, Instant evaluatedAt, long policyVersion, String policySnapshotJson) { }
}
