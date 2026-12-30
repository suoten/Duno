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

## Restore process failure reporting

The executor enforces both a maximum stderr-log size and a wall-clock timeout. When either guard terminates the PostgreSQL restore process, the execution history retains the specific reason (log limit or timeout) instead of replacing it with the generic non-zero exit status. If the restore process exits unsuccessfully without triggering a guard, Duno records a bounded, non-sensitive generic failure explanation; raw stderr is not exposed through the API and temporary logs are removed after execution.

## Abandoned execution recovery

Each `pg_restore` process and its post-restore verification connection use a stable PostgreSQL `application_name` of `duno-restore-{executionId}`. Before reserving a new restore slot, Duno checks RUNNING records older than the configured restore timeout plus a five-minute grace period.

Duno checks `pg_stat_activity` on the isolated target database using the dedicated restore account. If the matching restore session is still active, the record remains RUNNING and the unique single-execution guard continues to block another restore. If no matching session exists, Duno closes the abandoned record as FAILED with a recovery explanation. If the target database cannot be queried, Duno fails closed and does not release the slot.

Reconciliation also runs automatically in the background. The scheduler starts 30 seconds after application startup and then runs every 60 seconds by default; both delays are configurable through `DUNO_BACKUP_RESTORE_RECONCILIATION_INITIAL_DELAY_MS` and `DUNO_BACKUP_RESTORE_RECONCILIATION_INTERVAL_MS`. The same reconciliation is still performed before a new restore is reserved, so a stale slot can be recovered immediately when an operator requests a restore.

Each application instance may run the check. The conditional `UPDATE ... WHERE status='RUNNING'` and the database's single-running constraint make concurrent reconciliation idempotent. A scheduler failure is logged and does not disable subsequent scheduled attempts. It avoids treating a long-running but connected restore as abandoned and makes an interrupted execution recoverable without deleting its immutable history.

## Live progress and timing

Migration `V34__postgres_restore_execution_progress.sql` adds a constrained progress stage, the latest heartbeat timestamp, and the final elapsed duration in milliseconds. Restore history returns these fields through the existing `GET /api/v1/developer/backup-artifacts/restores` endpoint.

A restore advances through `PREPARING`, `RESTORING`, and `VERIFYING`. While `pg_restore` is active, Duno refreshes the heartbeat every ten seconds. Terminal records use `COMPLETED` for successful restores and `FAILED` for unsuccessful restores, with the duration calculated by PostgreSQL from the recorded start and completion times. The migration enforces valid stage/status combinations and non-negative durations. This heartbeat is execution progress evidence; it does not replace the PostgreSQL activity check used by abandoned-execution reconciliation.

## Table-level snapshot failure diagnosis

Restore reports classify snapshot-baseline failures separately from other restore failures. For a per-table comparison failure, the diagnosis includes the affected table and one of:

- `ROW_COUNT`: restored row count differs from the same-export-snapshot baseline.
- `CONTENT_HASH`: row counts match but the normalized SHA-256 digest differs.
- `ROW_COUNT_AND_CONTENT`: both row count and digest differ.
- `BASELINE_MISSING`: the manifest does not contain a row-count baseline for the table.
- `BACKUP_SNAPSHOT_DIGEST_MISSING`: the manifest does not contain a usable per-table SHA-256 digest.

These fields are diagnostic evidence only. They do not weaken verification, permit a partial restore, or turn a failed restore into a successful one. The management view shows the affected table and mismatch type alongside the recommended next action.

## Consolidated restore evidence report

The read-only endpoint `GET /api/v1/developer/backup-artifacts/{artifactId}/restore-report?limit=20` consolidates the backup manifest and attestation, the latest platform-read file verification, the latest PostgreSQL archive inspection, recent actual restore executions (including stage, heartbeat, duration, and post-restore verification evidence), and recent operator-reported restore rehearsals.

The response keeps platform-observed evidence separate from operator-reported rehearsal outcomes. An operator-reported PASS is not represented as a platform-executed restore. The endpoint requires the developer model read permission, validates its bounded history limit, and does not mutate backup or audit records.

## Business relationship and audit-chain verification

Post-restore validation also requires the organization, identity, RBAC, audit, backup-verification, archive-inspection, restore-execution, and operator-rehearsal tables used by the integrity checks. It performs read-only orphan-reference checks across department hierarchy, user/role assignments, role/permission grants, user/position assignments, security-event actors and subjects, and backup/rehearsal evidence ownership.

The validator independently checks the append-only security-event chain: positions must be contiguous, each event's previous hash must link to the prior event (or the zero hash for the first event), and each stored event hash must match the database digest function. Any relationship or chain inconsistency fails the restore validation; a table row count alone is never treated as proof of data consistency.

When a relationship check fails, the report names the failing category and its violation count (for example, user-role assignments or backup-verification ownership), so an operator can identify the affected relationship class without exposing row-level personal data in the restore report.


