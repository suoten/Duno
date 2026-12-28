# Security Policy

## Scope

Duno is under active development. The initial bootstrap release does not yet implement the complete authentication, authorization, cryptography, audit, or compliance controls described in the product plan. Do not deploy it as a production security boundary.

## Reporting a vulnerability

Please do not disclose exploitable vulnerabilities in public issues. Contact the repository maintainers privately through GitHub Security Advisories, including:

- affected version and component;
- impact and reproducible steps;
- proof-of-concept details that do not expose real user data.

We will acknowledge reports as soon as practical and coordinate remediation and disclosure.

## Session security

The default development profile uses a 30-minute idle session timeout, cookie-only session tracking, HttpOnly cookies, and SameSite=Lax. The production profile tightens the idle timeout to 15 minutes and marks the session cookie Secure; production deployments must terminate TLS and use the production profile. Spring Security rotates the session ID after authentication to mitigate session fixation.

These settings are defense-in-depth, not a claim that the full authentication or compliance plan is complete.

## Multi-factor authentication status

MFA is partially implemented and is not ready for production use:

- TOTP generation and verification primitives are implemented.
- Pending enrollment endpoints store the encrypted seed separately from the active MFA credential. Pending enrollment expires after 10 minutes; confirmation verifies possession and atomically promotes the seed to the confirmed-secret column.
- Confirmed enrollment deliberately does **not** set `mfa_enabled`; a complete login challenge, recovery flow integration, attempt throttling, and session lifecycle controls are still required.
- Enrollment start and confirmation are attributed to the authenticated account in the append-only security audit log.
- Enrollment confirmation uses a database-backed per-account failure window: five invalid codes trigger a 15-minute lockout; a successful confirmation resets the counter.
- Invalid enrollment confirmation attempts are individually written to the append-only, hash-chained security audit log with the account as actor and subject; the failure counter and audit event commit together in an independent transaction.
- Accounts with `mfa_enabled = true` remain blocked by the current password-login user-details service. Do not manually enable this flag; doing so will prevent normal password login until the MFA challenge flow is deployed.
- Recovery-code generation and one-time consumption primitives exist, but are not yet exposed as a complete user recovery workflow.
- MFA encryption requires an externally managed `DUNO_MFA_ENCRYPTION_KEY` containing Base64-encoded 32-byte key material. No default key is provided.

Do not treat enrollment confirmation as activation or as evidence that the account is protected by an end-to-end MFA login flow.

## Secure development rules

- Never commit credentials, private keys, production data, or real secrets.
- Do not add default or shared production passwords.
- Enforce authorization on the server; UI visibility is not an authorization control.
- Add regression tests for security fixes.
