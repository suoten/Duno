# Identity and separation of duties

## Initial privileged roles

| Code | Role | Responsibility boundary |
| --- | --- | --- |
| `sys_admin` | 系统管理员 | Users, departments, runtime settings, key rotation and backup/recovery |
| `sec_admin` | 安全保密管理员 | Roles, API/menu permissions, data policies and masking rules |
| `audit_admin` | 安全审计员 | Audit search/export, chain verification and self-inspection reports |

## Enforcement layers

1. `SeparationOfDutiesPolicy` rejects incompatible role combinations in application logic.
2. The `duno_user_role` unique index currently prevents a principal from receiving multiple role assignments, including concurrent writes.
3. Authorization must be enforced by backend services. Frontend button visibility is not an authorization control.
4. Rejected assignment attempts must be recorded as `PERM_SOD_VIOLATION` when the identity service and security-event writer are integrated.

The unique index is intentionally strict for this bootstrap stage. It temporarily limits each account to one role assignment, including ordinary roles. It must be replaced with a privileged-role-specific constraint before general multi-role RBAC is enabled.
