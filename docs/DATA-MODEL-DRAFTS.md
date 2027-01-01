# Data model drafts

## Scope in this release

The developer workspace stores data-model metadata and immutable release contracts. It supports model draft creation, listing, detail retrieval, draft updates, archival, read-only SQL preview, and versioned release snapshots. Drafts include declarative index and relation definitions. Publishing records field security metadata, indexes, relations, generated table/index SQL and its SHA-256 digest in the immutable release snapshot. The runtime now provides LIST/READ/CREATE/UPDATE operations through the developer records API, including model-level grants, row-data scope, optimistic concurrency, write auditing and scoped relation reads. This still does not create physical business tables, execute user-authored SQL, register generated /api/v1/data/{modelCode} routes or generate files into a project. CRUD contract/source/OpenAPI previews remain release-bound descriptions and scaffolds. Migration V99 registers model-scoped CRUD permission catalog entries; migration V100 adds opt-in sensitive-field metadata and separate field READ/WRITE permission catalog entries. Neither migration grants these permissions to ordinary roles; administrators must assign them through the existing audited role-permission workflow. DDL execution remains disabled.

## API

All endpoints require an authenticated session and check a database-backed permission on every request.

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| GET | /api/v1/developer/models | developer.model.read | List model drafts |
| GET | /api/v1/developer/models/{id} | developer.model.read | Read model, fields and index definitions |
| POST | /api/v1/developer/models | developer.model.manage | Create a draft with optional declarative index definitions |
| PUT | /api/v1/developer/models/{id} | developer.model.manage | Replace draft fields and optional declarative index definitions |
| GET | /api/v1/developer/models/{id}/preview | developer.model.read | Generate a read-only PostgreSQL CREATE TABLE preview |
| GET | /api/v1/developer/models/{id}/schema-drift | developer.model.read | Compare the latest immutable release contract with the current PostgreSQL table (read-only) |
| GET | /api/v1/developer/models/{id}/migration-plan | developer.model.read | Compare the current draft with the latest release and classify schema risks |
| GET | /api/v1/developer/models/{id}/releases | developer.model.read | List immutable published schema snapshots |
| GET | /api/v1/developer/models/{id}/releases/{releaseNumber}/crud-contract | developer.model.read | Preview CRUD route, field-validation and relation contracts from an integrity-verified immutable release (no runtime routes are registered) |
| GET | /api/v1/developer/models/{id}/releases/{releaseNumber}/source-preview | developer.model.read | Generate deterministic Java record, TypeScript API types and Vue list-page source scaffolds from an integrity-verified immutable release (preview only) |
| GET | /api/v1/developer/models/{id}/releases/{releaseNumber}/openapi | developer.model.read | Export an OpenAPI 3.1.0 JSON document from an integrity-verified immutable release contract (preview only) |
| GET | /api/v1/developer/models/{id}/migration-records | developer.model.read | List immutable migration-plan audit records |
| POST | /api/v1/developer/models/{id}/migration-records | developer.model.manage | Persist a deduplicated migration-plan snapshot (does not execute DDL) |
| GET | /api/v1/developer/models/{id}/migration-approvals | developer.model.read | List approval decisions and validity |
| GET | /api/v1/developer/models/migration-records/{recordId}/preflight | developer.model.read | Check snapshot integrity, approval expiry and current draft/release versions (read-only) |
| GET | /api/v1/developer/models/migration-records/{recordId}/preflight-evidence?afterId={cursor}&limit={size} | developer.model.read | Read immutable persisted preflight evidence history in bounded pages (default 50, maximum 200) |
| POST | /api/v1/developer/models/migration-records/{recordId}/tasks | developer.model.manage | Create or return an idempotent PREPARED task after locking and rechecking the approved plan |
| GET | /api/v1/developer/models/{id}/migration-tasks | developer.model.read | List migration tasks and current status |
| GET | /api/v1/developer/models/migration-tasks/{taskId}/inspection | developer.model.read | Recheck task/plan integrity, approval expiry, draft versions and fail-closed execution availability |
| GET | /api/v1/developer/models/migration-tasks/{taskId}/events?afterId={cursor}&limit={size} | developer.model.read | Read append-only task lifecycle events in bounded pages (default 100, maximum 200) |
| POST | /api/v1/developer/models/migration-tasks/{taskId}/cancel | developer.model.manage | Cancel a PREPARED task; no SQL is executed |
| POST | /api/v1/developer/models/migration-records/{recordId}/approve | developer.model.manage | Approve an unchanged plan for 24 hours |
| POST | /api/v1/developer/models/migration-records/{recordId}/reject | developer.model.manage | Reject an unchanged plan |
| POST | /api/v1/developer/models/{id}/releases | developer.model.manage | Publish a versioned schema snapshot (expectedVersion required) |
| POST | /api/v1/developer/models | developer.model.manage | Create a draft |
| PUT | /api/v1/developer/models/{id} | developer.model.manage | Replace draft metadata and fields |
| DELETE | /api/v1/developer/models/{id} | developer.model.manage | Archive a draft (not physical deletion) |

