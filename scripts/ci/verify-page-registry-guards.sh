#!/usr/bin/env bash
set -euo pipefail

psql --host localhost --username duno --dbname duno_migration_test --set ON_ERROR_STOP=1 <<'SQL'
DO $page_registry_guards$
DECLARE
    v_version BIGINT;
BEGIN
    INSERT INTO duno_page_registry(page_key, route_path, component_key, page_label)
    VALUES ('ci_registry_probe', '/app/ci-registry-probe', 'overview', 'CI registry probe');

    BEGIN
        UPDATE duno_page_registry
           SET component_key = 'identity', row_version = 1
         WHERE page_key = 'ci_registry_probe';
        RAISE EXCEPTION 'Expected component binding mutation to be rejected';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    UPDATE duno_page_registry
       SET status = 'DISABLED', row_version = 1
     WHERE page_key = 'ci_registry_probe';

    BEGIN
        INSERT INTO duno_menu_item(menu_code, menu_label, icon_code, page_key, sort_order)
        VALUES ('ci_registry_probe_disabled_menu', 'Disabled registry menu', 'test', 'ci_registry_probe', 99998);
        RAISE EXCEPTION 'Expected disabled page registration to prevent menu activation';
    EXCEPTION WHEN SQLSTATE '23514' THEN NULL;
    END;

    UPDATE duno_page_registry
       SET status = 'ACTIVE', row_version = 2
     WHERE page_key = 'ci_registry_probe';

    INSERT INTO duno_menu_item(menu_code, menu_label, icon_code, page_key, sort_order)
    VALUES ('ci_registry_probe_menu', 'CI registry probe menu', 'test', 'ci_registry_probe', 99999);

    BEGIN
        INSERT INTO duno_menu_item(menu_code, menu_label, icon_code, page_key, sort_order)
        VALUES ('ci_duplicate_page_menu', 'Duplicate route menu', 'test', 'overview', 99997);
        RAISE EXCEPTION 'Expected a registered page to have at most one menu entry';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    BEGIN
        UPDATE duno_page_registry
           SET status = 'DISABLED', row_version = 3
         WHERE page_key = 'ci_registry_probe';
        RAISE EXCEPTION 'Expected active menu reference to prevent page disable';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    BEGIN
        UPDATE duno_page_registry
           SET route_path = '/app/changed', row_version = 2
         WHERE page_key = 'ci_registry_probe';
        RAISE EXCEPTION 'Expected row version to advance exactly once';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    BEGIN
        DELETE FROM duno_page_registry WHERE page_key = 'ci_registry_probe';
        RAISE EXCEPTION 'Expected page registry deletion to be rejected';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    BEGIN
        EXECUTE 'TRUNCATE TABLE duno_page_registry CASCADE';
        RAISE EXCEPTION 'Expected page registry truncation to be rejected';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    SELECT row_version INTO v_version
      FROM duno_page_registry WHERE page_key = 'ci_registry_probe';
    IF v_version <> 2 THEN
        RAISE EXCEPTION 'Unexpected page registry version after rejected mutations: %', v_version;
    END IF;
    IF (SELECT component_key FROM duno_page_registry WHERE page_key = 'ci_registry_probe') <> 'overview' THEN
        RAISE EXCEPTION 'Component allowlist binding changed unexpectedly';
    END IF;

    DELETE FROM duno_menu_item WHERE menu_code = 'ci_registry_probe_menu';

    INSERT INTO duno_data_model(model_code, model_name, published_version)
    VALUES ('ci_page_model', 'CI page model', 1);

    INSERT INTO duno_page_registry(page_key, route_path, component_key, model_id, page_label)
    SELECT 'ci_model_page', '/app/ci-model-page', 'model-records', id, 'CI model page'
      FROM duno_data_model WHERE model_code = 'ci_page_model';

    BEGIN
        INSERT INTO duno_page_registry(page_key, route_path, component_key, model_id, page_label)
        SELECT 'ci_model_page_duplicate', '/app/ci-model-page-duplicate', 'model-records', id, 'Duplicate model page'
          FROM duno_data_model WHERE model_code = 'ci_page_model';
        RAISE EXCEPTION 'Expected one registered CRUD page per model';
    EXCEPTION WHEN unique_violation THEN NULL;
    END;

    BEGIN
        UPDATE duno_page_registry SET model_id = NULL, row_version = 1
         WHERE page_key = 'ci_model_page';
        RAISE EXCEPTION 'Expected model page binding to be immutable';
    EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
    END;

    BEGIN
        INSERT INTO duno_page_registry(page_key, route_path, component_key, model_id, page_label)
        SELECT 'ci_invalid_model_binding', '/app/ci-invalid-model-binding', 'overview', id, 'Invalid model binding'
          FROM duno_data_model WHERE model_code = 'ci_page_model';
        RAISE EXCEPTION 'Expected non-model component model binding to be rejected';
    EXCEPTION WHEN check_violation THEN NULL;
    END;

    INSERT INTO duno_data_model(model_code, model_name, published_version)
    VALUES ('ci_unpublished_page_model', 'CI unpublished model', 0);

    BEGIN
        INSERT INTO duno_page_registry(page_key, route_path, component_key, model_id, page_label)
        SELECT 'ci_unpublished_model_page', '/app/ci-unpublished-model-page', 'model-records', id, 'Unpublished model page'
          FROM duno_data_model WHERE model_code = 'ci_unpublished_page_model';
        RAISE EXCEPTION 'Expected unpublished model page registration to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN NULL;
    END;
END
$page_registry_guards$;
SQL
