CREATE TABLE duno_backup_execution (
    id BIGSERIAL PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    backup_artifact_id BIGINT REFERENCES duno_backup_artifact(id),
    started_by BIGINT NOT NULL REFERENCES duno_user(id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    detail VARCHAR(500) NOT NULL DEFAULT '',
    CONSTRAINT ck_duno_backup_execution_status CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT ck_duno_backup_execution_completion CHECK (
        (status = 'RUNNING' AND completed_at IS NULL AND backup_artifact_id IS NULL)
        OR (status = 'SUCCEEDED' AND completed_at IS NOT NULL AND backup_artifact_id IS NOT NULL)
        OR (status = 'FAILED' AND completed_at IS NOT NULL AND backup_artifact_id IS NULL)
    )
);

CREATE INDEX idx_duno_backup_execution_history ON duno_backup_execution (id DESC);