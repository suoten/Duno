# Local development

## Requirements

- JDK 17+
- Maven 3.9+
- Docker Engine with Compose plugin

## Start the database

Copy `.env.example` to `.env`, then replace the local development password.

```bash
docker compose up -d postgres
```

## Run the application

```bash
mvn -pl duno-server -am spring-boot:run
```

The application applies versioned SQL migrations from `duno-server/src/main/resources/db/migration` at startup.

- Health: `GET /actuator/health`
- System info: `GET /api/v1/system/info`
- Correlation header: `X-Trace-Id`

The server always generates a new random `X-Trace-Id` for each request. Client-supplied values are not trusted or echoed as canonical log identifiers.

## Important

The Compose credentials are for isolated local development only. Do not expose this database or reuse these credentials in staging or production. Production secrets must be provided by a managed secret mechanism.
