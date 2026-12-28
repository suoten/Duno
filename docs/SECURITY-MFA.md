# MFA security flow

This document describes the current Duno development implementation. It is not a production certification or a substitute for a deployment security review.

## User enrollment

1. A fully authenticated user opens **安全策略 → 多因素认证**.
2. `GET /api/v1/security/mfa/status` reports the current state.
3. `POST /api/v1/security/mfa/enrollment` generates a TOTP seed and provisioning URI. The pending encrypted seed expires after 10 minutes.
4. The user adds the secret to an authenticator app and submits a current six-digit code to `POST /api/v1/security/mfa/enrollment/confirm`.
5. Confirmation stores the encrypted active seed and the accepted TOTP step, but does not yet enable MFA.
6. The user submits a fresh code to `POST /api/v1/security/mfa/activate`. The service atomically enables MFA, records the accepted time step, creates ten recovery codes, and audits activation.
7. The controller invalidates the current session. The browser shows the recovery codes once and asks the user to save them before returning to login.

The UI displays the secret and `otpauth://` provisioning URI for manual entry. QR-code rendering is not currently included. If the user loses the authenticator after confirmation but before activation, calling `POST /api/v1/security/mfa/enrollment` again replaces the confirmed-but-inactive secret and starts a fresh 10-minute enrollment.

## Lost-authenticator reset

If an MFA-enabled user has lost the authenticator but still has a current TOTP or one unused recovery code, they can use `POST /api/v1/security/mfa/recovery/reset-authenticator` from **安全策略 → 多因素认证**. The service verifies the factor, disables and clears the old authenticator, revokes every remaining old recovery code, records `MFA_AUTHENTICATOR_RESET`, and creates a new pending enrollment. The user must add the new secret, confirm it, and activate MFA again. The current authenticated session remains available to finish setup. If the user abandons setup, password-only login is possible until MFA is re-enabled; the reset action therefore requires a fresh factor proof and is audited.

## Recovery-code rotation

An MFA-authenticated user can rotate recovery codes from **安全策略 → 多因素认证** using `POST /api/v1/security/mfa/recovery-codes/rotate`. The request must include either a fresh six-digit TOTP code or an unused 32-character recovery code. The service consumes that factor, revokes all remaining unused recovery codes, issues a replacement set, and returns the new codes once. The rotation and factor consumption share one transaction; if rotation fails, the factor consumption rolls back. The user must confirm before rotating because old codes become invalid immediately.

## Login

1. A normal account uses the standard Spring Security form login.
2. An MFA-enabled account remains disabled in the password-only `UserDetailsService` path. The browser then posts username/password to `POST /api/v1/security/mfa/login/challenge`.
3. A valid password creates a new five-minute restricted session with only `MFA_CHALLENGE` authority. The old pre-authentication session is invalidated.
4. The user submits a TOTP or recovery code to `POST /api/v1/security/mfa/login/complete`.
5. A successful transaction locks the persisted challenge row and account row, verifies the factor, consumes the challenge once, reloads active roles, records the audit event, and commits.
6. Only after commit does the server rotate the session ID, remove challenge state, save the full security context, and grant `MFA_COMPLETE`.

The challenge ID is a server-generated UUID stored in both the server-side session principal and PostgreSQL. The database row lock plus `completed_at` condition prevents a single challenge from being completed twice across application instances.

## Rate limits and replay protection

- Password-stage MFA failures: five failures trigger a 15-minute lock.
- Second-factor failures: five reserved attempts trigger a 15-minute lock.
- Enrollment confirmation/activation attempts use a separate database-backed five-attempt / 15-minute window.
- TOTP verification atomically advances `mfa_last_used_step`; an already accepted time step cannot be reused.
- Recovery codes are 24 random bytes encoded as 32 URL-safe characters. Only SHA-256 digests are stored; a conditional database update makes each code single-use.

## Required configuration

Set `DUNO_MFA_ENCRYPTION_KEY` to Base64 encoding of exactly 32 cryptographically random bytes. Do not commit the key or use the same key across environments. Production key storage, rotation, and backup/restore procedures must be designed and tested before deployment.

## Outstanding work

- Administrator-assisted recovery and support procedures for users with no remaining factor.
- QR-code rendering and a polished first-time enrollment experience.
- Browser end-to-end tests for normal login, MFA login, enrollment, activation, lockout, recovery, and session expiry.
- Production key management, operational monitoring, backup/restore validation, and a full authorization/security review.
