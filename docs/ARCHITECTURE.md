# Architecture

## Direction

Duno uses a modular monolith. Domain modules are independently organized Maven artifacts in one deployable application. Network boundaries and microservices are intentionally deferred until there is a measured need.

## Current bootstrap modules

- `duno-core`: transport-neutral common API primitives.
- `duno-server`: Spring Boot composition root, HTTP API and operational endpoints.

## Planned domain boundaries

- `duno-crypto`: SM2/SM3/SM4 adapters and hardware-cryptography SPI.
- `duno-auth`: authentication, sessions and TOTP.
- `duno-identity`: users, departments, roles and separation of duties.
- `duno-datascope`: declarative three-state data access policy.
- `duno-audit`: append-oriented event records and tamper-evident chain.
- `duno-report`: self-inspection and evidence reports.
- `duno-verify-cli`: independent audit-chain verification.

## Dependency rules

1. Domain modules may depend on `duno-core`.
2. `duno-core` must not depend on Spring or a persistence implementation.
3. The server composes modules; domain modules must not depend on the server.
4. Security decisions are enforced in backend services and data access layers, never solely in the frontend.

## Quality gates

Every release should pass compilation, unit tests, dependency/security checks, migration checks and documented acceptance tests. A check is only reported as passed when it has actually run.
