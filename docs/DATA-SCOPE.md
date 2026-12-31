# Role-based user data scopes

Duno now provides the first enforced row-level data-scope slice for the identity user directory.

## Scope types

| Type | Visibility |
| --- | --- |
| `ALL` | All user records |
| `DEPARTMENT` | Users whose direct department matches the current user's department |
| `DEPARTMENT_TREE` | Users in the current user's department and active descendant departments |
| `SELF` | The current user's own record |

Scopes from multiple active roles are combined as a **union**. For example, a user with one SELF role and one DEPARTMENT role can see their own record plus records in their department. Disabled roles do not contribute a scope. Missing role-scope rows fail closed to SELF.

Existing privileged separation-of-duties roles are seeded with ALL to preserve their existing administrative visibility. Their scope is fixed by a database trigger and cannot be changed or deleted. Ordinary roles start with SELF.

## API

Both endpoints are under `/api/v1/security/roles`:

- `GET /{roleCode}/data-scope` requires `security.role.read`.
- `PUT /{roleCode}/data-scope` requires `security.role.manage` and accepts `{"scopeType":"SELF"}` (or one of the other supported values).

Changes are attributed to the authenticated active user and written to the append-only security event stream. The API rejects changes to privileged SOD roles.

## Enforcement boundary

The scope is enforced in user-directory search and single-user detail retrieval, department and position directory reads, department/position user aggregates, and developer data-model catalogs. Directory row visibility and aggregate user counts are filtered by the same server-derived scope; callers cannot widen access by supplying a department filter. Mutation guards also restrict department creation/reparenting/disabling to visible departments (root-level department operations require ALL scope), restrict position creation/updates/disabling to visible departments, and restrict user creation to visible departments. They enforce user row scope before account status changes, department transfers, profile updates, setup-token reissue, role assignment/revocation, position assignment/revocation, and login-lock recovery. Missing role-policy rows are treated as SELF even when another assigned role has a broader scope. Department-tree visibility, user-directory reads, department-directory reads, position-directory reads, department-assignment guards, and department reparent-cycle checks use PostgreSQL recursive CTEs with `UNION` (not `UNION ALL`), deduplicating visited department IDs so malformed cyclic hierarchies cannot cause unbounded traversal. Tests assert the cycle-safe query shape and reject departments outside the visible subtree. Department-tree visibility is calculated by recursive PostgreSQL queries; callers cannot submit an actor ID or scope filter to widen their own access.

Developer model visibility is anchored to the model's recorded `created_by` user reference (the service does not expose an owner override): SELF sees models created by the actor; DEPARTMENT and DEPARTMENT_TREE evaluate the creator's current department; ALL retains platform-wide visibility. The same guard covers model details, schema/release inspection, relation definitions and target models, migration records/approvals/tasks/events/preflight, and read-only release DDL manifests. Models with a legacy NULL creator remain visible only to ALL scope. This does not introduce ownership reassignment or tenant isolation.

Backup visibility is currently enforced for artifact listing (by artifact creator), backup execution history (by execution actor), and restore execution history (by restore actor). Backup integrity attestation checks the artifact creator's current scope before changing the record, and restore execution checks the source artifact creator before starting. Consolidated restore reports, operator-reported restore rehearsal reads/writes, platform file verification, PostgreSQL archive inspection (including their evidence-list endpoints), interactive retention previews/aggregates, and quarantine listing/verification/restore/quarantine actions also enforce the artifact creator's current scope. Retention evaluation invoked by the system scheduler remains an explicitly system-wide operation; its global aggregate history is visible only to ALL-scope accounts. Reservation listing and reserve/release actions, plus quarantine deletion-request listing/request/approval/cancellation, also enforce the artifact creator's current scope. These are object-level gates in addition to `developer.model.read` / `developer.model.manage`; a caller cannot use another artifact ID to restore or inspect a consolidated evidence report for an out-of-scope backup. Deletion execution history, per-request physical deletion execution, deletion review history/queue/summary, and review actions now enforce the artifact creator's current scope. Reconciliation run history and global reconciliation status are platform-wide operational aggregates and are visible only to ALL-scope accounts; scheduler reconciliation and immutable run recording remain system operations. Backup operational alert history, metrics, assignee directory search, global alert assignment/acknowledgement/manual resolution/action history, and SLA performance/escalation history now require ALL data scope because they expose platform-wide operational state. Personal assigned-alert queues and notification inbox/read operations remain restricted to the current user; automatic alert observation, recovery and SLA escalation remain system operations. Storage filesystem capacity, registered local-manifest totals, capacity-sample history, and global retention-policy read/history/change operations also require ALL scope; capacity sampling and scheduler policy reads remain system operations.

Audit event search and CSV export now apply the current actor's server-derived row scope to both the event actor and (when present) subject: SELF sees events where both referenced users are the actor; DEPARTMENT and DEPARTMENT_TREE require both referenced users to be in the corresponding visible department set; ALL sees all events. System-generated events without an actor are restricted to ALL scope. Full append-only hash-chain verification is a platform-wide integrity operation and now also requires ALL scope. The independent verifier is documented to use a dedicated database role with SELECT-only access to the audit event table, and CI verifies that role cannot insert, update, or delete events; the dedicated audit read/export/chain-verification permissions remain independently required, and the export row limit and CSV formula neutralization are unchanged.

This is a bounded identity-and-developer rollout, not yet the platform-wide data-permission system. Other identity, developer, audit, backup, and future business queries must adopt the same server-side policy before Duno can claim comprehensive row-level data-scope enforcement. Column-level masking, tenant isolation, and tenant lifecycle management remain separate future work.

## Validation

Automated tests cover scope union resolution and anonymous identity rejection. GitHub Actions is the authority for build/test status. Deployment-level PostgreSQL migration and authorization integration tests remain necessary before production use.
