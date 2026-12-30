-- Permit same-snapshot v3 manifests that include backup operational data digests.
ALTER TABLE duno_backup_artifact
    DROP CONSTRAINT ck_duno_backup_artifact_business_snapshot;

ALTER TABLE duno_backup_artifact
    ADD CONSTRAINT ck_duno_backup_artifact_business_snapshot
        CHECK (
            business_snapshot IS NULL
            OR (
                jsonb_typeof(business_snapshot) = 'object'
                AND business_snapshot->>'formatVersion' IN ('1', '2', '3')
                AND jsonb_typeof(business_snapshot->'tableRowCounts') = 'object'
                AND business_snapshot->>'migrationVersion' IS NOT NULL
                AND business_snapshot->>'capturedAt' IS NOT NULL
                AND (
                    business_snapshot->>'formatVersion' = '1'
                    OR jsonb_typeof(business_snapshot->'tableRowSha256') = 'object'
                )
            )
        );
