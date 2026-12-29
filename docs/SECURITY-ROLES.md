# Identity and separation of duties

## Initial privileged roles

| Code | Role | Responsibility boundary |
| --- | --- | --- |
| `sys_admin` | 系统管理员 | Users, departments, positions, runtime settings, key rotation and backup/recovery |
| `sec_admin` | 安全保密管理员 | Roles, API/menu permissions, data policies and masking rules |
| `audit_admin` | 安全审计员 | Audit search/export, chain verification and self-inspection reports |

## Enforcement layers

1. `SeparationOfDutiesPolicy` rejects incompatible privileged-role combinations in application logic.
2. PostgreSQL migration V3 enforces at most one privileged SOD role per user, including concurrent writes. Ordinary roles can coexist with one privileged role.
3. Migration V4 introduces the permission catalog, role-permission grants, positions and user-position assignments.
4. Authorization must be enforced by backend services and data access layers. Frontend button visibility is not an authorization control.
5. Rejected privileged-role assignment attempts are recorded as `PERM_SOD_VIOLATION` in an independent transaction.

## Permission baseline

V4 seeds a least-privilege mapping:
- `sys_admin`: user, department and position read/manage permissions.
- `sec_admin`: role read/manage and permission management.
- `audit_admin`: audit read/export and chain verification.

These records establish the permission model; they do not mean that all management APIs are implemented or production-ready. Runtime authorization must check the authenticated active user, role status and current permission grants on the server for every protected operation. Do not expose management endpoints until those checks are implemented and tested.

## Organization model

A user may belong to a department and may hold multiple positions. Positions belong to one department. The database currently prevents duplicate user-position assignments; cross-department business rules and management APIs remain to be implemented.
