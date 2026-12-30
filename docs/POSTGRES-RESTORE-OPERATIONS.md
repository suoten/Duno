# PostgreSQL restore operations and failure diagnosis

## Restore report failure diagnosis

The restore report includes a structured `failureDiagnosis` for failed executions. It is derived from the recorded execution stage and platform verification checks; successful executions return no failure diagnosis.

| Category | Recommended operator action |
|---|---|
| `RESTORE_PREPARATION_FAILED` | Check archive readability, the witnessed SHA-256/size, storage permissions, and isolated restore connection configuration. |
| `PG_RESTORE_FAILED` | Check PostgreSQL client/server compatibility, target-database permissions, disk space, and that the failed restore transaction rolled back. |
| `MIGRATION_VERSION_MISMATCH` | Use a full backup compatible with the currently deployed Flyway migration version. |
| `REQUIRED_TABLE_MISSING` | Inspect the archive and restore logs; verify required platform tables exist in the isolated target. |
| `FOREIGN_KEY_VALIDATION_FAILED` | Investigate invalid foreign keys and data integrity. Do not bypass validation by disabling constraints. |
| `AUDIT_CHAIN_INTEGRITY_FAILED` | Isolate the restore result and investigate audit-chain integrity. Do not rewrite hashes to hide discrepancies. |
| `BACKUP_SNAPSHOT_MISMATCH` | Confirm the selected backup and snapshot manifest, then repeat file verification and isolated restore. |
| `POST_RESTORE_VALIDATION_FAILED` | Review the individual verification evidence and correct the schema/data issue before restoring again into a fresh isolated target. |

The diagnosis intentionally contains safe operational guidance, not raw SQL, database credentials, row contents, or process stderr. It is guidance, not an automatic repair.

## Backup and snapshot timeout relationship

Before a full backup starts, Duno requires `DUNO_BACKUP_SNAPSHOT_MAX_IDLE` to be at least five minutes longer than `DUNO_BACKUP_EXECUTION_TIMEOUT`. The extra margin allows the exported snapshot transaction to remain available through process shutdown and cleanup. Equality at the five-minute margin is accepted; a shorter value fails before a backup execution record or database connection is created.

The snapshot idle setting remains bounded to PT1M–PT24H. With the default `PT2H5M`, the configured backup execution timeout must therefore be no longer than two hours. If the backup timeout is increased, raise the snapshot idle setting accordingly without exceeding the 24-hour safety bound.

## Exported snapshot transaction lifetime

A full backup holds the exported PostgreSQL snapshot transaction open while `pg_dump --snapshot` consumes it. This preserves one consistent data view, but long-lived transactions can delay vacuum cleanup.

- The exporter connection is tagged with the execution-scoped PostgreSQL `application_name=duno-backup-{executionId}`, so operators can identify it alongside the matching `pg_dump` session in `pg_stat_activity`.
- `idle_in_transaction_session_timeout` bounds the exporter connection's idle lifetime. Configure `DUNO_BACKUP_SNAPSHOT_MAX_IDLE`; the default is `PT2H5M`, and accepted values are PT1M through PT24H.
- The backup execution logs the exported snapshot age every 60 seconds while `pg_dump` is running.
- The setting is transaction-local and is applied only after the baseline digest has been captured. The connection is still explicitly rolled back and closed when the backup finishes or fails.

For operational inspection, query PostgreSQL `pg_stat_activity` for the execution-specific `application_name = 'duno-backup-{executionId}'` and review `xact_start`, `state`, and `backend_xmin`. A long-running exported snapshot should be investigated alongside backup execution duration and vacuum progress. Do not terminate the backend manually unless the corresponding backup is known to have been stopped; ending the exporter invalidates the snapshot required by `pg_dump`.

## Backup execution progress and history

The database backup execution history exposes a stage, last heartbeat, elapsed duration, and database-calculated `heartbeatAgeMs`. Stages are `PREPARING`, `SNAPSHOTTING`, `DUMPING`, and `FINALIZING`; terminal stages are `COMPLETED` and `FAILED`. While `pg_dump` is running, Duno refreshes the heartbeat every 10 seconds. The execution history endpoint `GET /api/v1/developer/backup-artifacts/executions` returns these fields so operators can distinguish snapshot capture, archive generation, and final artifact registration.

`heartbeatAgeMs` is calculated by PostgreSQL at query time and reports the age of the last recorded heartbeat in milliseconds. It is populated only for `RUNNING` records; terminal records return `null`. It is telemetry, not a stale-task verdict; operators should interpret it together with status and PostgreSQL activity. The restore history and consolidated restore report expose the same field.

The heartbeat is an execution-progress signal, not a database liveness guarantee. A stale heartbeat should be investigated together with the execution status and PostgreSQL activity; it must not be treated as proof that a backup process is safe to terminate.

## Backup execution reconciliation

Backup workers identify both their `pg_dump` process and exported-snapshot transaction with the execution-scoped application name `duno-backup-{executionId}`. A scheduled reconciler checks executions whose heartbeat is older than the configured backup timeout plus a five-minute grace period. It releases a stale RUNNING row only when neither that execution's `pg_dump` session nor its exported-snapshot transaction is visible in `pg_stat_activity`. The final update rechecks heartbeat age in SQL, so a heartbeat refreshed after the initial candidate scan prevents reclamation. A daemon heartbeat runs throughout preparation, snapshot capture, dump, and finalization; it stops when the execution leaves RUNNING or the worker exits. For compatibility with workers started before execution-scoped snapshot names were introduced, the reconciler also treats the legacy `duno-backup-snapshot` application name as active.

If PostgreSQL activity cannot be inspected, reconciliation fails closed and leaves the execution row RUNNING. The scheduler retries on its next interval. Operators can tune the schedule with `DUNO_BACKUP_RECONCILIATION_INTERVAL_MS` and `DUNO_BACKUP_RECONCILIATION_INITIAL_DELAY_MS`; these settings do not change the stale timeout or grace period.

The snapshot connection receives its execution-scoped name using a validated PostgreSQL application-name value; callers cannot inject SQL through this setting. Activity inspection uses the application's configured JDBC connection, so it does not introduce a second credential path. Reconciliation tests cover active connections, confirmed absence, and database-inspection failures.

The process is also forcibly terminated from the execution method's `finally` path if a stage update or another operation fails after `pg_dump` has started. This prevents an in-process worker from leaving an untracked child process behind.


## Backup retention preview

The developer backup workspace exposes `GET /api/v1/developer/backup-artifacts/retention-plan`. Its default preview policy keeps at least 30 days of backups and the newest three artifacts of each backup kind. Operators may request another preview using `minimumAgeDays` (1–3650), `retainLatestPerKind` (1–100), and `limit` (1–200).

A backup is listed as a cleanup candidate only when it is older than the minimum age, outside the newest retained set for its kind, has an `ATTESTED` manifest, its latest platform file verification is `MATCH`, its latest archive inspection is `ARCHIVE_VALID`, it has no restore execution history, and it uses the configured local `local://` storage scheme. The preview also reports why other artifacts are retained.

This endpoint is deliberately read-only. It does not delete files, alter append-only artifact manifests, or remove audit evidence. The candidate list is a safety assessment, not authorization to delete. Physical cleanup requires a separate audited lifecycle design that coordinates with restore execution and preserves historical evidence.


