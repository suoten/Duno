-- Bind safe page registrations to published data models for generated CRUD pages.
ALTER TABLE duno_page_registry
    ADD COLUMN model_id BIGINT REFERENCES duno_data_model(id) ON DELETE RESTRICT;

ALTER TABLE duno_page_registry
    DROP CONSTRAINT ck_duno_page_registry_component,
    ADD CONSTRAINT ck_duno_page_registry_component CHECK (
        component_key IN ('overview', 'identity', 'security', 'developer', 'backups', 'audit', 'model-records')
    ),
    ADD CONSTRAINT ck_duno_page_registry_model_binding CHECK (
        (component_key = 'model-records' AND model_id IS NOT NULL)
        OR (component_key <> 'model-records' AND model_id IS NULL)
    );

CREATE UNIQUE INDEX uq_duno_page_registry_model_page
    ON duno_page_registry(model_id)
    WHERE component_key = 'model-records';

CREATE INDEX ix_duno_page_registry_model_id
    ON duno_page_registry(model_id)
    WHERE model_id IS NOT NULL;

CREATE OR REPLACE FUNCTION duno_guard_page_registry_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(108, 1);

    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'page registry entries are retained; disable instead of deleting'
            USING ERRCODE = '55000';
    END IF;

    IF NEW.page_key IS DISTINCT FROM OLD.page_key THEN
        RAISE EXCEPTION 'registered page keys are immutable' USING ERRCODE = '55000';
    END IF;

    IF NEW.component_key IS DISTINCT FROM OLD.component_key THEN
        RAISE EXCEPTION 'registered component keys are immutable' USING ERRCODE = '55000';
    END IF;

    IF NEW.model_id IS DISTINCT FROM OLD.model_id THEN
        RAISE EXCEPTION 'registered model bindings are immutable' USING ERRCODE = '55000';
    END IF;

    IF NEW.row_version <> OLD.row_version + 1 THEN
        RAISE EXCEPTION 'page registry updates must advance the row version exactly once'
            USING ERRCODE = '55000';
    END IF;

    IF NEW.status = 'DISABLED' AND OLD.status <> 'DISABLED'
       AND EXISTS (
           SELECT 1 FROM duno_menu_item
            WHERE page_key = OLD.page_key AND status = 'ACTIVE'
       ) THEN
        RAISE EXCEPTION 'cannot disable a page referenced by an active menu'
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;
