-- Serialize direct SQL lifecycle changes with the same catalog lock used by
-- application services, closing races between page disable and menu activation.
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

CREATE OR REPLACE FUNCTION duno_guard_menu_active_page_registry()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(108, 1);

    IF NEW.status = 'ACTIVE' AND NOT EXISTS (
        SELECT 1 FROM duno_page_registry
         WHERE page_key = NEW.page_key AND status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION 'active menu items must reference an active registered page'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_menu_active_page_registry
BEFORE INSERT OR UPDATE OF status, page_key ON duno_menu_item
FOR EACH ROW EXECUTE FUNCTION duno_guard_menu_active_page_registry();
