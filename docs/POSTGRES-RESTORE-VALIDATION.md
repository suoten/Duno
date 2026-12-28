# PostgreSQL isolated restore verification

After `pg_restore` exits successfully, Duno performs a read-only verification against the configured isolated restore database before marking the restore execution as successful.

## Verification gates

- The target database must contain a successful Flyway migration history.
- Its latest successful migration version must exactly match the version of the application database running this Duno instance. A mismatch is reported as incompatible; Duno does not silently migrate the restored database.
- Required platform tables must exist in the `public` schema: users, roles, permissions, role grants, security events, backup artifacts, and restore execution history.
- PostgreSQL must report zero unvalidated foreign-key constraints.
- The report records the row counts of those key tables as evidence. Empty tables are allowed; the counts are evidence, not arbitrary minimum thresholds.

The verification connection uses the separately configured restore-target URL and credentials and is opened read-only. The verification step does not run migrations or modify restored data.

## Execution history

Migration `V33__postgres_restore_verification_report.sql` adds verification status, completion time, checked table count, migration version, and a bounded detail field to `duno_backup_restore_execution`.

A restore is marked `SUCCEEDED` only when both `pg_restore` and the post-restore verification pass. If the archive restore succeeds but verification fails, the execution is recorded as `FAILED`, with the verification result retained in history. Failures before the verification phase remain `NOT_RUN`.

The restore API result and restore-history API expose the verification status and evidence fields. This verification is a schema/constraint gate and key-table row-count report; it is not a substitute for application-specific business reconciliation or a production disaster-recovery exercise.

## Configuration

The verification uses the existing `DUNO_BACKUP_RESTORE_TARGET_URL`, `DUNO_BACKUP_RESTORE_TARGET_USERNAME`, and `DUNO_BACKUP_RESTORE_TARGET_PASSWORD` settings. The target account needs read access to the listed tables, Flyway history, and PostgreSQL constraint catalog.