The initial sys_admin role receives read and manage permissions through Flyway migration V18. Runtime authorization still checks the active user, active role, and current permission grants.

## Read-only business record query API

The first real runtime operation is now a paginated, read-only query endpoint:

`GET /api/v1/developer/models/{modelId}/records?page=1&pageSize=20`

The endpoint always uses the model's latest published release; clients cannot choose an older physical contract. Before touching a business table, the server:

1. Resolves the model and checks the exact `data.{modelCode}.read` grant against current database role assignments.
2. Checks that the model creator is within the current actor's existing user data scope.
3. Loads the latest release and verifies the SQL SHA-256, snapshot model code, snapshot table name and canonical physical table name.
4. Validates every field identifier/type and confirms that the physical table and all expected system/model columns exist in the current schema.
5. Applies the server-derived `created_by` row-scope predicate to both COUNT and SELECT statements.

The query selects only the immutable release's allow-listed fields plus `id`, `created_by`, `updated_by`, `version`, `created_at` and `updated_at`; it never uses `SELECT *`. Ordering is fixed to descending record ID. Page size is limited to 100 and values are bound parameters.

LIST and READ are live business-record operations. CREATE and UPDATE are also exposed through the same release-bound service with field validation, unique-conflict handling, optimistic concurrency and transactional write audit. Soft DELETE and RESTORE use an application-owned `duno_data_model_record_state` overlay, leaving generated business tables unchanged while DDL execution remains disabled. A distinct model `delete` permission is registered for existing and newly created models; it is not automatically granted to any role. Delete and restore both require an `expectedVersion`, enforce the model creator's current row scope, update the physical record version, and append transactional audit events. LIST, READ, UPDATE, relation source/target lookup and relation validation all exclude rows whose overlay state is `DELETED`; restore is the only operation that can make such a row visible again. The overlay retains the most recent delete/restore timestamps and actors, while each lifecycle transition is preserved in the append-only security-event chain. Sensitive fields are excluded from SELECT projections unless the caller has the field-specific read grant; list and relation responses report redactedFields. Writes to submitted sensitive fields require a separate field-specific write grant. Ordinary fields preserve the previous model-level permission behavior. The query does not create tables or execute DDL. A model with no physical table matching its latest published contract fails closed.

## Read, create and optimistic update runtime operations

Before any LIST/READ/CREATE/UPDATE query, runtime access now compares the current physical table's complete column contract against the immutable release: required system columns, absence of unexpected columns, PostgreSQL types, STRING lengths, NULL constraints, single-column UNIQUE constraints, DECIMAL precision/scale and the single-column `id` primary key. Any missing or drifted column fails closed; the CRUD API does not attempt automatic repair. This column-level gate complements the read-only schema-drift inspection and still does not prove foreign-key/data integrity.

The records API includes runtime LIST/READ/CREATE/UPDATE plus the following lifecycle and relation operations:

