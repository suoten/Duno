# Audit operations

Duno provides read-only audit event search, permission-separated CSV export, and audit-chain integrity verification.

## Search

GET /api/v1/audit/events accepts optional filters:

- eventType: exact event type, up to 80 characters.
- actorUsername: exact, case-insensitive actor username, up to 64 characters.
- subjectUsername: exact, case-insensitive subject username, up to 64 characters.
- from and to: inclusive ISO-8601 instants.
- page and size: zero-based pagination; size is limited to 100.

Search requires audit.event.read.

## CSV export

GET /api/v1/audit/events/export accepts the same filters and requires the separate audit.event.export permission. It exports at most 10,000 matching events in descending event-time order. Larger result sets are rejected; narrow the time range or filters and retry.

The UTF-8 CSV includes a BOM for spreadsheet compatibility. Every cell is quoted and embedded quotes are doubled. Text cells beginning with spreadsheet formula characters (=, +, -, or @, including after leading whitespace) are prefixed with an apostrophe to reduce formula-injection risk. Treat exported audit files as sensitive records and store them only in approved locations.

The default audit_admin role receives both read and export permissions from the initial RBAC seed. Runtime export still checks the current active user, role and permission grant.

## Integrity verification

GET /api/v1/audit/chain/verify checks sequence positions, previous hashes and recalculated event hashes. It reports the first invalid position without allowing event mutation. Verification requires the separate audit.chain.verify permission.

Audit search, export and verification are read-only operations. They do not modify or delete source audit events.
