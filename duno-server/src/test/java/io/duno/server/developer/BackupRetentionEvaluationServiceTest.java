package io.duno.server.developer;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.duno.server.identity.PermissionAuthorizationService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BackupRetentionEvaluationServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final BackupRetentionService retention = mock(BackupRetentionService.class);
    private final PermissionAuthorizationService authorization = mock(PermissionAuthorizationService.class);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void recordsEvaluationAndCandidateChangesAgainstPreviousSuccessfulRun() {
        var candidate = new BackupRetentionService.RetentionCandidate(12, "local://a", "a".repeat(64),
                20, "FULL", "ATTESTED", java.time.Instant.EPOCH, 4, "MATCH", "ARCHIVE_VALID",
                0, "ELIGIBLE_PREVIEW_ONLY", true);
        var plan = new BackupRetentionService.RetentionPlan(30, 3, 100, 1, 1, 2, 40,
                List.of(new BackupRetentionService.RetentionReasonCount("ELIGIBLE_PREVIEW_ONLY", 2, 40)),
                java.time.Instant.now(), List.of(candidate), "preview only");
        when(retention.previewForSystem(30, 3, 200)).thenReturn(plan);
        when(jdbc.query(contains("FROM duno_backup_retention_evaluation"), any(RowMapper.class)))
                .thenAnswer(invocation -> {
                    RowMapper mapper = invocation.getArgument(1);
                    java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
                    when(rs.getLong("id")).thenReturn(4L);
                    when(rs.getString("candidate_snapshot")).thenReturn("[12,13]");
                    return List.of(mapper.mapRow(rs, 0));
                });
        when(jdbc.queryForObject(contains("INSERT INTO duno_backup_retention_evaluation"), any(RowMapper.class),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new BackupRetentionEvaluationService.EvaluationRun(5, "SUCCEEDED", 30, 3,
                        200, 100, 2, 40, 1, "[]", "[12]", "[]", "[13]", null, java.time.Instant.now()));

        var result = new BackupRetentionEvaluationService(jdbc, retention, authorization, mapper).evaluate();

        assertEquals("SUCCEEDED", result.status());
        verify(jdbc).queryForObject(contains("INSERT INTO duno_backup_retention_evaluation"),
                any(RowMapper.class), eq(30), eq(3), eq(200), eq(100L), eq(2L), eq(40L), eq(1L),
                anyString(), eq("[12]"), eq("[]"), eq("[13]"));
    }

    @Test
    void recordsFailedEvaluationWithoutPersistingExceptionMessage() {
        var service = new BackupRetentionEvaluationService(jdbc, retention, authorization, mapper);
        service.recordFailure(new IllegalStateException("contains sensitive details"));
        verify(jdbc).update(contains("INSERT INTO duno_backup_retention_evaluation"),
                eq(30), eq(3), eq(200), eq("IllegalStateException"));
    }

}
