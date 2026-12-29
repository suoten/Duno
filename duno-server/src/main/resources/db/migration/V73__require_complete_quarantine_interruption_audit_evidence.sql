-- Require complete, typed recovery evidence for system interruption audit events.
-- The execution id is a PostgreSQL BIGINT identity, not an arbitrary string.
ALTER TABLE duno_security_event
    ADD CONSTRAINT ck_duno_quarantine_delete_interrupted_audit_evidence CHECK (
        event_type <> 'BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED'
        OR COALESCE((
            jsonb_typeof(detail_json -> 'deletionRequestId') = 'number'
            AND detail_json ->> 'deletionRequestId' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'deletionExecutionId') = 'number'
            AND detail_json ->> 'deletionExecutionId' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'quarantineId') = 'number'
            AND detail_json ->> 'quarantineId' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'backupArtifactId') = 'number'
            AND detail_json ->> 'backupArtifactId' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'evaluationId') = 'number'
            AND detail_json ->> 'evaluationId' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'expectedSizeBytes') = 'number'
            AND detail_json ->> 'expectedSizeBytes' ~ '^[1-9][0-9]*$'
            AND jsonb_typeof(detail_json -> 'expectedSha256') = 'string'
            AND detail_json ->> 'expectedSha256' ~ '^[0-9a-f]{64}$'
            AND jsonb_typeof(detail_json -> 'reason') = 'string'
            AND length(btrim(detail_json ->> 'reason')) > 0
            AND jsonb_typeof(detail_json -> 'recoveryAssessment') = 'string'
            AND length(btrim(detail_json ->> 'recoveryAssessment')) > 0
            AND (
                (detail_json -> 'observedSha256' = 'null'::jsonb
                 AND detail_json -> 'observedSizeBytes' = 'null'::jsonb)
                OR
                (jsonb_typeof(detail_json -> 'observedSha256') = 'string'
                 AND detail_json ->> 'observedSha256' ~ '^[0-9a-f]{64}$'
                 AND jsonb_typeof(detail_json -> 'observedSizeBytes') = 'number'
                 AND detail_json ->> 'observedSizeBytes' ~ '^[0-9]+$')
            )
        ), FALSE)
    );
