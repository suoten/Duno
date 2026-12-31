-- Preserve migration task event evidence against row-level mutation and table truncation.
-- Existing row triggers reject UPDATE/DELETE; TRUNCATE requires its own statement trigger.
CREATE TRIGGER trg_duno_model_migration_task_event_no_truncate
    BEFORE TRUNCATE ON duno_data_model_migration_task_event
    FOR EACH STATEMENT
    EXECUTE FUNCTION duno_reject_model_migration_task_event_mutation();
