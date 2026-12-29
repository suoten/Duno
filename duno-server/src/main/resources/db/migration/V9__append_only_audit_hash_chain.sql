CREATE EXTENSION IF NOT EXISTS pgcrypto;

ALTER TABLE duno_security_event
    ADD COLUMN chain_position BIGINT,
    ADD COLUMN previous_hash CHAR(64),
    ADD COLUMN event_hash CHAR(64);

CREATE OR REPLACE FUNCTION duno_audit_event_digest(
    p_id BIGINT,
    p_event_type VARCHAR,
    p_actor_user_id BIGINT,
    p_subject_user_id BIGINT,
    p_detail_json JSONB,
    p_occurred_at TIMESTAMPTZ,
    p_previous_hash CHAR(64)
) RETURNS CHAR(64)
LANGUAGE SQL
IMMUTABLE
AS $$
    SELECT encode(
        digest(
            convert_to(
                jsonb_build_object(
                    'id', p_id,
                    'eventType', p_event_type,
                    'actorUserId', p_actor_user_id,
                    'subjectUserId', p_subject_user_id,
                    'detail', p_detail_json,
                    'occurredAt', to_char(p_occurred_at AT TIME ZONE 'UTC',
                                          'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                    'previousHash', p_previous_hash
                )::text,
                'UTF8'
            ),
            'sha256'
        ),
        'hex'
    )::CHAR(64);
$$;

CREATE OR REPLACE FUNCTION duno_audit_event_chain_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    last_hash CHAR(64);
    last_position BIGINT;
BEGIN
    -- Serialize chain appends so concurrent transactions cannot fork the chain.
    PERFORM pg_advisory_xact_lock(731942018);
    SELECT chain_position, event_hash INTO last_position, last_hash
      FROM duno_security_event
     WHERE event_hash IS NOT NULL
     ORDER BY chain_position DESC
     LIMIT 1;

    NEW.chain_position := COALESCE(last_position, 0) + 1;
    NEW.previous_hash := COALESCE(last_hash, repeat('0', 64)::CHAR(64));
    NEW.event_hash := duno_audit_event_digest(
        NEW.id, NEW.event_type, NEW.actor_user_id, NEW.subject_user_id,
        NEW.detail_json, NEW.occurred_at, NEW.previous_hash
    );
    RETURN NEW;
END;
$$;

-- Backfill existing rows in immutable ID order before enabling the insert trigger.
DO $$
DECLARE
    event_row RECORD;
    prior_hash CHAR(64) := repeat('0', 64)::CHAR(64);
    position_value BIGINT := 0;
BEGIN
    FOR event_row IN
        SELECT id, event_type, actor_user_id, subject_user_id, detail_json, occurred_at
          FROM duno_security_event ORDER BY id
    LOOP
        position_value := position_value + 1;
        UPDATE duno_security_event
           SET chain_position = position_value,
               previous_hash = prior_hash,
               event_hash = duno_audit_event_digest(
                   event_row.id, event_row.event_type, event_row.actor_user_id,
                   event_row.subject_user_id, event_row.detail_json,
                   event_row.occurred_at, prior_hash
               )
         WHERE id = event_row.id;
        SELECT event_hash INTO prior_hash FROM duno_security_event WHERE id = event_row.id;
    END LOOP;
END;
$$;

ALTER TABLE duno_security_event
    ALTER COLUMN chain_position SET NOT NULL,
    ADD CONSTRAINT uq_duno_security_event_chain_position UNIQUE (chain_position),
    ALTER COLUMN previous_hash SET NOT NULL,
    ALTER COLUMN event_hash SET NOT NULL;

CREATE INDEX ix_duno_security_event_chain_hash ON duno_security_event(event_hash);

CREATE TRIGGER trg_duno_security_event_chain_insert
BEFORE INSERT ON duno_security_event
FOR EACH ROW EXECUTE FUNCTION duno_audit_event_chain_insert();

CREATE OR REPLACE FUNCTION duno_audit_event_immutable()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'Duno audit events are append-only; UPDATE and DELETE are forbidden'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_duno_security_event_no_update
BEFORE UPDATE ON duno_security_event
FOR EACH ROW EXECUTE FUNCTION duno_audit_event_immutable();

CREATE TRIGGER trg_duno_security_event_no_delete
BEFORE DELETE ON duno_security_event
FOR EACH ROW EXECUTE FUNCTION duno_audit_event_immutable();

CREATE OR REPLACE FUNCTION duno_audit_event_no_truncate()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'Duno audit events are append-only; TRUNCATE is forbidden'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_duno_security_event_no_truncate
BEFORE TRUNCATE ON duno_security_event
FOR EACH STATEMENT EXECUTE FUNCTION duno_audit_event_no_truncate();
