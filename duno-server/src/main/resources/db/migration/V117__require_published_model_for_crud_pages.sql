-- A model-backed route may only target a model with a published immutable release.
CREATE OR REPLACE FUNCTION duno_require_published_model_for_page()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.component_key = 'model-records' AND NOT EXISTS (
        SELECT 1 FROM duno_data_model
         WHERE id = NEW.model_id AND published_version > 0
    ) THEN
        RAISE EXCEPTION 'model-records page requires a model with a published release'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_duno_page_registry_published_model
BEFORE INSERT OR UPDATE OF component_key, model_id ON duno_page_registry
FOR EACH ROW EXECUTE FUNCTION duno_require_published_model_for_page();