The retention preview response distinguishes the total number of registered artifacts from the number of rows returned by the bounded preview query. The UI allows operators to change the minimum age and per-kind keep count before requesting a fresh preview; these values are validated both in the browser and by the API. The result limit remains capped at 200 to keep the operator view bounded.


Before an artifact is shown as an eligible candidate, the preview now reopens the current local file using the configured storage root and recalculates its SHA-256 and byte length. A previous `MATCH` verification is not treated as current proof: if the bytes changed, the file is missing, a symlink escapes the root, or the file cannot be read, the candidate is downgraded to a non-eligible result. This remains a read-only check and does not alter the append-only verification history.


## Retention reservation and restore coordination

The retention workflow now has an explicit reservation stage before any future quarantine or physical cleanup. An operator with backup-management permission can reserve only an artifact that is outside the requested minimum-age and per-kind keep windows, has an ATTESTED manifest, a latest platform verification of MATCH, a latest archive inspection of ARCHIVE_VALID, and no restore history. The service reopens the local file and recalculates its SHA-256 and byte length immediately before creating the reservation.

A reservation is a durable lifecycle lock, not a deletion command. It does not move or remove bytes. While its status is RESERVED, new restore executions for that artifact are rejected. Database triggers serialize reservation creation and restore insertion by locking the artifact row, so the two operations cannot pass their checks concurrently. Reservations are listed through the retention-reservations API and must be explicitly released; release is audited and does not alter the immutable artifact manifest or evidence history. A future quarantine operation must build on this lock rather than bypass it.


## Retention reservation API and database-enforced policy

Retention reservations are exposed through the developer backup API:
- `POST /api/v1/developer/backup-artifacts/{artifactId}/retention-reservation` with `minimumAgeDays` and `retainLatestPerKind`.
- `GET /api/v1/developer/backup-artifacts/retention-reservations?limit=100`.
- `POST /api/v1/developer/backup-artifacts/retention-reservations/{reservationId}/release`.

The selected policy values are persisted with each reservation and included in the security audit event. The database trigger independently enforces the minimum age and per-kind keep count at insert time, in addition to the attestation, latest verification, archive inspection, and no-restore-history checks. This prevents direct SQL callers from bypassing the policy enforced by the service. The policy values are stored with each new reservation and independently enforced by PostgreSQL. Historical reservations created before policy recording was introduced are labeled `LEGACY_UNRECORDED`; the API does not misrepresent their original policy as a known 30-day/three-artifact rule. An advisory transaction lock shared with new artifact registration serializes per-kind retention decisions, preventing a concurrent backup registration from racing the keep-count check.


## Backup quarantine lifecycle

The retention reservation workflow now has an explicit reversible quarantine stage. `POST /api/v1/developer/backup-artifacts/{artifactId}/quarantine` moves an eligible local backup into the storage root's `.duno-quarantine` directory. `GET /api/v1/developer/backup-artifacts/quarantines?limit=100` lists lifecycle records, and `POST /api/v1/developer/backup-artifacts/quarantines/{quarantineId}/restore-file` returns the file to its original path.

The workflow persists PENDING before moving bytes, requires a same-filesystem atomic move, verifies SHA-256 and size at the destination, and only then marks QUARANTINED. Interrupted moves can be retried idempotently. File restoration uses RESTORING and can also finish after interruption. PostgreSQL restore execution is blocked while a file is PENDING, QUARANTINED, or RESTORING. Restoring the file releases its retention reservation and records the operator. Manifests, verification evidence, archive inspections, and audit history remain intact. Physical deletion remains unavailable.


## Quarantined backup integrity monitoring

Files in `.duno-quarantine/` remain reversible and are never deleted by the integrity monitor.
The monitor checks at most 100 due records per sweep and recalculates both SHA-256 and file size.
The default maximum age of a successful check is 24 hours; the scheduler runs every 15 minutes.
Configure `DUNO_BACKUP_QUARANTINE_INTEGRITY_MAX_AGE`,
`DUNO_BACKUP_QUARANTINE_INTEGRITY_INTERVAL_MS`, and
`DUNO_BACKUP_QUARANTINE_INTEGRITY_INITIAL_DELAY_MS` to tune the sweep.

Each quarantine record exposes `integrityStatus`:
- `NOT_CHECKED`: no integrity check has completed yet.
- `MATCH`: current file SHA-256 and size match the immutable quarantine manifest.
- `MISMATCH`: the file is missing, unsafe, or differs from the recorded digest/size.
- `UNAVAILABLE`: the storage or digest service could not be checked.

Failures are recorded in `integrityError` and generate a
`BACKUP_QUARANTINE_INTEGRITY_FAILED` security event. A manual check is available at
`POST /api/v1/developer/backup-artifacts/quarantines/{id}/verify-integrity`.
The scheduled/manual check is read-only: it never repairs, moves, overwrites, or deletes files.


## Physical deletion approval and execution gate

Quarantined files are eligible for a deletion request only after the configured minimum quarantine age
(default `PT30D` (database-enforced minimum 30 days)), a fresh SHA-256/size check, an active retention reservation, and no restore history.
A request then enters a seven-day cooling period by default (`PT7D`; database-enforced minimum 7 days). Approval must be performed
by a different active operator after that period. Requests can be cancelled while pending.

Endpoints:
- `POST /api/v1/developer/backup-artifacts/quarantines/{id}/deletion-requests`
- `GET /api/v1/developer/backup-artifacts/quarantine-deletion-requests`
- `POST /api/v1/developer/backup-artifacts/quarantine-deletion-requests/{id}/approve`
- `POST /api/v1/developer/backup-artifacts/quarantine-deletion-requests/{id}/cancel`

The database makes request history append-only and enforces distinct requester/approver identities.
An approved request blocks restore of that artifact. Physical deletion is a separate, explicit operation:
`POST /api/v1/developer/backup-artifacts/quarantine-deletion-requests/{id}/execute`.
The executor rechecks the approved request, quarantine state, active reservation, 30-day age,
fresh integrity evidence, absence of restore history, safe path containment, regular-file status,
SHA-256 and exact size immediately before unlinking. It records a separate immutable execution
attempt and releases the retention reservation only after the file is unlinked.

Execution history is available at
`GET /api/v1/developer/backup-artifacts/quarantine-deletion-executions`.
A successful deletion leaves the quarantine manifest, approval, execution evidence, backup
artifact metadata and append-only audit event in the database; only the quarantined file bytes
are removed. Failed or ambiguous attempts move the quarantine record to `DELETE_FAILED`,
block restore, retain the reservation and require operator review. A missing file is never
silently treated as a successful deletion. A retry creates a new execution attempt and still
requires a present file whose digest matches the immutable manifest.


## Physical deletion interruption reconciliation

Physical deletion attempts persist a heartbeat in
`duno_backup_quarantine_deletion_execution.last_heartbeat_at`. The executor holds a
PostgreSQL session advisory lock keyed by the execution ID for the entire file verification,
unlink and terminal database update. The reconciliation scheduler only marks a stale
`PREPARING` attempt as `FAILED / EXECUTION_INTERRUPTED` when it can acquire that same lock.
If the lock is held, the worker is still active and the scheduler leaves it untouched.
If PostgreSQL cannot be queried, reconciliation fails closed.

