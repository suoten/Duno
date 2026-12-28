-- Enforce core metadata invariants even if a future writer bypasses the service layer.
ALTER TABLE duno_data_model
    ADD CONSTRAINT ck_duno_data_model_name
        CHECK (length(btrim(model_name)) BETWEEN 1 AND 128);

ALTER TABLE duno_data_model_field
    ADD CONSTRAINT ck_duno_data_model_field_reserved
        CHECK (field_code NOT IN (
            'id', 'created_at', 'updated_at', 'created_by', 'updated_by',
            'deleted_at', 'tenant_id', 'version'
        )),
    ADD CONSTRAINT ck_duno_data_model_field_name
        CHECK (length(btrim(field_name)) BETWEEN 1 AND 128),
    ADD CONSTRAINT ck_duno_data_model_field_sort_order
        CHECK (sort_order >= 0);
