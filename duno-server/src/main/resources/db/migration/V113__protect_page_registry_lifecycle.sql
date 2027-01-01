-- Keep page identity/component bindings stable and enforce lifecycle guards
-- even when the registry is modified outside the application service.
CREATE OR REPLACE FUNCTION duno_guard_page_registry_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'page registry entries are retained; disable instead of deleting' USING ERRCODE = '55000';
    END IF;

    IF NEW.page_key IS DISTINCT FROM OLD.page_key THEN
        RAISE EXCEPTION 'registered page keys are immutable' USING ERRCODE = '55000';
    END IF;

    IF NEW.component_key IS DISTINCT FROM OLD.component_key THEN
        RAISE EXCEPTION 'registered component keys are immutable' USING ERRCODE = '55000';
    END IF;

    IF NEW.row_version <> OLD.row_version + 1 THEN
        RAISE EXCEPTION 'page registry updates must advance the row version exactly once' USING ERRCODE = '55000';
    END IF;

    IF NEW.status = 'DISABLED' AND OLD.status <> 'DISABLED'
       AND EXISTS (
           SELECT 1 FROM duno_menu_item
            WHERE page_key = OLD.page_key AND status = 'ACTIVE'
       ) THEN
        RAISE EXCEPTION 'cannot disable a page referenced by an active menu' USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_page_registry_mutation_guard
BEFORE UPDATE OR DELETE ON duno_page_registry
FOR EACH ROW EXECUTE FUNCTION duno_guard_page_registry_mutation();

CREATE OR REPLACE FUNCTION duno_reject_page_registry_truncate()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'page registry cannot be truncated' USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_duno_page_registry_no_truncate
BEFORE TRUNCATE ON duno_page_registry
FOR EACH STATEMENT EXECUTE FUNCTION duno_reject_page_registry_truncate();