The default timeout is `DUNO_BACKUP_QUARANTINE_DELETION_TIMEOUT=PT2H`; the scheduler
adds a five-minute grace period. Values must be positive and no greater than seven days.
The scheduler runs every 60 seconds after a 30-second startup delay; tune with
`DUNO_BACKUP_QUARANTINE_DELETION_RECONCILIATION_INTERVAL_MS` and
`DUNO_BACKUP_QUARANTINE_DELETION_RECONCILIATION_INITIAL_DELAY_MS`.

Recovered attempts are not retried automatically. Their quarantine state becomes
`DELETE_FAILED`, the retention reservation remains held, and the execution history
records `EXECUTION_INTERRUPTED`. An operator must inspect whether the file still exists
and whether its digest matches before initiating a new approved execution. If the file
was unlinked before the process stopped, the missing file is not silently accepted as
success; the record remains a manual-review case.


## Retention plan interpretation

The `GET /api/v1/developer/backup-artifacts/retention-plan` response includes a
full-dataset `reasonBreakdown`, `databaseEligibleCandidateCount` and
`databaseEligibleBytes`. These values are computed across all backup artifacts,
not just the bounded `candidates` page. Existing active retention reservations and
quarantine records are excluded from new candidates.

`databaseEligibleBytes` is a database-evidence estimate, not confirmed reclaimable
filesystem capacity. The service re-reads and hashes files only for candidates included
in the requested page. `eligibleCandidateCount` therefore describes file-verified
eligible entries in that page, while `databaseEligibleCandidateCount` describes all
database-qualified entries before per-file revalidation. The endpoint remains preview-only
and never deletes files.


## Backup storage capacity monitoring

The read-only endpoint `GET /api/v1/developer/backup-artifacts/storage-capacity`
reports the filesystem capacity of the mount containing
`DUNO_BACKUP_LOCAL_STORAGE_ROOT`, alongside registered local artifact counts and
manifest bytes grouped by artifact status. It requires developer read permission and
does not traverse every backup file.

The filesystem figures are mount-wide, not Duno-exclusive usage. Registered manifest
bytes are database metadata totals and do not prove that every file still exists or is
readable. Use platform file verification and quarantine integrity checks for that
evidence; do not subtract manifest bytes from filesystem usage to infer free capacity.

The endpoint returns `UNCONFIGURED` when no root is configured,
`STORAGE_UNAVAILABLE` when the mount cannot be inspected, `LOW_SPACE` when the
free-space threshold is reached, and `HEALTHY` otherwise. Defaults are
`DUNO_BACKUP_STORAGE_LOW_SPACE_THRESHOLD_PERCENT=15` and
`DUNO_BACKUP_STORAGE_MINIMUM_FREE_BYTES=0`. Invalid threshold configuration fails
closed. The endpoint is observational only and never triggers cleanup or deletion.


### Storage capacity history

Duno samples storage capacity and registered-manifest counters every 15 minutes by
default, beginning 60 seconds after startup. Samples are available from
`GET /api/v1/developer/backup-artifacts/storage-capacity/history?limit=96`.
The history endpoint is read-only and requires developer read permission.

Only aggregate counters are persisted; no storage paths or backup file contents are
stored. Samples older than 90 days are pruned during a successful sampling cycle.
Configure the schedule with `DUNO_BACKUP_STORAGE_SAMPLE_INTERVAL_MS` and
`DUNO_BACKUP_STORAGE_SAMPLE_INITIAL_DELAY_MS`. If a sample fails, the scheduler logs
the failure and retries on its next cycle; it does not alter backups.


## Scheduled backup retention evaluations

Duno evaluates the default retention policy every six hours (first run two minutes
after startup): minimum artifact age 30 days, retain the newest three artifacts per
backup kind, and inspect at most 200 file candidates per run. The history endpoint is
`GET /api/v1/developer/backup-artifacts/retention-evaluations?limit=50`.

Each successful run stores its policy, full-database eligibility count and estimated
bytes, reason breakdown, file-verified eligible candidates from the bounded page, and
the candidate IDs added to or removed from the previous successful page snapshot.
The candidate delta is deliberately scoped to the returned 200-item page; it must not
be interpreted as a complete inventory delta when more candidates exist. The
database-wide eligible byte count remains an estimate and does not prove files are
present or reclaimable.

Failed runs are recorded with a bounded exception class code. The scheduler logs the
failure and retries on the next interval. Evaluation does not create reservations,
quarantines, approvals, or file deletions. Change the schedule with
`DUNO_BACKUP_RETENTION_EVALUATION_INTERVAL_MS` and
`DUNO_BACKUP_RETENTION_EVALUATION_INITIAL_DELAY_MS`.


## Backup operational alert history

Operational events are exposed at
`GET /api/v1/developer/backup-artifacts/operational-alerts?limit=100`.
The history is restricted to developer read permission. Repeated observations update
one open event and increment its occurrence count; a healthy storage sample resolves
the open low-space and storage-unavailable events. A later recurrence creates a new
event, preserving the prior resolved incident.

Current automatic event types include low backup-storage space, unavailable storage,
storage-monitor sampling failures, and failed retention evaluations. Alert summaries
are fixed safe messages; exception messages, filesystem paths, credentials, and
backup contents are not persisted. This is an auditable in-product event history,
not an email, SMS, or external paging integration.

Alerts can now be manually acknowledged and resolved by an operator with developer
model-manage permission. Acknowledge an open alert with
`POST /api/v1/developer/backup-artifacts/operational-alerts/{alertId}/acknowledge`
and JSON body `{"note":"已接手，正在排查"}`. Acknowledgement changes its status
from `OPEN` to `ACKNOWLEDGED`, records the authenticated user and note, and keeps
the alert active so repeated observations continue updating the same incident.
Resolve it manually with
`POST /api/v1/developer/backup-artifacts/operational-alerts/{alertId}/resolve`
and a required note explaining the completed remediation. Both actions are serialized
against the alert row and are recorded in the append-only
`duno_backup_operational_alert_action` history. Read an alert's action history at
`GET /api/v1/developer/backup-artifacts/operational-alerts/{alertId}/actions?limit=50`.
The alert response includes acknowledgement and resolution actor IDs, timestamps,
and notes.

### Durable in-app alert notifications

Alert assignment and reassignment create a durable notification for the target
active user in the same database transaction as the ownership change and action
history. SLA escalation evidence is written to
`duno_backup_operational_alert_escalation`; a PostgreSQL AFTER INSERT trigger
creates the corresponding notification in that same transaction. A failed
notification insert therefore rolls back the associated assignment or SLA
escalation rather than silently losing a delivery.

Notifications are stored in `duno_user_notification` with recipient, type,
title, bounded message, related alert, a unique deduplication key, creation
time, and optional read time. Inbox reads and read-state changes are always
scoped to the authenticated active account; callers cannot read or mark another
user's notifications. The API endpoints are:

- `GET /api/v1/developer/backup-artifacts/operational-alerts/notifications?limit=50`
  returns the latest notifications and the recipient's total unread count.
- `POST /api/v1/developer/backup-artifacts/operational-alerts/notifications/{notificationId}/read`
  marks one owned unread notification as read.
- `POST /api/v1/developer/backup-artifacts/operational-alerts/notifications/read-all`
  marks all of the current user's unread notifications as read.

The alert center displays the inbox, unread count, timestamps, related alert IDs,
and individual or bulk read actions. This is an in-app delivery channel; it does
not imply SMTP, push, or external messaging delivery. Notifications remain
available after a page refresh because they are persisted in PostgreSQL.

