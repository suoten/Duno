# Data model drafts

## Scope in this release

The developer workspace stores data-model metadata only. It supports model draft creation, listing, detail retrieval, draft updates, and archival. It does not create physical business tables, execute user-authored SQL, generate CRUD endpoints, or generate application source code. A read-only SQL preview is available for saved drafts; it never executes the generated statement.

## API

All endpoints require an authenticated session and check a database-backed permission on every request.

| Method | Endpoint | Permission | Purpose |
| --- | --- | --- | --- |
| GET | /api/v1/developer/models | developer.model.read | List model drafts |
| GET | /api/v1/developer/models/{id} | developer.model.read | Read model and fields |
| GET | /api/v1/developer/models/{id}/preview | developer.model.read | Generate a read-only PostgreSQL CREATE TABLE preview |
| POST | /api/v1/developer/models | developer.model.manage | Create a draft |
| PUT | /api/v1/developer/models/{id} | developer.model.manage | Replace draft metadata and fields |
| DELETE | /api/v1/developer/models/{id} | developer.model.manage | Archive a draft (not physical deletion) |

The initial sys_admin role receives read and manage permissions through Flyway migration V18. Runtime authorization still checks the active user, active role, and current permission grants.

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

## Safety boundary

The catalog stores identifiers and metadata as bound SQL parameters. It never concatenates model or field identifiers into SQL and never executes user-supplied SQL. Physical schema migration, generated CRUD, data-scope enforcement and source generation require separate implementation and security review before being advertised as available.