## Structured validation evidence

Migration `V35__postgres_restore_check_evidence.sql` adds a JSONB array of per-check evidence to each restore execution. The restore report and restore-history API expose this as a JSON array named `verificationChecks`.

Each item contains a stable check name, `PASSED` or `FAILED` status, an observed value, and a diagnostic description. Evidence covers the migration version, required-table presence, unvalidated foreign-key count, each named business relationship check, the audit hash chain, and key-table row counts. All business-relationship checks run in the same validation pass, so a failure report can show multiple failing categories rather than stopping at the first one.

This evidence alone is not a substitute for a pre-backup business-data baseline. Native PostgreSQL backups now capture per-table row counts and deterministic SHA-256 content digests from the exact exported snapshot consumed by pg_dump (see Same-snapshot business baseline below). The digests detect row-content changes in the covered tables; they are not a substitute for application-specific semantic reconciliation.


## Same-snapshot business baseline

Native PostgreSQL backups export a repeatable-read database snapshot, stream every row of the required Duno business and platform tables in deterministic primary-key order, and calculate a SHA-256 digest over canonical JSONB row representations. The same pass records each table's row count. The exact exported snapshot identifier is passed to `pg_dump --snapshot`, and the exported-snapshot transaction remains open until the dump process finishes. Session settings normalize time zone, date, bytea, interval, and floating-point rendering so equivalent data produces stable representations. The manifest stores the capture timestamp, Flyway migration version, table row counts, and per-table SHA-256 digests; it does not persist the temporary snapshot identifier or business records. The digest is streamed with a bounded JDBC fetch size rather than loading whole tables into application memory. `DUNO_BACKUP_DIGEST_FETCH_SIZE` controls the JDBC fetch size (default `1000`, allowed range `1`–`10000`), while `DUNO_BACKUP_DIGEST_TIMEOUT_SECONDS` sets both the JDBC query timeout and PostgreSQL transaction-local `statement_timeout` (default `1800` seconds, allowed range `1`–`86400`). Invalid values fail closed before digest SQL runs. A timeout aborts the digest operation; it does not silently skip a table or mark the backup/restore integrity check as successful. Operators should tune these limits against table size, database capacity, and backup-window requirements. The timeout bounds each digest query rather than the entire multi-table snapshot operation, so a full snapshot can take longer than one configured timeout when several tables are processed.

Migration `V36__postgres_backup_business_snapshot.sql` stores the JSONB baseline immutably on the backup artifact; V37 permits version 2 digest manifests, and V81 permits version 3 while retaining compatibility with version 1 count-only and version 2 core-table manifests. Version 3 captures all 14 core tables plus the four backup-operational tables (alerts, append-only alert actions, SLA escalations, and user notifications) from the same exported PostgreSQL snapshot used by `pg_dump`. During isolated restore validation, Duno recomputes each covered table's row count and SHA-256 digest using the same canonicalization and ordering rules, and fails validation if either differs. Version 1 manifests retain count-only comparison and explicitly report content-digest comparison as `NOT_AVAILABLE`; version 2 continues to compare the original 14 core tables. Manually uploaded or externally registered artifacts without a same-snapshot baseline also remain `NOT_AVAILABLE`; they are never presented as content-verified.


## PostgreSQL snapshot integration coverage

The backend CI starts a real PostgreSQL 16 service. It holds a repeatable-read, read-only transaction open after exporting a snapshot, updates a probe row through a separate connection, then runs `pg_dump --snapshot` and restores the archive into a separate database. The test asserts that the restored row contains the value visible at snapshot export while the source database contains the later value. This exercises PostgreSQL's exported-snapshot import path rather than only invoking ordinary archive dump/restore commands.

The backend test suite also connects `PostgresTableDigestService` to the CI PostgreSQL instance. It verifies that inserting the same rows in a different order yields the same primary-key-ordered digest and that changing a row value changes the digest. These CI integration checks validate the PostgreSQL mechanics and Java digest implementation; they do not constitute a production disaster-recovery exercise or a full-scale performance benchmark.


## Per-table restore comparison evidence

For version 2 same-snapshot manifests, each required table now contributes a structured `business_snapshot_table_comparison` item in the restore execution's existing `verificationChecks` JSON array. Each item identifies the table and includes the baseline/restored row counts, a `rowCountMatches` flag, the baseline/restored SHA-256 values, a `sha256Matches` flag, and an overall `PASSED` or `FAILED` status. The existing restore-report endpoint exposes these items without a separate endpoint or schema migration. Operators can identify whether a table differs by count, content, or both; no row-level business data is exposed.

Version 1 manifests retain count-only evidence: the baseline digest and digest-match fields are explicitly JSON null, rather than being represented as a successful content comparison. Missing/invalid version 2 digests fail validation. The report remains read-only and keeps platform-observed results separate from operator-reported restore rehearsals.
