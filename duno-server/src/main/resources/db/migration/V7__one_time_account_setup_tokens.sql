ALTER TABLE duno_user
    ADD COLUMN setup_token_hash CHAR(64),
    ADD COLUMN setup_token_expires_at TIMESTAMPTZ,
    ADD COLUMN setup_token_used_at TIMESTAMPTZ;

ALTER TABLE duno_user
    ADD CONSTRAINT ck_duno_user_setup_token_pair
    CHECK ((setup_token_hash IS NULL AND setup_token_expires_at IS NULL)
        OR (setup_token_hash IS NOT NULL AND setup_token_expires_at IS NOT NULL));

CREATE INDEX ix_duno_user_setup_token_hash
    ON duno_user(setup_token_hash)
    WHERE setup_token_hash IS NOT NULL;
