package io.duno.server.developer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.PermissionAuthorizationService;
import io.duno.server.identity.PermissionCodes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
public class BackupRetentionEvaluationService {
    private static final int MINIMUM_AGE_DAYS = 30;
    private static final int RETAIN_LATEST_PER_KIND = 3;
    private static final int CANDIDATE_PAGE_LIMIT = 200;

    private final JdbcTemplate jdbc;
    private final BackupRetentionService retention;
    private final PermissionAuthorizationService authorization;
    private final ObjectMapper objectMapper;

    public BackupRetentionEvaluationService(JdbcTemplate jdbc, BackupRetentionService retention,
            PermissionAuthorizationService authorization, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.retention = retention;
        this.authorization = authorization;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public EvaluationRun evaluate() {
        BackupRetentionService.RetentionPlan plan = retention.previewForSystem(
                MINIMUM_AGE_DAYS, RETAIN_LATEST_PER_KIND, CANDIDATE_PAGE_LIMIT);
        Set<Long> current = plan.candidates().stream().filter(BackupRetentionService.RetentionCandidate::eligible)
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

        String reasonJson = writeJson(plan.reasonBreakdown());
        String candidateJson = writeJson(new ArrayList<>(current));
        String addedJson = writeJson(new ArrayList<>(added));
        String removedJson = writeJson(new ArrayList<>(removed));
        return jdbc.queryForObject("""
            INSERT INTO duno_backup_retention_evaluation
                (status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                 total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                 file_verified_candidate_count, reason_breakdown, candidate_snapshot,
                 added_candidate_ids, removed_candidate_ids)
            VALUES ('SUCCEEDED', ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb)
            RETURNING id, status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                      total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                      file_verified_candidate_count, reason_breakdown::text,
                      candidate_snapshot::text, added_candidate_ids::text, removed_candidate_ids::text,
                      error_code, evaluated_at
            """, this::mapRun, MINIMUM_AGE_DAYS, RETAIN_LATEST_PER_KIND, CANDIDATE_PAGE_LIMIT,
                plan.totalArtifacts(), plan.databaseEligibleCandidateCount(), plan.databaseEligibleBytes(),
                plan.eligibleCandidateCount(), reasonJson, candidateJson, addedJson, removedJson);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(RuntimeException failure) {
        String code = failure.getClass().getSimpleName();
        if (code.length() > 64) code = code.substring(0, 64);
        jdbc.update("""
            INSERT INTO duno_backup_retention_evaluation
                (status, minimum_age_days, retain_latest_per_kind, candidate_page_limit, error_code)
            VALUES ('FAILED', ?, ?, ?, ?)
            """, MINIMUM_AGE_DAYS, RETAIN_LATEST_PER_KIND, CANDIDATE_PAGE_LIMIT, code);
    }

    @Transactional(readOnly = true)
    public List<EvaluationRun> history(int limit) {
        authorization.requireCurrentUserPermission(PermissionCodes.Developer.MODEL_READ);
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit 必须在1到200之间");
        return jdbc.query("""
            SELECT id, status, minimum_age_days, retain_latest_per_kind, candidate_page_limit,
                   total_artifacts, database_eligible_candidate_count, database_eligible_bytes,
                   file_verified_candidate_count, reason_breakdown::text,
                   candidate_snapshot::text, added_candidate_ids::text, removed_candidate_ids::text,
                   error_code, evaluated_at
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
                measured == null ? null : measured.toInstant());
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
            String errorCode, Instant evaluatedAt) { }
}
