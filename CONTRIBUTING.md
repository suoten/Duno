# Contributing

## Development baseline

- Java 17 and Maven 3.9+
- UTF-8 source files
- Keep domain logic inside its owning module.
- Prefer explicit, testable services over hidden framework magic.
- Never commit secrets or production data.

## Before a pull request

Run:

```bash
mvn -B clean verify
```

Include tests for behavior changes and security-sensitive paths. Document configuration changes and migration impact.

## Commit style

Use concise conventional prefixes, for example:

- `feat(auth): add TOTP enrollment`
- `fix(audit): reject broken chain links`
- `docs: clarify bootstrap procedure`
