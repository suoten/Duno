# Security Policy

## Scope

Duno is under active development. The initial bootstrap release does not yet implement the complete authentication, authorization, cryptography, audit, or compliance controls described in the product plan. Do not deploy it as a production security boundary.

## Reporting a vulnerability

Please do not disclose exploitable vulnerabilities in public issues. Contact the repository maintainers privately through GitHub Security Advisories, including:

- affected version and component;
- impact and reproducible steps;
- proof-of-concept details that do not expose real user data.

We will acknowledge reports as soon as practical and coordinate remediation and disclosure.

## Secure development rules

- Never commit credentials, private keys, production data, or real secrets.
- Do not add default or shared production passwords.
- Enforce authorization on the server; UI visibility is not an authorization control.
- Add regression tests for security fixes.
