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

The repository now contains a two-stage MFA login flow and a self-service enrollment/activation flow. This is a tested development implementation, not a production certification.

### Enrollment and activation

- `GET /api/v1/security/mfa/status` reports whether the authenticated account is enabled, confirmed, or has a pending enrollment.
- `POST /api/v1/security/mfa/enrollment` creates a pending TOTP seed. The seed is encrypted with AES-256-GCM and expires after 10 minutes.
- `POST /api/v1/security/mfa/enrollment/confirm` proves possession of the pending seed and moves it to the confirmed-secret column. Confirmation alone deliberately does **not** enable MFA.
- `POST /api/v1/security/mfa/activate` requires a fresh TOTP proof, atomically enables MFA, consumes that time step, issues ten one-time recovery codes, and invalidates the current authenticated session. The next login must complete MFA.
- Recovery codes are returned only once at activation. The database stores SHA-256 digests; each code is consumed atomically once. Self-service recovery-code rotation is available after a fresh TOTP or unused recovery-code proof. Lost-authenticator reset is available after a fresh TOTP or unused recovery-code proof; administrator-assisted recovery and production recovery operations still require review.

### Login and session boundary

- `POST /api/v1/security/mfa/login/challenge` verifies the password for MFA-enabled accounts and creates a five-minute restricted challenge session with only `MFA_CHALLENGE` authority.
- `POST /api/v1/security/mfa/login/complete` accepts a TOTP or recovery code. A successful transaction consumes the challenge ID exactly once, reloads current roles, rotates the session ID, and grants `MFA_COMPLETE`.
- Challenge IDs are persisted in PostgreSQL and locked during completion. The account row is also locked, so a challenge cannot be completed twice by concurrent requests handled on different application instances.
- Every non-public application route requires `MFA_COMPLETE`. The two login challenge POST endpoints are public, but CSRF protection remains enabled.
- Password-stage failures and second-factor failures use database-backed five-attempt / 15-minute limits. TOTP time steps cannot be replayed.

### Key management and remaining limitations

- MFA encryption requires an externally managed `DUNO_MFA_ENCRYPTION_KEY` containing Base64-encoded 32-byte key material. No default key is provided. Use a managed secret store and rotate keys through a reviewed migration procedure.
- Accounts with `mfa_enabled = true` are intentionally blocked from password-only authentication. Do not set this flag manually; use the activation endpoint.
- The browser UI currently displays the TOTP secret and provisioning URI for manual authenticator setup; QR rendering is not included.
- Recovery-code rotation, lost-device recovery, full browser end-to-end tests, operational key rotation, backup/restore exercises, and production deployment review remain outstanding.

## Secure development rules

- Never commit credentials, private keys, production data, or real secrets.
- Do not add default or shared production passwords.
- Enforce authorization on the server; UI visibility is not an authorization control.
- Add regression tests for security fixes.
