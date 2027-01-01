#!/usr/bin/env bash
set -euo pipefail

psql --host localhost --username duno --dbname duno_migration_test --set ON_ERROR_STOP=1 <<'SQL'
DO $cleanup_authorization$
DECLARE
    v_policy_author BIGINT;
    v_policy_reviewer BIGINT;
    v_requester BIGINT;
    v_batch_reviewer BIGINT;
    v_preflight_actor BIGINT;
    v_authorizer BIGINT;
    v_model_id BIGINT;
    v_policy_id BIGINT;
    v_stale_batch_id BIGINT;
    v_current_batch_id BIGINT;
    v_decision_id BIGINT;
    v_ready_preflight_id BIGINT;
    v_current_preflight_id BIGINT;
    v_cleanup_task_id BIGINT;
    v_release_sha CHAR(64) := repeat('a', 64);
    v_snapshot_sha CHAR(64) := repeat('b', 64);
BEGIN
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_policy_author', 'unused', 'CI cleanup policy author', 'ACTIVE')
    RETURNING id INTO v_policy_author;
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_policy_reviewer', 'unused', 'CI cleanup policy reviewer', 'ACTIVE')
    RETURNING id INTO v_policy_reviewer;
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_requester', 'unused', 'CI cleanup requester', 'ACTIVE')
    RETURNING id INTO v_requester;
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_batch_reviewer', 'unused', 'CI cleanup batch reviewer', 'ACTIVE')
    RETURNING id INTO v_batch_reviewer;
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_preflight_actor', 'unused', 'CI cleanup preflight actor', 'ACTIVE')
    RETURNING id INTO v_preflight_actor;
    INSERT INTO duno_user (username, password_hash, display_name, status)
    VALUES ('ci_cleanup_authorizer', 'unused', 'CI cleanup authorizer', 'ACTIVE')
    RETURNING id INTO v_authorizer;

    INSERT INTO duno_data_model (model_code, model_name)
    VALUES ('ci_cleanup_auth_guard', 'CI cleanup authorization guard')
    RETURNING id INTO v_model_id;

    INSERT INTO duno_data_model_retention_policy_version
        (model_id, version, minimum_age_days, proposed_by, reason)
    VALUES (v_model_id, 1, 90, v_policy_author, 'CI authorization guard fixture')
    RETURNING id INTO v_policy_id;
    INSERT INTO duno_data_model_retention_policy_approval
        (policy_version_id, decision, decided_by, decision_note)
    VALUES (v_policy_id, 'APPROVED', v_policy_reviewer, 'CI approved policy');

    INSERT INTO duno_data_model_cleanup_batch
        (model_id, retention_policy_version_id, release_number, release_sha256,
         minimum_age_days, candidate_snapshot, snapshot_sha256, candidate_count,
         requested_by, requester_scope_all, requester_scope_department,
         requester_scope_department_tree)
    VALUES (v_model_id, v_policy_id, 1, v_release_sha, 90,
            '[{"recordId":1}]'::jsonb, v_snapshot_sha, 1,
            v_requester, TRUE, FALSE, FALSE)
    RETURNING id INTO v_stale_batch_id;
    INSERT INTO duno_data_model_cleanup_batch_decision
        (cleanup_batch_id, decision, decided_by, decision_note)
    VALUES (v_stale_batch_id, 'APPROVED', v_batch_reviewer, 'CI approved batch')
    RETURNING id INTO v_decision_id;

    INSERT INTO duno_data_model_cleanup_preflight
        (cleanup_batch_id, cleanup_batch_decision_id, model_id,
         retention_policy_version_id, release_number, release_sha256,
         approved_snapshot_sha256, checked_snapshot_sha256, checked_candidate_count,
         preflight_status, blockers_json, performed_by, performed_at)
    VALUES (v_stale_batch_id, v_decision_id, v_model_id, v_policy_id, 1, v_release_sha,
            v_snapshot_sha, v_snapshot_sha, 1, 'READY_FOR_REVIEW', '[]'::jsonb,
            v_preflight_actor, CURRENT_TIMESTAMP - INTERVAL '2 minutes')
    RETURNING id INTO v_ready_preflight_id;

    INSERT INTO duno_data_model_cleanup_preflight
        (cleanup_batch_id, cleanup_batch_decision_id, model_id,
         retention_policy_version_id, release_number, release_sha256,
         approved_snapshot_sha256, checked_snapshot_sha256, checked_candidate_count,
         preflight_status, blockers_json, performed_by, performed_at)
    VALUES (v_stale_batch_id, v_decision_id, v_model_id, v_policy_id, 1, v_release_sha,
            v_snapshot_sha, repeat('c', 64), 0, 'BLOCKED', '["candidate_set_changed"]'::jsonb,
            v_preflight_actor, CURRENT_TIMESTAMP)
    RETURNING id INTO v_current_preflight_id;

    BEGIN
        INSERT INTO duno_data_model_cleanup_execution_authorization
            (cleanup_batch_id, cleanup_preflight_id, cleanup_batch_decision_id,
             model_id, retention_policy_version_id, release_number, release_sha256,
             snapshot_sha256, candidate_count, authorized_by, authorization_note)
        VALUES (v_stale_batch_id, v_ready_preflight_id, v_decision_id,
                v_model_id, v_policy_id, 1, v_release_sha, v_snapshot_sha,
                1, v_authorizer, 'must reject stale preflight');
        RAISE EXCEPTION 'Expected stale READY preflight authorization to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN
        NULL;
    END;

    INSERT INTO duno_data_model_cleanup_batch
        (model_id, retention_policy_version_id, release_number, release_sha256,
         minimum_age_days, candidate_snapshot, snapshot_sha256, candidate_count,
         requested_by, requester_scope_all, requester_scope_department,
         requester_scope_department_tree)
    VALUES (v_model_id, v_policy_id, 1, v_release_sha, 90,
            '[{"recordId":2}]'::jsonb, repeat('d', 64), 1,
            v_requester, TRUE, FALSE, FALSE)
    RETURNING id INTO v_current_batch_id;
    INSERT INTO duno_data_model_cleanup_batch_decision
        (cleanup_batch_id, decision, decided_by, decision_note)
    VALUES (v_current_batch_id, 'APPROVED', v_batch_reviewer, 'CI approved current batch')
    RETURNING id INTO v_decision_id;

    INSERT INTO duno_data_model_cleanup_preflight
        (cleanup_batch_id, cleanup_batch_decision_id, model_id,
         retention_policy_version_id, release_number, release_sha256,
         approved_snapshot_sha256, checked_snapshot_sha256, checked_candidate_count,
         preflight_status, blockers_json, performed_by)
    VALUES (v_current_batch_id, v_decision_id, v_model_id, v_policy_id, 1, v_release_sha,
            repeat('d', 64), repeat('d', 64), 1, 'READY_FOR_REVIEW', '[]'::jsonb,
            v_preflight_actor)
    RETURNING id INTO v_current_preflight_id;

    INSERT INTO duno_data_model_cleanup_execution_authorization
        (cleanup_batch_id, cleanup_preflight_id, cleanup_batch_decision_id,
         model_id, retention_policy_version_id, release_number, release_sha256,
         snapshot_sha256, candidate_count, authorized_by, authorization_note)
    VALUES (v_current_batch_id, v_current_preflight_id, v_decision_id,
            v_model_id, v_policy_id, 1, v_release_sha, repeat('d', 64),
            1, v_authorizer, 'current preflight authorization fixture');

    BEGIN
        INSERT INTO duno_data_model_cleanup_preflight
            (cleanup_batch_id, cleanup_batch_decision_id, model_id,
             retention_policy_version_id, release_number, release_sha256,
             approved_snapshot_sha256, checked_snapshot_sha256, checked_candidate_count,
             preflight_status, blockers_json, performed_by)
        VALUES (v_current_batch_id, v_decision_id, v_model_id, v_policy_id, 1, v_release_sha,
                repeat('d', 64), repeat('e', 64), 0, 'BLOCKED',
                '["late_recheck"]'::jsonb, v_preflight_actor);
        RAISE EXCEPTION 'Expected post-authorization preflight insertion to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN
        NULL;
    END;

    IF NOT EXISTS (
        SELECT 1 FROM duno_data_model_cleanup_execution_authorization
         WHERE cleanup_batch_id = v_current_batch_id
           AND cleanup_preflight_id = v_current_preflight_id
           AND physical_deletion_enabled = FALSE
    ) THEN
        RAISE EXCEPTION 'Expected immutable, fail-closed authorization record';
    END IF;

    INSERT INTO duno_data_model_cleanup_task
        (cleanup_batch_id, execution_authorization_id, created_by, task_note)
    SELECT v_current_batch_id, id, v_batch_reviewer, 'CI lifecycle task fixture'
      FROM duno_data_model_cleanup_execution_authorization
     WHERE cleanup_batch_id = v_current_batch_id
    RETURNING id INTO v_cleanup_task_id;

    IF (SELECT to_status FROM duno_data_model_cleanup_task_event
         WHERE cleanup_task_id = v_cleanup_task_id ORDER BY id LIMIT 1) <> 'CREATED' THEN
        RAISE EXCEPTION 'Expected task creation to append initial CREATED event';
    END IF;

    INSERT INTO duno_data_model_cleanup_task_event
        (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
    VALUES (v_cleanup_task_id, 'CREATED', 'PREPARING', v_preflight_actor,
            'CI begins non-destructive preparation');
    INSERT INTO duno_data_model_cleanup_task_event
        (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
    VALUES (v_cleanup_task_id, 'PREPARING', 'PREPARED', v_preflight_actor,
            'CI preparation completed without deletion');

    BEGIN
        INSERT INTO duno_data_model_cleanup_task_event
            (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
        VALUES (v_cleanup_task_id, 'PREPARED', 'EXECUTING', v_preflight_actor,
                'must never enable physical deletion');
        RAISE EXCEPTION 'Expected execution state to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN
        NULL;
    END;

    BEGIN
        INSERT INTO duno_data_model_cleanup_task_event
            (cleanup_task_id, from_status, to_status, actor_user_id, event_note)
        VALUES (v_cleanup_task_id, 'PREPARED', 'PREPARING', v_preflight_actor,
                'must reject invalid backwards transition');
        RAISE EXCEPTION 'Expected invalid backwards transition to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN
        NULL;
    END;

    BEGIN
        UPDATE duno_data_model_cleanup_task_event
           SET event_note = 'tampered'
         WHERE cleanup_task_id = v_cleanup_task_id;
        RAISE EXCEPTION 'Expected cleanup task event mutation to be rejected';
    EXCEPTION WHEN SQLSTATE '23514' THEN
        NULL;
    END;
END
$cleanup_authorization$;
SQL
