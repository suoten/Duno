-- Enforce acyclic menu hierarchy even for direct SQL writers.
CREATE OR REPLACE FUNCTION duno_guard_menu_parent_cycle()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    creates_cycle BOOLEAN;
BEGIN
    PERFORM pg_advisory_xact_lock(108, 1);

    IF NEW.parent_id IS NULL THEN
        RETURN NEW;
    END IF;

    IF NEW.parent_id = NEW.id THEN
        RAISE EXCEPTION 'A menu item cannot be its own parent'
            USING ERRCODE = '23514';
    END IF;

    WITH RECURSIVE ancestors(id, parent_id) AS (
        SELECT id, parent_id
          FROM duno_menu_item
         WHERE id = NEW.parent_id
        UNION
        SELECT parent.id, parent.parent_id
          FROM duno_menu_item parent
          JOIN ancestors child ON parent.id = child.parent_id
    )
    SELECT EXISTS (SELECT 1 FROM ancestors WHERE id = NEW.id)
      INTO creates_cycle;

    IF creates_cycle THEN
        RAISE EXCEPTION 'Menu hierarchy cannot contain a cycle'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_menu_parent_cycle
BEFORE INSERT OR UPDATE OF parent_id ON duno_menu_item
FOR EACH ROW
EXECUTE FUNCTION duno_guard_menu_parent_cycle();