- `GET /api/v1/developer/models/{modelId}/records/{recordId}`: reads one record using the same model READ grant, current model-creator scope, latest-release integrity check and row-scope predicate as the list endpoint. A record outside the actor's row scope is reported as not found.
- `POST /api/v1/developer/models/{modelId}/records`: requires the model CREATE grant. The request contains only a `values` map. The server rejects unknown/unpublished fields and system-managed columns, validates each field against the latest release type and constraints, enforces required fields, and supplies `created_by`, `updated_by` and initial `version=1` from the authenticated identity.
- `PUT /api/v1/developer/models/{modelId}/records/{recordId}`: requires the model UPDATE grant and an `expectedVersion`. The update statement combines record ID, expected version and row-scope predicate in the same SQL statement, increments version atomically, and refreshes `updated_by` / `updated_at`. A stale version returns HTTP 409 (`MODEL_RECORD_VERSION_CONFLICT`); a record outside the actor's scope returns the same HTTP 404 (`MODEL_RECORD_NOT_FOUND`) as a missing record.
- `DELETE /api/v1/developer/models/{modelId}/records/{recordId}?expectedVersion={version}`: requires the distinct model DELETE grant. It increments the physical record version and inserts/updates the soft-delete overlay in the same transaction; already-deleted or out-of-scope records are not disclosed.
- `POST /api/v1/developer/models/{modelId}/records/{recordId}/restore?expectedVersion={version}`: requires the same model DELETE grant, locks the physical record before its overlay state (matching delete's lock order), and restores only a currently soft-deleted row. A stale version returns HTTP 409; missing, already-restored or out-of-scope records return the normal record 404.
- `GET /api/v1/developer/models/{modelId}/records/deleted?page={page}&pageSize={size}`: requires the model DELETE grant and current row scope. It returns only record ID/version, deletion timestamp/actor and lifecycle-state version; it never projects business fields. The listing itself appends a security event with release identity, pagination and result count. The developer workspace provides a paginated recovery panel; restore uses the record's current optimistic version.
- `GET /api/v1/developer/models/{modelId}/records/{recordId}/lifecycle-history?page={page}&pageSize={size}`: requires the model DELETE grant and verifies the physical record remains inside the caller's current row scope before reading the append-only audit chain. It returns only soft-delete/restore event ID/type, actor, timestamp, record version, chain position and event hash; it does not expose business field values or arbitrary audit detail. Each history lookup is itself appended as a separate security event. The recovery panel displays the paginated timeline and a short event-hash fingerprint.
- `GET /api/v1/developer/models/{modelId}/records/deleted/retention-preview?minimumAgeDays={days}&page={page}&pageSize={size}`: requires the model DELETE grant; minimum age is bounded to 30–3650 days. It previews only records still marked DELETED whose latest lifecycle event is a soft-delete event with a non-null audit hash, and applies the caller's current row scope. The result contains lifecycle metadata and the matching audit event ID/hash only. Every preview request is audited. This is strictly `PREVIEW_ONLY_NO_DATA_DELETED`: it does not delete physical rows, lifecycle state, or audit history, and is not a persistent retention policy or a cleanup approval.
- `GET /api/v1/developer/models/{modelId}/retention-policy`: reads up to 50 immutable policy proposals and decisions; requires `developer.model.read` and current model-owner row scope.
- `POST /api/v1/developer/models/{modelId}/retention-policy`: proposes a 30–3650 day retention age with a required reason; requires `developer.model.manage`. The model row is locked before the next sequential policy version is inserted. Proposal records are immutable and audited.
- `POST /api/v1/developer/models/retention-policy-versions/{policyVersionId}/approve|reject`: records one independent decision; requires `developer.model.manage`, current model-owner row scope, and a reviewer different from the proposer. Approval/rejection records are append-only. Database triggers reject updates/deletes and enforce separation of duties.
- `GET /api/v1/developer/models/{modelId}/records/deleted/retention-preview/current`: uses the latest independently approved policy. Pending or rejected proposals do not replace the currently effective approved policy. The endpoint remains preview-only; no physical cleanup is implemented.
- `POST /api/v1/developer/models/{modelId}/cleanup-batches/current`: creates an immutable cleanup approval batch from the complete candidate set under the latest approved policy. The batch binds policy version, release number/digest, candidate metadata snapshot and SHA-256. A batch is limited to 5000 candidates; larger sets are rejected rather than silently truncated. Creation requires a department or ALL row scope (SELF-only cannot support an independent reviewer). Batch listing/detail and decisions are restricted to reviewers with the same effective row-scope signature as the requester, preventing snapshot metadata from bypassing row-level visibility.
- `GET /api/v1/developer/models/{modelId}/cleanup-batches`: lists the latest 50 batch summaries. `GET /api/v1/developer/models/{modelId}/cleanup-batches/{batchId}` retrieves the candidate snapshot after verifying its canonical JSON SHA-256.
- `POST /api/v1/developer/models/cleanup-batches/{batchId}/approve|reject`: records one independent reviewer decision. The requester cannot decide their own batch. Before approval, the server locks the model first, then the batch, confirms the bound policy and release are still current, recomputes the complete candidate set under the current row scope, and compares its canonical digest with the stored snapshot. Any policy/release/candidate drift blocks approval and records a blocked-attempt audit event. Rejected batches do not require the candidate set to remain current.
- Cleanup batch approval is authorization evidence only. It does not execute physical DELETE, alter lifecycle state, remove audit events, or create a cleanup executor. No endpoint currently consumes an approved batch to delete data.
- `POST /api/v1/developer/models/{modelId}/cleanup-batches/{batchId}/preflight`: performs a second review after approval. It locks the model before the immutable batch, checks the independent approval, latest approved policy, current release digest, canonical stored snapshot and freshly recomputed complete candidate digest. It appends `READY_FOR_REVIEW` or `BLOCKED` evidence; a passed preflight is not execution authorization.
- `GET /api/v1/developer/models/{modelId}/cleanup-batches/{batchId}/preflights`: returns the latest 20 immutable preflight attempts and records the history read in the security event chain. Both endpoints enforce the current model row scope and the exact row-scope signature bound to the original request.
- V104 stores append-only preflight evidence, including the approval ID, policy/release identity, approved and rechecked candidate digests/counts, blocker codes and reviewer. A database constraint fixes `physical_deletion_enabled = FALSE`; triggers reject evidence updates/deletes and validate its binding to the original batch and approval. No physical cleanup endpoint or executor exists.

STRING/TEXT/INTEGER/DECIMAL/BOOLEAN/DATE/DATETIME values are type checked; numeric precision and string/text lengths are bounded. Values remain bind parameters, and column names are selected only from the immutable release field allow-list. Successful CREATE/UPDATE writes append a security event in the same transaction. A relation can also be read independently through `GET /api/v1/developer/models/{modelId}/records/{recordId}/relations/{relationCode}`. The endpoint first applies the source model READ permission and row scope, obtains only the declared source relation field, then resolves the target model with READ permission and its own row scope; target projection contains only published fields and system columns. Null relation values return a null target record only after the target model READ permission, release contract and sensitive relation-key grant are checked. Missing/out-of-scope source records return the normal source 404; missing/out-of-scope targets share the relation-target 404. The target field must still be unique and type-compatible (the system `id` target accepts INTEGER source fields only). This endpoint does not expose unrestricted graph traversal or bypass either model's permissions.

When a write supplies a relation field, the service loads the relation only from the integrity-verified source release snapshot, resolves the target model's latest integrity-verified release, requires target-model READ permission, applies the target creator/data-row scope in the existence query, and verifies that the target field is still present, unique and type-compatible. Missing and out-of-scope targets share HTTP 404 (`MODEL_RECORD_RELATION_TARGET_NOT_FOUND`). Database unique violations during CREATE/UPDATE return HTTP 409 (`MODEL_RECORD_UNIQUE_CONFLICT`) rather than an opaque 500.

These APIs do not create or alter physical tables. Because the platform's DDL executor remains disabled, a model without an already-existing physical table matching its latest published release still fails closed. Single-level relation reads now enforce READ permission and row scope independently on source and target models. Field-level sensitive read/write controls are available, but tenant isolation, deleted-record retention policy, multi-hop relation traversal, and a complete read-access audit remain outstanding; this is not yet a production-complete CRUD runtime.

## Business record row-scope predicate groundwork

A reusable `ModelRecordDataScopeSql` helper now builds parameterized predicates against the system-managed `created_by` column. It covers SELF, DEPARTMENT and DEPARTMENT_TREE policies, unions permissions from multiple active roles, always retains the actor's own records, and uses a cycle-safe recursive `UNION` for department trees. The table alias is allow-listed and all values remain bind parameters; a missing actor department cannot broaden access.

This helper is connected to LIST/READ/CREATE/UPDATE/soft DELETE/RESTORE and relation reads. The predicate is applied in the database statement itself, including the UPDATE target row and both sides of relation lookup. CREATE sets `created_by` from the authenticated principal. This creator-based scope is not tenant isolation.

## System-managed business record columns

New physical-table SQL previews now include three columns that are not user-defined model fields:

- `created_by BIGINT NOT NULL`: server-owned creator identity; the future CREATE service must set it from the authenticated principal and never accept it from request JSON.
- `updated_by BIGINT NOT NULL`: server-owned last-modifier identity; CREATE and UPDATE must set it from the authenticated principal.
- `version BIGINT NOT NULL DEFAULT 1`: optimistic concurrency token; a future UPDATE must compare the submitted version and increment it atomically, returning a conflict when no row matches.

The read-only schema-drift comparison recognizes these columns as part of the generated physical contract. These columns are metadata/DDL-preview groundwork only: no runtime business table is created by this change, and no CRUD route is enabled. `tenant_id` and `deleted_at` remain reserved identifiers and are not generated in physical business tables. Soft delete is implemented through the central state overlay; tenant lifecycle/isolation remains unimplemented. The current creator-based data-scope model must not be mistaken for tenant isolation.

## Sensitive field permissions

Migration V100 adds a sensitive boolean to model field metadata, defaulting to false. Existing fields remain non-sensitive, so existing roles and clients retain their current behavior unless a model author explicitly marks a field sensitive. The immutable release snapshot carries this flag; old snapshots without it deserialize as non-sensitive for compatibility.

For each field, V100 registers two deterministic permission catalog entries without granting either to any role: data.{modelCode}.field.{fieldToken}.read and data.{modelCode}.field.{fieldToken}.write. The field token contains a short field-code prefix and a digest of the model/field identity so the full permission code always fits the catalog's 128-character limit. The same algorithm is centralized in PermissionCodes.DataModel.

LIST and READ omit sensitive columns from SQL projection when the caller lacks the field READ grant; LIST and relation responses also return redactedFields so clients can distinguish an omitted protected value from an ordinary null. Single-record READ preserves its existing map response shape and omits unauthorized sensitive keys. Successful LIST/READ/RELATION operations append a `DATA_MODEL_SENSITIVE_FIELD_ACCESS` event whenever the model contains sensitive fields that are read or redacted. The event records the actual model ID/code, immutable release number and digest, operation, record ID when applicable, sensitive field codes returned, sensitive field codes redacted, and result count; it never records field values. Relation reads separately audit sensitive source-key use and sensitive target projections/redactions. The event is written in the same transaction as the read so a failed read cannot leave a success event. Ordinary reads with no sensitive fields do not create this event. Audit readers can find these events through the existing `/api/v1/audit/events` query using the event type. Relation lookup through a sensitive source field requires that source field's READ grant; a sensitive target key also requires its own READ grant before it can be used for relation resolution; the target model applies its field READ grants independently to the returned projection. CREATE/UPDATE require the field WRITE grant only for sensitive fields included in the submitted values. Read and write grants are independent. Administrators assign these catalog permissions using the existing audited role-permission workflow; no grant is inherited from the model-level CRUD permission.

The model editor exposes the sensitive flag, and the CRUD/OpenAPI contract previews expose the corresponding permission identifiers. Changing a field's sensitivity is classified as a SECURITY change requiring manual review; it does not generate or execute physical DDL. The DDL executor remains disabled.

## Model-scoped CRUD permissions

Each data model receives three permission catalog entries using the same codes emitted by its CRUD contract:

- `data.{modelCode}.read`
- `data.{modelCode}.create`
- `data.{modelCode}.update`

Migration V99 backfills these entries for existing models and installs a database trigger to register them transactionally when a new model is created. The resource identifier is deterministic and bounded to the permission catalog's 64-character resource column. A permission-code collision with a different resource/action binding aborts the transaction rather than silently reusing another permission.

No role receives these permissions automatically. An administrator must grant the exact model permission to an ordinary role through the existing role-permission management API; grants and revocations continue to be audited and protected by separation-of-duties rules. The server now centralizes the model-code/action mapping in `PermissionCodes.DataModel` and exposes `PermissionAuthorizationService.requireDataModelPermission(modelCode, action)`. Only the `READ`, `CREATE` and `UPDATE` actions are accepted, and model identifiers are validated against the same lowercase identifier pattern before any permission lookup. The CRUD contract generator uses this same mapping, preventing its advertised permission codes from drifting away from runtime authorization checks. The catalog entries are authorization metadata only: they do not register CRUD routes, create physical tables, or imply that row-level data-scope enforcement is already implemented for business records.

## Identifier and field rules

- Model codes use lowercase ASCII letters, digits and underscores; the first character must be a letter.
- Field codes use the same alphabet and cannot use platform-owned names such as id, created_at, updated_at, tenant_id or version.
- Supported metadata types: STRING, TEXT, INTEGER, DECIMAL, BOOLEAN, DATE and DATETIME.
- A model supports at most 100 fields. An empty field list is allowed while a draft is being designed.
- Length limits (1–4000) apply only to STRING and TEXT.
- Duplicate field codes and unsupported types are rejected before persistence. Database constraints independently reject reserved platform field names, blank names and negative sort positions.
- Model changes and their audit events are committed in the same transaction.
- Only DRAFT models can be edited. Updates require the version currently loaded by the editor; stale edits return HTTP 409 instead of silently overwriting newer changes. Archival preserves the model and its field definitions.

## SQL preview

The preview maps the supported metadata types to PostgreSQL types and generates a deterministic physical table name with a short SHA-256 suffix to stay within PostgreSQL's 63-character identifier limit. Only validated model and field identifiers are interpolated into the preview. The preview is informational and is never sent to a database execution API.

## Versioned releases

Publishing locks the draft row, verifies the editor's expected version, and stores an immutable JSONB snapshot containing the field contract and generated DDL. Each release records the source draft version, deterministic physical table name, SHA-256 digest and actor. Release rows reject UPDATE and DELETE at the database layer. Release-history reads verify that each snapshot's embedded table name matches its indexed table name and that the SHA-256 digest matches the embedded SQL. Migration planning refuses to proceed if the latest release fails this integrity check. Publishing increments the model version and published release number atomically. This is a metadata release only: it does not execute DDL or provision a physical table.

## CRUD API contract preview

The release history offers a read-only CRUD API contract preview for each integrity-verified immutable release. The service reads the indexed table name, SQL digest and JSONB snapshot together, verifies that the embedded table name and SQL digest still match, and derives a stable contract from the snapshot's fields and relations rather than the mutable draft.

The preview currently describes paginated LIST, single-record READ, CREATE and partial UPDATE operations, JSON field types, create-time required flags, length/uniqueness metadata, date formats, relation targets and intended permission codes. DELETE remains omitted from the descriptive CRUD contract and source scaffold; runtime soft-delete is a separately permissioned lifecycle API using the central state overlay. The contract is not an executable route registry: no business table is queried, no CRUD controller is generated, and no write operation is exposed. Runtime generation remains future work and must implement server-side operation permissions, row-level data scope, relation-scope checks, validation, concurrency control and audit events.

## CRUD source generation preview

The release history also offers deterministic source scaffolds derived from the same integrity-verified immutable release. The preview currently contains a Java record DTO, TypeScript record/page/API contracts and a Vue 3 paginated list-page scaffold. Sensitive fields are optional in the generated TypeScript record, the page contract exposes redactedFields, and the default Vue list scaffold omits sensitive columns entirely. Each generated file includes a SHA-256 digest, and repeated generation from the same release produces byte-identical content. Model and field identifiers are validated before they are emitted into source; labels and free-form descriptions are not interpolated into code.

This is a source preview, not an in-place project generator. The endpoint does not write files, alter the repository, compile generated code, register routes or execute SQL. The Vue scaffold accepts an API adapter through props; a production adapter and runtime CRUD service are not yet provided. Create/update forms, server-side validation, operation permissions, row-level data scope, relation-scope checks, concurrency handling and audit integration remain required before generated screens can be used for production data access.

## OpenAPI 3.1 export preview

The release history can export a deterministic OpenAPI 3.1.0 JSON document from the integrity-verified CRUD contract. It describes the planned paginated LIST, single-record READ, CREATE and partial UPDATE operations; path/query parameters; JSON request/response schemas; create-time required fields; string length and date formats; and standard error response statuses. The document includes Duno extensions for the intended permission code, row-data-scope requirement and source release fingerprint. The UI supports viewing and copying the JSON document.

The export is descriptive metadata only. It does not register routes, execute SQL or provide a running CRUD service. Permission and row-scope extensions document requirements; generated API implementations must still enforce them server-side. Relation expansion/nested writes and DELETE are not generated. The OpenAPI output must not be treated as a runtime security boundary or proof that the physical business table exists.

## Physical schema drift inspection

`GET /api/v1/developer/models/{id}/schema-drift` compares the latest release's integrity-verified immutable field snapshot with the physical table in PostgreSQL's current schema. It reports `NOT_PUBLISHED`, `TABLE_MISSING`, `IN_SYNC` or `DRIFTED`. The comparison covers missing/unexpected columns, PostgreSQL data types, STRING length, NULL constraints, single-column UNIQUE constraints, DECIMAL precision/scale (NUMERIC(18, 4)), and single-column primary-key membership for the platform id column. Composite unique constraints are not treated as per-column uniqueness. The endpoint also compares declared ordinary/unique indexes by deterministic physical name, ordered key columns and uniqueness, reporting `MISSING`, `MISMATCH` and unowned `UNEXPECTED` indexes. Indexes must be valid, ready and live; invalid, not-ready or detached indexes, as well as indexes using expressions, predicates (partial indexes) or INCLUDE columns, do not count as a match. Constraint-owned indexes (primary/unique constraints) are excluded from standalone-index comparison. It is a read-only inspection: it does not execute DDL or attempt repairs. Composite unique constraints, composite primary keys, foreign keys and row data remain outside this comparison; the endpoint must not be treated as a complete schema attestation. A valid metadata release still does not imply that a physical table exists.

## Migration planning

Migration plans can be persisted as immutable audit records with `POST /api/v1/developer/models/{id}/migration-records` and listed with `GET /api/v1/developer/models/{id}/migration-records`. Records are deduplicated by model, source release, target draft version and canonical JSONB SHA-256. The snapshot is hashed after PostgreSQL JSONB canonicalization so read-time verification is stable. Records are immutable at the database layer. Recording a plan does not approve or execute DDL.


Migration plans support one immutable approval or rejection decision bound to the exact plan SHA-256. Approval requires a different user from the plan author, rechecks that the model remains a draft at the recorded version and source release, and expires after 24 hours. The approval list marks an approval usable only while its decision is APPROVED, the digest matches, the draft remains at the exact reviewed version and source release, and the expiry is still in the future. Rejected decisions are shown as rejected, never as usable approvals. PostgreSQL also enforces the separation-of-duties rule and exact plan-digest binding on approval inserts, so direct SQL cannot bypass the application check. Decisions cannot be edited or deleted; changed drafts require a newly recorded plan and a new review. Approval is an audit gate only and does not enable DDL execution. The read-only preflight endpoint checks the record digest, approval decision/hash/expiry, model status, draft version and source release, and returns explicit blockers. Even a clean preflight reports executionEnabled=false; physical DDL execution remains unavailable. A task can be prepared only after the service locks the migration record, approval and model rows and repeats the digest, approval expiry and exact-version checks inside one transaction. A unique migration-record constraint and deterministic idempotency key prevent duplicate task creation. Task creation writes an append-only event and remains in PREPARED with executionEnabled=false; it does not run SQL. PostgreSQL enforces a composite foreign key tying each task's migration record, model and plan digest together, so a task cannot be attached to a different model or altered plan. A task may be cancelled only from PREPARED while execution remains disabled. Cancellation locks the task row, updates its state once, records an append-only event and audit entry, and cannot be used to stop or rewrite a running/completed task. The task-event read API exposes the ordered event history, including the actor, status transition, timestamp and explanatory detail. Event history is cursor-paginated by immutable event ID; page sizes are bounded to 200 to avoid unbounded result sets. Task inspection rechecks the task-to-record digest, snapshot integrity, approval validity and expiry, separation of duties (the approver must differ from the plan author), current draft/release versions and task state. It always reports executionAvailable=false and includes the explicit platform execution blocker, even when all metadata checks pass. Database triggers validate that the initial TASK_PREPARED event matches the task creator and PREPARED state, and that TASK_CANCELLED matches the persisted CANCELLED state. Duplicate event types per task are rejected.

The migration-plan endpoint compares current draft fields, declarative indexes and foreign-key relationships with the latest immutable release snapshot. It classifies nullable field additions as additive, required additions as requiring backfill, field modifications as requiring review, and field removals as destructive. Index additions, removals, ordered field-list changes and uniqueness changes are separately returned in `indexChanges`; every index addition or modification requires review, while removal is classified as destructive. The planner deliberately emits no automatic index DDL because index builds can scan large tables, wait on locks and fail on duplicate data. It emits SQL suggestions only for nullable added columns on an existing released table. First-release plans never emit executable DDL. No migration plan is executed by the application.

## Declarative model indexes

Create and update requests may include an optional `indexes` array. Each entry contains `indexCode`, `fieldCodes`, `uniqueValue` and `sortOrder`. A model supports up to 50 index definitions; each index references 1 to 8 distinct fields already declared by that model. Index codes must match the platform's lowercase identifier rule and be unique within the model. For backward compatibility, create requests that omit `indexes` create a draft without indexes; update requests that omit the property preserve the existing index definitions. An explicit empty array clears all index definitions.

The model detail response includes the current `indexes`. SQL preview emits the CREATE TABLE statement followed by deterministic CREATE INDEX statements. Composite and unique indexes are supported. Physical index names are generated from a SHA-256 digest rather than accepted from the client. Release snapshots retain the exact index metadata and the generated SQL; the SQL digest therefore covers both table and index statements.

The migration-plan endpoint compares field and declarative index changes. Index additions/modifications require manual review; removals are destructive, and the planner emits no automatic index DDL. The read-only schema-drift endpoint compares declared indexes with PostgreSQL physical indexes. Foreign-key relationships are stored in the immutable release snapshot, and the release SQL digest covers the generated ALTER TABLE ADD CONSTRAINT statements. Migration plans compare relation additions, removals and modifications; every relation change requires manual review and no automatic FK DDL suggestion is generated. Publishing still records a release contract only and does not execute the preview SQL.

## Safety boundary

The catalog stores identifiers and metadata as bound SQL parameters. It never concatenates model or field identifiers into SQL and never executes user-supplied SQL. Index SQL previews are rendered only from validated model/index codes and field references; generated physical index names are deterministic SHA-256-derived identifiers. The index catalog is stored as metadata and does not run CREATE INDEX against the database. Physical index and foreign-key drift comparisons are read-only. Relation preview and release SQL are generated only from validated relation metadata; no client-supplied SQL is accepted. Physical schema migration, generated CRUD, data-scope enforcement and source generation require separate implementation and security review before being advertised as available.

## Backup artifact manifest and attestation (metadata-only)

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| GET | /api/v1/developer/backup-artifacts?limit={size} | developer.model.read | List recent backup manifests and operator attestations |
| POST | /api/v1/developer/backup-artifacts | developer.model.manage | Register a storage reference, expected SHA-256, byte size and backup kind |
| POST | /api/v1/developer/backup-artifacts/{id}/attest | developer.model.manage | Record an operator-observed SHA-256 and byte size; marks the manifest ATTESTED or MISMATCH |

Backup artifact records are append-only. The manifest cannot be edited after registration, and its attestation cannot be overwritten. This is deliberately a metadata-only foundation: the API does not connect to object storage, read artifact bytes, create database backups, or perform restore tests. An ATTESTED result means only that the operator-submitted digest and size match the registered manifest; it is not an independent content-integrity check or proof that the backup is restorable. A mismatch is retained as an auditable result and cannot be retried by editing the original record; register a new manifest after investigating the discrepancy.

## Restore rehearsal records (operator-reported)

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| GET | /api/v1/developer/backup-artifacts/{artifactId}/restore-rehearsals?limit={size} | developer.model.read | List immutable restore rehearsal records |
| POST | /api/v1/developer/backup-artifacts/{artifactId}/restore-rehearsals | developer.model.manage | Record a PASS, FAIL or INCOMPLETE operator-reported rehearsal with an evidence reference |

A rehearsal can only reference an artifact whose manifest has an ATTESTED metadata match, and the rehearsal recorder must differ from the backup attester. PostgreSQL enforces both rules and makes rehearsal records append-only. These records are operator reports, not proof of a platform-executed restore: Duno does not yet connect to backup storage or launch an isolated restore environment. Evidence references are retained for later integration with a storage/evidence provider.


## Platform-side local backup verification

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| POST | /api/v1/developer/backup-artifacts/{id}/verify | developer.model.manage | Read a local backup object and independently calculate SHA-256 and byte size |

Configure `DUNO_BACKUP_LOCAL_STORAGE_ROOT` to an existing dedicated directory. Only `local://` references are accepted by this verifier. It resolves the target under the configured root, rejects traversal and symlinks resolving outside that root, opens the resolved file without following a final symlink, streams the bytes to SHA-256, and records MATCH, MISMATCH or UNAVAILABLE as an immutable verification event. This platform verification is separate from the earlier operator attestation and does not imply restoreability. Object-store adapters and automated restore execution remain future work.

The same backup resource exposes `GET /api/v1/developer/backup-artifacts/{id}/verifications?limit={size}` (`developer.model.read`) to retrieve immutable platform verification history, newest first.


## Local backup upload

`POST /api/v1/developer/backup-artifacts/upload` accepts multipart form data with `file` and optional `backupKind` (default `FULL`). The server writes to a temporary file inside the configured `DUNO_BACKUP_LOCAL_STORAGE_ROOT`, enforces `DUNO_BACKUP_UPLOAD_MAX_BYTES` while streaming, computes SHA-256 during the write, fsyncs the file, atomically renames it to a generated filename, and registers the resulting `local://` manifest. If manifest registration fails, the newly stored file is removed. Configure the HTTP multipart cap with `DUNO_BACKUP_UPLOAD_MAX_FILE_SIZE` as well. This endpoint ingests an existing backup dump; it does not execute `pg_dump` itself.


## PostgreSQL full backup execution

`POST /api/v1/developer/backup-artifacts/database/full` invokes `pg_dump` in custom format without a shell, uses the configured datasource host/database/user and passes the password only in the child process environment. The server enforces a wall-clock timeout and maximum output size, writes into the configured backup root, atomically commits the dump, computes SHA-256, and registers a FULL artifact. Execution history is stored in `duno_backup_execution`. The runtime image must include a compatible `pg_dump`; configure `DUNO_PG_DUMP_PATH`, `DUNO_BACKUP_EXECUTION_TIMEOUT`, and `DUNO_BACKUP_LOCAL_STORAGE_ROOT`. JDBC URLs with query parameters are rejected rather than silently dropping TLS/connection options.


## PostgreSQL backup archive inspection

`POST /api/v1/developer/backup-artifacts/{artifactId}/inspect-archive` runs the configured `pg_restore --list` against a local backup artifact and records an immutable inspection result. `ARCHIVE_VALID` means the PostgreSQL client parsed a non-empty archive directory listing only; it does not mean the archive has been restored or that application data is consistent. Configure `DUNO_PG_RESTORE_PATH` and `DUNO_BACKUP_INSPECTION_TIMEOUT`. Results are available from `GET /api/v1/developer/backup-artifacts/{artifactId}/archive-inspections`.


## Isolated PostgreSQL restore execution

`POST /api/v1/developer/backup-artifacts/{artifactId}/restore` performs a real `pg_restore` into a separately configured disposable database. The target URL, username and password must be provided independently using `DUNO_BACKUP_RESTORE_TARGET_URL`, `DUNO_BACKUP_RESTORE_TARGET_USERNAME` and `DUNO_BACKUP_RESTORE_TARGET_PASSWORD`. The restore username and password must both differ from the application's `DUNO_DATABASE_USERNAME` and `DUNO_DATABASE_PASSWORD`; startup-time configuration validation rejects credential reuse. The restore account should have only the privileges needed to replace objects inside this dedicated target database, and must not be a PostgreSQL superuser or a production application account. The target database name must start with `duno_restore_`; production database credentials must never be reused. The operation requires an attested FULL artifact, the latest platform file verification to be `MATCH`, and the latest archive inspection to be `ARCHIVE_VALID`. Restore uses `--clean --if-exists --exit-on-error --single-transaction --no-owner --no-privileges`. Execution history is available at `GET /api/v1/developer/backup-artifacts/restores`. A successful result means pg_restore completed in the configured isolated target only; application-level consistency still needs separate validation.


## Declarative model relations

Model relationships are stored separately from fields and indexes in Flyway V86 (`duno_data_model_relation`). The catalog records a relation code, source field, target model/field, delete/update action and display order. A model supports up to 50 relations. Relation replacement is restricted to DRAFT source models and requires the current model version; a successful replacement increments that version so existing migration approvals become stale.

The API exposes:

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| GET | /api/v1/developer/models/{id}/relations | developer.model.read | Read relation definitions |
| PUT | /api/v1/developer/models/{id}/relations | developer.model.manage | Replace relation definitions using expectedVersion |
| GET | /api/v1/developer/models/{id}/relations/preview | developer.model.read | Render read-only ALTER TABLE foreign-key SQL |

Source and target field types and lengths must match. A target must be the platform id field or a field marked single-column unique, and its model must have at least one published metadata release. `SET NULL` is rejected for required source fields. Supported referential actions are `NO ACTION`, `RESTRICT`, `CASCADE` and `SET NULL`. Identifiers are validated and physical constraint names are SHA-256-derived; client-supplied SQL is never accepted.

The relation SQL preview is informational only. It does not create constraints or validate existing rows. Relation definitions are embedded in immutable release snapshots and covered by the release SQL digest. They are included in migration-plan digests and risk classification, and the read-only physical schema-drift endpoint compares PostgreSQL foreign-key catalogs. The `GET /api/v1/developer/models/{id}/relations/schema-drift` endpoint verifies the latest release snapshot digest and compares declared constraints against PostgreSQL `pg_constraint`, including source/target tables and columns, ON DELETE/ON UPDATE actions, validation status, missing/mismatched constraints and unexpected foreign keys. It is read-only and only checks the current schema. It does not validate row-level referential integrity beyond PostgreSQL's `convalidated` flag, repair drift, or create constraints. The API also does not yet generate foreign-key-aware CRUD joins; do not treat a metadata release as an installed physical foreign key.

## Current relation execution boundary

Foreign-key DDL remains disabled. Before execution is introduced, the platform must bind relation definitions into release snapshots and approvals, classify additions/removals/changes as reviewed migration risks, inspect PostgreSQL `pg_constraint` for missing/mismatched/unexpected constraints, validate existing data, and test locking/rollback behavior against PostgreSQL. Cyclic relationships and target-table provisioning order also require explicit handling.