### Owner-scoped SLA performance

The endpoint
`GET /api/v1/developer/backup-artifacts/operational-alerts/sla-performance?limit=50`
returns the last 30 days of per-owner alert work and SLA evidence. It reports
current open/acknowledged workload, assignment and handoff action counts,
acknowledgement and resolution actions, SLA-met counts, SLA-breach counts,
compliance percentages, and average acknowledgement/resolution elapsed time.
The report requires developer model-read permission and accepts limits from 1
to 100.

Migration V81 adds an immutable owner snapshot to newly recorded alert actions
and SLA escalation evidence. Assignment/reassignment snapshots the target owner;
acknowledgement and resolution snapshot the owner at the time of action; SLA
escalation snapshots the owner responsible when the breach is recorded. The
SLA notification trigger uses that same snapshot, so later reassignment cannot
redirect an old escalation notification. Existing append-only history is not
rewritten: rows predating V81 have NULL owner snapshots and are excluded from
per-owner historical attribution rather than guessed.

Compliance is calculated separately for acknowledgement and resolution as
on-time recorded actions divided by on-time actions plus recorded SLA breaches.
An action for an alert stage with an escalation record is not counted as on
time. Average elapsed times are measured from first-seen time to the action
timestamp. Assignment counts represent assignment/reassignment actions, not
distinct alerts; current workload is a live count, not limited to 30 days.

### Alert ownership and personal work queue

The alert center exposes an active-user assignee search at
`GET /api/v1/developer/backup-artifacts/operational-alerts/assignees?keyword={keyword}&limit=20`.
Only active users are returned, with the minimum directory fields needed for
assignment (user ID, username, and display name); credential and contact data
are never selected. The endpoint requires developer model-read permission.

Operators can retrieve alerts assigned to their authenticated account through
`GET /api/v1/developer/backup-artifacts/operational-alerts/mine?limit=100`.
The current user is resolved from the authenticated session and active
`duno_user` record; callers cannot supply another user's ID. The queue orders
unresolved alerts first, then CRITICAL, WARNING, INFO, and most recently seen.
The endpoint requires developer model-read permission and returns resolved
history too, so ownership handoff and closure remain visible. The web alert
center provides a personal-work-queue toggle and a searchable active-user
selector for assigning or reassigning an alert.

### Operational alert SLA and automatic escalation

The alert SLA reconciler runs every 60 seconds (initial delay 45 seconds by
default). It evaluates OPEN alerts against acknowledgement deadlines and
ACKNOWLEDGED alerts against resolution deadlines. The defaults are severity
specific:

| Severity | Acknowledgement SLA | Resolution SLA |
|---|---:|---:|
| INFO | 30 minutes | 8 hours |
| WARNING | 15 minutes | 4 hours |
| CRITICAL | 5 minutes | 1 hour |

All six thresholds can be overridden with
`duno.backup.alert.sla.acknowledgement.info`,
`duno.backup.alert.sla.acknowledgement.warning`,
`duno.backup.alert.sla.acknowledgement.critical`,
`duno.backup.alert.sla.resolution.info`,
`duno.backup.alert.sla.resolution.warning`, and
`duno.backup.alert.sla.resolution.critical`. Values use Spring duration syntax
(for example `PT20M`) and must be positive and no longer than 30 days.
The reconciliation cadence is configurable through
`duno.backup.alert.sla.reconciliation-interval-ms` and
`duno.backup.alert.sla.reconciliation-initial-delay-ms`.

When a deadline expires, severity is raised one level (INFO to WARNING,
WARNING to CRITICAL; CRITICAL remains CRITICAL). Each alert can have at most
one acknowledgement-stage and one resolution-stage escalation. PostgreSQL row
locks with `SKIP LOCKED`, a unique (alert, stage) key, and a single transaction
prevent duplicate escalation across application instances. The escalation
record preserves the previous and resulting severity, configured threshold,
deadline, and escalation time. Escalation history is append-only and is exposed
through `GET /api/v1/developer/backup-artifacts/operational-alerts/{alertId}/escalations`
(requires developer model-read permission). The reconciler records escalation
state; it does not claim to deliver email, SMS, or push notifications.

The alert center also exposes rolling operational metrics at
`GET /api/v1/developer/backup-artifacts/operational-alerts/metrics`.
It reports current OPEN and ACKNOWLEDGED counts, unresolved CRITICAL count,
events first observed during the last 30 days, and average acknowledgement and
resolution durations for events first observed in that same 30-day window.
Durations are measured from first observation to the corresponding action;
missing samples are returned as null rather than zero. The endpoint requires
developer model-read permission.

Alert ownership is managed through
`POST /api/v1/developer/backup-artifacts/operational-alerts/{alertId}/assign`.
The request contains an active Duno user ID as `targetUserId` and a required
1–500 character `note`. Repeated assignment records a reassignment rather than
overwriting the audit trail. Resolved alerts cannot be assigned. The alert
history exposes the current assignee and assignment timestamp; action history
records the assigning operator, target user, action type, reason, and timestamp.
Assignment requires developer model-manage permission and validates that the
target account is active.\n\nThe web alert center displays these measures and supports client-side filtering
by active/open/acknowledged/resolved state, severity, and event type or summary.
Filtering does not change server-side records or the 100-event history retrieval
limit; use the API's bounded history query for a larger operational workflow.
 Automatic healthy-state resolution still works for both `OPEN` and
`ACKNOWLEDGED` alerts; it records a safe system resolution reason without pretending
a human operator closed the incident.


## Versioned per-kind backup retention policy

The initial policy is version 1: FULL keeps at least 3 newest artifacts and requires
30 days of age; INCREMENTAL keeps 5 and requires 14 days; SNAPSHOT keeps 10 and
requires 7 days. These are initial operational defaults and should be reviewed
against the deployment's recovery objectives.

Read the active policy at
`GET /api/v1/developer/backup-artifacts/retention-policy` and historical versions at
`GET /api/v1/developer/backup-artifacts/retention-policy/versions?limit=50`. Creating a policy
version requires developer model-manage permission and a reason:
`POST /api/v1/developer/backup-artifacts/retention-policy/versions`.
The request must contain exactly one bounded rule for each of FULL, INCREMENTAL,
and SNAPSHOT. Versions and rules are append-only; changes create a new version
rather than editing prior policy.

Each scheduled retention evaluation uses the active rule independently for each
backup kind and persists both the policy version and the exact JSON policy snapshot.
The candidate review page is bounded to 200 total entries per run. Policy updates
affect subsequent evaluations only; existing reservations retain their recorded
minimum-age and keep-count values and still pass the database-side eligibility
guards.


## Retention reservation policy binding

New retention reservations are created without caller-supplied age or keep-count
values. The server locks policy-version creation, reads the artifact's backup
kind, and snapshots the active policy version and that kind's exact rule into
the reservation. The reservation response and audit event include the policy
version. PostgreSQL independently verifies that the inserted version is still
current and that both policy values exactly match the rule for the artifact's
kind; direct SQL writes and stale application instances therefore cannot
weaken the configured retention window.

Existing reservations created before version binding remain readable and
releasable with a null policy version. Their original recorded values are not
rewritten or falsely attributed to a newer policy. The retention-reservation
endpoint no longer accepts minimum-age or keep-count overrides.


## Evaluation-bound retention reservations

