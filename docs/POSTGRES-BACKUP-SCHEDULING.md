# Scheduled PostgreSQL full backups

Duno supports an opt-in cron schedule for native PostgreSQL full backups. Scheduling is disabled by default; existing manual backup execution remains unchanged.

## Configuration

Set the following environment variables on the Duno server:

- `DUNO_BACKUP_SCHEDULE_CRON`: a Spring six-field cron expression. Example: `0 0 2 * * *` runs daily at 02:00 in the server's configured time zone. Leave unset (the default `-`) to disable scheduled execution.
- `DUNO_BACKUP_SCHEDULED_ACTOR_USERNAME`: an existing, active Duno account that has the `developer.model.manage` permission. The scheduler checks the account and permission in the database immediately before each run. It does not impersonate an HTTP user or bypass RBAC.

For example:

```dotenv
DUNO_BACKUP_SCHEDULE_CRON=0 0 2 * * *
DUNO_BACKUP_SCHEDULED_ACTOR_USERNAME=backup-service
```

Create a dedicated service account, grant only the permissions required for backup management, and protect its credentials according to the deployment's normal identity-management policy. The actor is recorded in the immutable backup execution history and related audit evidence.

## Execution behavior

Each scheduled occurrence invokes the same full-backup pipeline as the manual API: it exports a repeatable-read PostgreSQL snapshot, computes the same-snapshot table baseline, runs `pg_dump`, verifies the resulting file digest, atomically publishes the archive, registers the attested artifact, and records execution history.

Failures are logged without exposing database credentials or raw PostgreSQL stderr. The scheduler raises the `BACKUP_SCHEDULED_EXECUTION_FAILED` operational alert and retries on the next cron occurrence; a later successful run resolves that alert. A failed occurrence does not automatically delete or overwrite earlier backup artifacts.

The scheduler does not perform retention deletion. Retention evaluation, reservations, quarantine, independent deletion approval, and deletion execution remain separate lifecycle steps.

## Operational checks

Before enabling the cron:

1. Configure and verify the local backup storage root and free capacity.
2. Ensure `pg_dump` is installed and compatible with the PostgreSQL server.
3. Configure `DUNO_BACKUP_EXECUTION_TIMEOUT` and `DUNO_BACKUP_SNAPSHOT_MAX_IDLE`; the latter must exceed the former by at least five minutes.
4. Confirm the service actor is active and has `developer.model.manage`.
5. Review backup execution history and operational alerts after the first scheduled run.

The cron is evaluated independently by each application instance, but every occurrence first acquires a PostgreSQL session-level advisory lock. Only the instance holding that lock may start the backup; other instances skip the occurrence. The lock is released in a `finally` block and also released automatically if the database session closes. The backup execution record and reconciliation mechanisms remain the source of execution history.
