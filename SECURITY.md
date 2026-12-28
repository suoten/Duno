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

These settings are defense-in-depth, not a claim that the full authentication or compliance plan is complete. MFA is not yet implemented; do not treat this project as a complete production security boundary.

## Secure development rules

- Never commit credentials, private keys, production data, or real secrets.
- Do not add default or shared production passwords.
- Enforce authorization on the server; UI visibility is not an authorization control.
- Add regression tests for security fixes.