A new retention reservation must originate from a successful evaluation and
from that run's file-verified eligible candidate snapshot. Operators create it
with
`POST /api/v1/developer/backup-artifacts/retention-evaluations/{evaluationId}/candidates/{artifactId}/reservation`.
The service locks the evaluation row, confirms the candidate is in its
successful snapshot, and requires the evaluation's policy version to remain
the active version. A stale evaluation must be rerun before an operator can
reserve a candidate.

The reservation stores both `evaluation_id` and `policy_version`; the audit
event includes the evaluation ID as well. PostgreSQL independently checks the
evaluation status, candidate membership, active policy version, and matching
per-kind rule during insertion. This prevents direct SQL inserts or stale
clients from manufacturing an evaluation-to-reservation link. Existing
reservations remain queryable with null evaluation IDs and retain their
historical policy provenance.


## Evaluation-bound quarantine

A quarantine operation must now be initiated from the successful retention
evaluation that produced the candidate and its reservation:
`POST /api/v1/developer/backup-artifacts/retention-evaluations/{evaluationId}/candidates/{artifactId}/quarantine`.

Before moving a file, the service rechecks that the artifact's active
reservation belongs to that evaluation, the evaluation succeeded, its
candidate snapshot contains the artifact, and its policy version is still the
current version. It also rechecks the latest file verification, archive
inspection, absence of restore history, and the on-disk SHA-256 and size.
The quarantine record and its audit event retain the evaluation ID alongside
the reservation ID. PostgreSQL independently enforces this provenance for
new quarantine records. Historical quarantine records remain readable with a
null evaluation ID.


## Evaluation provenance through physical deletion

Physical deletion requests and execution records now carry the retention
evaluation ID from the quarantine record. New requests are accepted only when
the quarantine, active reservation, successful evaluation, candidate
snapshot, and current policy version still agree. Approval rechecks that
relationship. Execution rechecks it after hashing the quarantined file and
immediately before unlinking; a session-level PostgreSQL advisory lock also
serializes the unlink window against retention policy version changes.
Historical request and execution rows are backfilled where their quarantine
records have evaluation provenance; legacy rows without that provenance
remain readable but cannot be used to create a new physical deletion request.


### Interruption recovery file evidence

When a stale deletion attempt is recovered after its execution advisory lock
has been acquired, Duno inspects the quarantined path before committing the
interrupted state. Execution history now records one immutable assessment:
- `PRESENT_MATCH`: a safe regular file exists and both SHA-256 and size match
  the execution's immutable expected manifest.
- `PRESENT_MISMATCH`: a safe regular file exists but its digest or size differs.
- `MISSING`: the quarantined file or its directory is absent.
- `UNSAFE_PATH`: the path resolves through a symlink, escapes the controlled
  quarantine directory, or is not a regular file.
- `UNAVAILABLE`: storage or digest inspection could not be completed.

The observed digest and size are recorded only when a safe regular file was
successfully read. These fields are protected by database constraints and
become immutable with the failed execution record. The result is exposed in
the deletion execution history API. It is evidence for an operator, not an
automatic retry or a success signal: even `PRESENT_MATCH` remains
`FAILED / EXECUTION_INTERRUPTED`, and a missing file is never treated as
proof that deletion completed.


### Manual review and retry authorization for failed deletion attempts

Manual review is available for failed executions with captured file evidence at POST /api/v1/developer/backup-artifacts/quarantine-deletion-executions/{executionId}/review with a disposition and a required 1–500 character reason. Review history is available at GET /api/v1/developer/backup-artifacts/quarantine-deletion-reviews. This includes both stale-process interruptions and synchronous filesystem/validation failures.

- RETRY_APPROVED is permitted only for PRESENT_MATCH after EXECUTION_INTERRUPTED or FILESYSTEM_DELETE_FAILED, when the quarantined file exists and its SHA-256 and size match the immutable execution manifest. Validation, digest and path-safety failures cannot authorize retry even if a later read sees matching bytes. The reviewer must differ from the original executor, deletion requester and approver. Only after this independent review can the existing approved deletion request be executed again; the retry still rechecks policy provenance, retention reservation, restore history, file path, digest and size.
- ESCALATED records that the evidence requires out-of-band operator or storage-administrator investigation. It never enables retry.

Each failed interrupted execution accepts one immutable review record. Missing, mismatched, unsafe or unavailable files can only be escalated; they cannot be approved for deletion retry. Review records are append-only and also emit a security audit event.


### Pending manual deletion review queue

Operators with developer read permission can retrieve the unreviewed failed-deletion
evidence queue from GET /api/v1/developer/backup-artifacts/quarantine-deletion-reviews/pending.
The optional `assessment` filter accepts only PRESENT_MATCH, PRESENT_MISMATCH,
MISSING, UNSAFE_PATH, or UNAVAILABLE. Results are ordered oldest evidence first and
include the expected manifest digest/size, the observed digest/size when safely
available, a retry-eligibility flag, and a conservative next-action recommendation.
The summary endpoint
GET /api/v1/developer/backup-artifacts/quarantine-deletion-reviews/pending/summary
returns pending counts by evidence category. Both endpoints exclude executions that
already have an immutable human review record.

Only PRESENT_MATCH paired with EXECUTION_INTERRUPTED or FILESYSTEM_DELETE_FAILED is marked potentially retry-eligible; this is not permission to delete. A separate reviewer must still submit RETRY_APPROVED, and the execution
path independently rechecks the current request, reservation, policy provenance,
restore history, path safety, digest, and size. Every other evidence category is
explicitly non-retryable and receives an investigation-oriented recommendation.


Manual deletion review also requires the reviewer account to be ACTIVE. This is
enforced both by the authenticated service lookup and by the database trigger,
so direct database writes cannot create a review attributed to an inactive user.
The trigger uses null-safe comparisons for execution status, interruption code,
and quarantine identity, and rejects a missing execution row.


### Physical deletion request terminal state

A deletion request now moves through PENDING, APPROVED, and finally EXECUTED
(or CANCELLED before approval). Successful unlink is not considered a completed
request until the execution row is SUCCEEDED, the quarantine row is DELETED,
and the retention reservation is RELEASED in the same database transaction.
The request stores the terminal execution ID and completion timestamp. Database
constraints and a transition trigger reject manual EXECUTED updates, mismatched
execution IDs, or attempts to mark a request complete before all three conditions
hold. This keeps approval history distinct from actual physical completion.


### Concurrent physical deletion guard

The deletion execution history now has two partial unique indexes: at most one
PREPARING execution per deletion request and at most one PREPARING execution
per quarantine record. This is a database-level backstop to the service's
request/quarantine row locks and per-execution advisory lock. Failed attempts
remain append-only and do not block a later manually reviewed retry. CI checks
that both indexes are installed after all PostgreSQL migrations.


### PostgreSQL concurrency smoke tests for physical deletion

CI uses independent PostgreSQL sessions to hold an uncommitted PREPARING row
while a competing insert attempts the same request or quarantine. The contender
must wait for the first transaction and then receive a unique-index violation.
The test also confirms FAILED history does not block a later PREPARING retry,
and that the reconciler's try-advisory-lock cannot acquire the execution lock
while a live executor holds it. These tests exercise PostgreSQL concurrency
primitives and lock semantics; they are not a full filesystem deletion
end-to-end test.


### Synchronous deletion failure evidence and heartbeat guard

The execution database guard now permits a PREPARING row to update only its
monotonic heartbeat timestamp; all execution identity, manifest and recovery
fields remain immutable during that stage. Terminal updates still require a
single PREPARING-to-SUCCEEDED/FAILED transition. Successful and failed
execution writes refresh the heartbeat timestamp.

If a live deletion attempt catches a filesystem or validation failure, it now
inspects the quarantined path before recording FAILED. The resulting evidence
(PRESENT_MATCH, PRESENT_MISMATCH, MISSING, UNSAFE_PATH or UNAVAILABLE) is
stored with the failure and appears in the same pending human-review queue as
reconciled interruptions. A missing file is never treated as proof of success.

A human reviewer may approve retry only when the file still matches the
immutable manifest and the failure was either process interruption or a
filesystem delete failure. Validation, digest, size and unsafe-path failures
can be escalated but cannot authorize retry. The executor independently
rechecks the file and current retention policy before any retry.


### Cross-table deletion transaction consistency

A deferred PostgreSQL constraint trigger now checks the latest physical deletion
attempt against its deletion request, quarantine row and retention reservation
at transaction commit. PREPARING must commit with DELETING/RESERVED/APPROVED;
FAILED must commit with DELETE_FAILED/RESERVED/APPROVED; SUCCEEDED must commit
with DELETED/RELEASED/EXECUTED and the exact matching execution ID.

The invariant is checked from execution, quarantine, reservation and request
updates. It is deferred until commit so the service can perform the required
multi-row transition in one transaction. A partial transition cannot commit.
Failure handling also checks affected-row counts and audit insertion before
allowing its transaction to commit.


## Quarantine physical deletion staging protocol

Approved physical deletion no longer unlinks the quarantine file directly. After
re-validating its immutable SHA-256 and size, Duno publishes a deterministic
staging name in the same-filesystem `.duno-quarantine-pending` directory using
the deletion execution ID. Publication uses atomic hard-link creation without
replacement; Duno verifies that the staged name and original name identify the
same regular file and that the staged content still matches the approved
manifest before unlinking the original name. There is no copy/delete fallback.
Filesystems or permissions that do not support hard links fail closed before
the original quarantine name is removed.

Only after the original name has been unlinked does Duno commit the successful
execution, quarantine terminal state, retention reservation release, deletion
request terminal state, and security audit together. The staged file is then
unlinked. If that final unlink fails, the database lifecycle remains committed
and the deterministic staged file is left for operational cleanup.

If the process stops after hard-link publication but before the original name
is unlinked, both paths remain but point to the same file object. Reconciliation
checks file identity as well as path existence: a same-file pair is inspected
against the immutable SHA-256 and size and can be recorded as `STAGED_MATCH`
or `STAGED_MISMATCH`; two independent files remain `AMBIGUOUS_COPIES`, even
if their contents happen to match. If the process stops after the original name
is unlinked but before the database transaction commits, reconciliation inspects
the deterministic staged path and records the same digest-based evidence. Such
evidence is not eligible for automatic retry approval: it remains preserved for
independent review. This avoids treating a missing original path as proof that
the file was lost. Atomic no-replace hard-link publication is mandatory; staging
also revalidates the approved SHA-256 and byte count before unlinking the original
name. A mismatch leaves both names preserved for manual investigation. The
preliminary path/size check does not perform a redundant full-file digest; the
stager owns the authoritative digest checks.

The scheduled staged-file cleaner removes a staged file only after the matching
deletion execution is committed as `SUCCEEDED` and its immutable SHA-256 and byte
count match. Each file cleanup runs in its own PostgreSQL transaction and first
takes `pg_try_advisory_xact_lock` using the same execution-lock key as the physical
deletion worker and manual review/restore endpoint. A busy lock means another
instance is deleting or restoring that execution; the cleaner leaves the file
untouched and retries on a later reconciliation. The transaction lock remains
held through the final file verification and unlink, preventing cleanup from
racing a manual restore across application instances. The cleaner also compares
file identity metadata before and after hashing, rejects symlinks/non-regular
entries, and preserves files when the database or manifest cannot be confirmed.
A concurrent cleaner that finds the file already removed records it as preserved,
not as a cleanup failure.

## Manually restoring an interrupted staged quarantine deletion

If reconciliation records `STAGED_MATCH`, the deterministic staged path
`.duno-quarantine-pending/{executionId}.pending` matches the approved manifest.
The original quarantine path may be absent, or it may still exist as a second
name for the exact same file object after an interrupted hard-link publication.
It is not eligible for retry approval.

An independent reviewer (not the requester, approver, or executor) may submit
`RESTORE_STAGED` through the existing deletion review endpoint. Duno rechecks
the immutable SHA-256 and byte count against both the execution manifest and
the observed recovery evidence, validates the quarantine destination and
staging directory against symbolic links and path traversal, requires the
original destination to be absent (or, after interrupted publication, contain the
exact same filesystem object as the staged path). Restoration uses atomic
same-filesystem hard-link creation, which publishes the destination without
overwriting a path created by a competing process; Duno verifies the published
file before unlinking the staging name. Filesystems or permissions that do not
support hard links fail closed rather than falling back to a replace-capable move
or copy/delete sequence. A conflicting destination or mismatched staged file
fails closed.

The append-only review record and security audit are committed in the same
database transaction. If the process exits after hard-link publication but before removing the staging
name, a repeated reviewed operation verifies that both names refer to the same
file and removes only the staging name. If the database transaction is interrupted
after the staging name is removed, a repeated operation confirms the exact
original file and completes the audit record without overwriting it. This operation
restores the file to quarantine; it does not approve deletion or release the
retention reservation.


## Quarantine deletion process-crash verification

The PostgreSQL 16 CI probe exercises the deletion concurrency indexes and advisory lock, then starts a real client session that inserts an uncommitted row and acquires a session-level advisory lock. CI force-kills the client process, terminates the corresponding PostgreSQL backend through an independent connection, and verifies that the lock is released and the uncommitted row is rolled back. This specifically tests database backend termination; killing only the local client while PostgreSQL is executing a multi-statement request is not sufficient to prove transaction rollback.

`BackupQuarantineFileStagerTest` also launches a separate JVM that calls the production `BackupQuarantineFileStager.stage()` implementation and immediately invokes `Runtime.halt()` after the atomic move. The parent test verifies that the original path is absent and the staged file remains readable with its original bytes. This is a hard-process-exit test, not merely a new-object or simulated-restart test.

These tests cover the filesystem move boundary and the database transaction boundary independently. They do not yet simulate a complete Spring service process crash with a live production deletion request and a real mounted backup volume.


### Two complete Spring Boot instances against shared PostgreSQL

The PostgreSQL-backed Maven test `BackupQuarantineDeletionSpringContextIntegrationTest` starts two independent `DunoApplication` instances with `SpringApplicationBuilder`. Each boots the full application component scan, security, JDBC, transaction infrastructure, and the real quarantine deletion reconciliation service and scheduler. Both instances connect to the same PostgreSQL database migrated by the CI migration step. HTTP listeners are disabled to keep the test focused on multi-instance application behavior; Flyway is disabled because CI has already applied and verified the migrations. Scheduled execution is delayed for the test so the two explicit reconciliation calls control the concurrency window.

The test asserts distinct application contexts, independently bound ephemeral HTTP ports, service instances and scheduler instances, then invokes the production reconciliation method concurrently from both instances and checks that neither reports failures or leaves stale/pending executions. This exercises complete Servlet Spring Boot wiring (including Spring Security's HttpSecurity), two independent ephemeral web-server ports, real HTTP GET requests to the public actuator health endpoint (HTTP 200 with status UP), and concurrent service operation. The health check also exercises the configured PostgreSQL health indicator. It does not yet inject a crash during a real approved deletion. Those destructive business-boundary scenarios remain separate test work.

### Cross-JVM deletion crash integration test

The PostgreSQL-backed Maven integration test `BackupQuarantineDeletionProcessCrashIntegrationTest` starts a separate Java process that acquires the same namespaced PostgreSQL session advisory-lock key used by the deletion execution service, then invokes the production `BackupQuarantineFileStager` to atomically move a quarantine file. A second Java process verifies that the lock cannot be acquired while the holder is alive. The test forcibly terminates the holder JVM, records its PostgreSQL backend PID, explicitly terminates that backend if it remains after the client crash (matching the CI shell crash harness), verifies another JVM can acquire the released session lock, and restores the staged file through the production stager only after SHA-256 and size verification.

This is a real cross-JVM PostgreSQL/filesystem crash-boundary test. It deliberately does not claim to start two complete Spring Boot application contexts or to execute the full approval/retention workflow; those remain separate end-to-end coverage.

### Concurrent staged-file cleanup

The committed-file cleanup is intentionally idempotent across scheduler instances. Each cleaner checks the durable execution status before unlinking, then uses `Files.deleteIfExists`; when two independent cleaner instances observe the same committed file concurrently, at most one reports a deletion and the other records that the file is already absent. This protects the filesystem cleanup step from duplicate scheduler work. It does not replace the execution session advisory lock used to protect the actual deletion workflow.

Abandoned executions recovered by the scheduler also append `BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED` to the hash-chained security event log in the same transaction as the FAILED execution and `DELETE_FAILED` quarantine transition. These are system-originated events, so actor and subject IDs remain NULL rather than attributing recovery to a human. The event records the request/execution/quarantine/artifact/evaluation references and expected versus observed digest/size evidence. If the audit append fails, the state-recovery transaction rolls back and remains eligible for a later retry.

### Quarantine deletion reconciliation observability

Each scheduler cycle emits a structured summary when there is work or an unresolved execution. The fields are:

- `staleCandidates`, `recovered`, `skipped`, and `failures`: stale execution candidates and their outcomes. A skipped candidate commonly means another live instance still owns its session advisory lock or the conditional state transition no longer matched.
- `stagedScanned`, `stagedDeleted`, `stagedPreserved`, and `stagedCleanupFailures`: filesystem reconciliation counts. A database lookup or filesystem error increments the failure count and leaves the file in place.
- `pendingExecutions` and `oldestPendingHeartbeat`: all still-`PREPARING` deletion executions, including those not yet stale. The oldest heartbeat is an operational age indicator, not proof that a worker is dead; the advisory lock remains authoritative.

A quiet scheduler cycle with no pending work does not emit a summary log. Repeated failures or an increasing oldest-heartbeat age should be investigated before any manual filesystem intervention.

### Committed staged-file cleanup

The reconciliation worker scans the deterministic staging directory rather than relying on a recent-execution time window. For each strictly parsed `{executionId}.pending` entry, it deletes the file only when the matching database execution is `SUCCEEDED`. Files belonging to `PREPARING`, `FAILED`, unknown, or malformed entries are preserved for recovery or manual investigation. This also catches staged files left behind by a crash after the success transaction committed, regardless of how old the execution record is. Before unlinking a committed staged file, the cleaner also reloads the immutable SHA-256 and byte count from the successful execution and verifies the staged file against both. A changed file, missing manifest, database lookup failure, symbolic link, or non-regular entry is retained; cleanup never treats `SUCCEEDED` alone as permission to delete arbitrary bytes at the deterministic path.

### Cross-instance quarantine deletion reconciliation

Every Duno instance runs the quarantine deletion reconciliation scheduler. A candidate is eligible only after its heartbeat is older than the configured deletion timeout plus a five-minute grace period. The scheduler then attempts the execution-specific PostgreSQL **session-level advisory lock** used by the worker. If another instance still owns that lock, the candidate is left untouched.

After acquiring the lock, reconciliation inspects the original and deterministic staged paths, records the observed digest/size classification, and changes the execution to `FAILED` only with a conditional update that rechecks both `PREPARING` status and the stale-heartbeat threshold. The quarantine transition to `DELETE_FAILED` is committed in the same transaction. If any candidate cannot be inspected or updated, it remains protected and the scheduler continues with other candidates; committed staged-file cleanup is attempted independently.

V73 adds a database CHECK constraint for interruption-event payloads. It requires positive numeric request/execution/quarantine/artifact/evaluation IDs, a positive expected file size, a lowercase SHA-256 manifest, a non-empty failure reason and recovery assessment, and either a complete observed digest/size pair or explicit JSON nulls for both. The dual-instance PostgreSQL integration test now verifies malformed payload rejection before checking successful hash-chain insertion and duplicate rejection.

Operators can inspect the read-only endpoint `GET /api/v1/developer/backup-artifacts/quarantine-deletion-reconciliation/status`. It reports PREPARING executions, stale-heartbeat candidates, the oldest pending heartbeat, failed executions awaiting independent review, and the evidence-category backlog (`STAGED_MATCH`, `STAGED_MISMATCH`, `AMBIGUOUS_COPIES`, `PRESENT_MATCH`, `PRESENT_MISMATCH`, `MISSING`, unsafe/unavailable, and unclassified legacy evidence). A stale heartbeat is explicitly only a candidate: the production reconciler must still acquire the per-execution PostgreSQL session advisory lock before recovering it, so the endpoint never labels a live lock holder as abandoned. The manual-review backlog counts every FAILED execution without a review, including legacy rows whose recovery assessment is absent; category subtotals are computed independently with `NOT EXISTS` so historical review rows cannot multiply counts. The pending-review API and its summary include the same legacy rows, exposing them under the `UNCLASSIFIED` filter and `unclassified` count. The same status response now includes a read-only `stagedFileInventory`: `available`, `totalEntries`, `malformedEntries`, `unsafeEntries`, `oldestModifiedAt`, and `oldestAgeMillis`. This is a filesystem inventory, not a claim that every entry is safe to delete. A missing staging directory is reported as available and empty; an unconfigured or inaccessible storage root is reported with `available=false`, never as zero residue. Malformed names and symlinks/non-regular files remain visible for manual investigation. The oldest timestamp and age support operational alerting for staged files that remain beyond the expected cleanup interval. A `RETRY_APPROVED` decision is consumed in the same database transaction that creates the next `PREPARING` deletion execution. Migration `V75` stores an append-only consumption row with unique review, prior-execution, and retry-execution references. Its database trigger verifies the original failed execution, `PRESENT_MATCH` evidence, unchanged artifact/evaluation/digest/size, active and independent retry executor, and absence of an intervening attempt. The execution-history API exposes `retryReviewId` and `retryOfExecutionId`; the database trigger appends `BACKUP_QUARANTINE_DELETION_RETRY_APPROVAL_CONSUMED` to the audit hash chain in the same transaction, including direct SQL inserts, so a consumption record cannot exist without its audit event. A failed retry requires a new independent review; a previous approval cannot be replayed. The scheduled reconciler now appends one row to `duno_backup_quarantine_deletion_reconciliation_run` per run. Migration `V76` makes this history append-only. The new read-only endpoint `GET /api/v1/developer/backup-artifacts/quarantine-deletion-reconciliation/runs?limit=50` returns the latest runs with outcome (`SUCCESS`, `DEGRADED`, `FAILED`), duration, stale/recovered/skipped/failed execution counts, staged cleanup scanned/deleted/preserved/failure counts, pending backlog, and staged inventory availability/age. Failed runs store only the stable error code `RECONCILIATION_FAILED`; exception messages, filesystem paths, and business file contents are intentionally excluded. An unavailable inventory, malformed/unsafe entry, failed recovery, or cleanup failure downgrades an otherwise successful run to `DEGRADED`. The history is operational evidence, not a replacement for the per-execution audit chain. The scheduled reconciler also synchronizes these conditions into the existing `duno_backup_operational_alert` lifecycle, visible through `GET /api/v1/developer/backup-artifacts/operational-alerts`:
- `QUARANTINE_RECONCILIATION_FAILED` (CRITICAL): the reconciliation pass itself failed; it resolves after a later successful pass.
- `QUARANTINE_DELETION_EXECUTION_FAILED` (WARNING): interrupted deletion executions were recovered as failed and need independent review.
- `QUARANTINE_STAGED_CLEANUP_FAILED` (WARNING): committed staging files could not all be cleaned.
- `QUARANTINE_STAGED_INVENTORY_UNAVAILABLE` (CRITICAL): the staging directory could not be inspected.
- `QUARANTINE_STAGED_MALFORMED_ENTRIES` (WARNING) and `QUARANTINE_STAGED_UNSAFE_ENTRIES` (CRITICAL): unexpected names or unsafe filesystem entries were found and retained for manual investigation.
Open alerts are upserted by event type, so repeated observations increment the occurrence counter instead of creating duplicate open alerts. A later healthy pass resolves conditions that are no longer present; resolution is automatic and does not erase alert history. Alert persistence failures are logged separately and do not interrupt the next reconciliation pass. Migration `V76` adds a deferred PostgreSQL constraint trigger: the first deletion attempt needs no retry review, but every subsequent `PREPARING` execution must commit with a consumption record linked to the latest failed attempt and its `RETRY_APPROVED` review. This also rejects direct SQL attempts to create an unapproved retry; the constraint is deferred so the application can insert the execution and consume its approval atomically in one transaction. A record with no structured evidence can only receive the independent `ESCALATED` disposition; database trigger enforcement also rejects `RETRY_APPROVED` and `RESTORE_STAGED` when evidence is absent. The two-instance PostgreSQL Spring integration test now creates an isolated legacy FAILED execution with NULL recovery evidence, submits `ESCALATED` through the production review service, and attaches the migrated database trigger to a temporary review ledger. It verifies that direct SQL attempts to use `RETRY_APPROVED` or `RESTORE_STAGED` are rejected, exactly one manual-review audit event is appended, and PostgreSQL recomputes its digest and predecessor link successfully. The queue is restricted to known reviewable failure codes and sorts records without a recovery timestamp first. The two-instance Spring context integration test executes this status aggregation against the migrated PostgreSQL schema using the production JDBC service and verifies all category mappings and the configured stale threshold; the unit test separately checks permission enforcement and legacy-row SQL semantics. The PostgreSQL audit integration assertion also recomputes `duno_audit_event_digest(...)` for an interruption event and verifies its `previous_hash` against the immediately preceding chain position, rather than checking only that hash columns are populated. The original-path categories distinguish a verified file that never moved (`PRESENT_MATCH`), a file whose digest or size changed (`PRESENT_MISMATCH`), and a missing file (`MISSING`). `unclassified` explicitly surfaces legacy rows with absent or unknown recovery evidence rather than silently hiding them.

The cross-JVM hard-crash test also runs the production deletion recovery classifiers after the holder JVM is killed: it proves the deterministic staged path is selected and that the observed SHA-256 plus byte size produce `STAGED_MATCH` before the atomic restore is attempted. This ties the filesystem/process crash harness to the same evidence decision used by production reconciliation, rather than testing file movement alone.

The PostgreSQL-backed dual-instance Spring context integration test exercises the V72 index itself: it appends a system interruption event, attempts a second event with the same execution ID, and requires PostgreSQL to reject the duplicate. It also verifies that the surviving row has NULL actor/subject IDs and a populated audit-chain position/hash. This checks database enforcement and hash-chain insertion rather than only inspecting migration text or mocked SQL.

Each `BACKUP_QUARANTINE_FILE_DELETE_INTERRUPTED` event is unique per deletion execution ID. V72 enforces this with a partial unique index on the event type and `detail_json.deletionExecutionId`, so a duplicate system recovery event cannot be appended even if a future caller bypasses the service-level execution lock. The unique constraint is intentionally fail-closed: a duplicate append fails the enclosing recovery transaction rather than silently being treated as a new recovery.

The PostgreSQL 16 CI probe additionally holds the exact execution-lock namespace while a stale `PREPARING` record exists and verifies that a contender cannot recover it. It then terminates the worker backend, confirms the lock is released, and performs the stale conditional transition while holding the acquired lock. This exercises the cross-instance coordination and recovery contract at the PostgreSQL session/transaction level. It is still not a full Spring application crash test with the production service and a mounted backup volume.

### Ambiguous quarantine deletion recovery evidence

If both the original quarantine path and the execution-specific staging path exist after an interrupted deletion, reconciliation records `AMBIGUOUS_COPIES`. It does not select either copy, calculate a preferred digest, restore, retry deletion, or clean either file. The review queue exposes this category separately and recommends preserving both copies for storage-administrator investigation. The original managed quarantine directory and relative path are validated before the staging entry is inspected, so a staged file cannot bypass original-path safety checks.


### Hard-exit coverage for reviewed staged-file restoration

The file-stager test suite also launches a separate JVM that performs the production `restore()` atomic move and immediately calls `Runtime.halt()`. The parent verifies the restored quarantine file and then repeats the restore operation, proving the file operation is idempotent across the boundary where the filesystem move succeeded but the surrounding review/audit transaction may not have committed. A separate test creates both original and staged paths and verifies that restore refuses to choose either copy and preserves both. This tests the filesystem boundary and retry primitive; it does not replace a full Spring transaction + PostgreSQL integration test of the review endpoint.


### Completing the reviewed staged-file restoration state transition

A successful `RESTORE_STAGED` review now completes both sides of the recovery operation in the same database transaction as the append-only review and audit records. After the production stager verifies and atomically restores the file, the quarantine returns from `DELETE_FAILED` to `QUARANTINED`, its integrity evidence is refreshed from the verified manifest, and the previously approved deletion request becomes `CANCELLED` while retaining its original requester and approver evidence. The reviewer is recorded as the cancellation actor. This releases the active deletion-request slot so a future deletion must go through a new cooling period and independent approval.

The V71 migration adds guarded database transitions for this path and extends the deferred cross-table invariant: a failed execution may coexist with a restored `QUARANTINED` file only when its latest execution has a matching `RESTORE_STAGED` review, the original request is cancelled by that reviewer, and the retention reservation remains reserved. A filesystem move that succeeds before a database rollback remains safely retryable because the stager's restore operation is idempotent.
