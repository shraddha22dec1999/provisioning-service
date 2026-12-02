# provisioning-service

Gives and removes access through connectors, runs the expiry job and publishes approved OPA changes. Part of the self service portal. Runs on port 8083.

The UI never calls this service directly: every call comes through the BFF
(`self-service-portal`). The request service calls `POST /internal/provisioning/jobs` through the BFF. It writes audit entries and notifications through the BFF.

## Build and run

Needs Java 21 and Maven, and the shared library installed first:

```
(cd ../portal-common && mvn install)
mvn spring-boot:run
```

Docker image (needs `../portal-common` as a build context):

```
docker build --build-context portal-common=../portal-common -t ssp-provisioning-service .
```

To run the whole portal locally, use `docker compose up --build -d` in `../self-service-portal`.

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `OPA_URL` | `http://localhost:8181` | Open Policy Agent |
| `BFF_URL` | `http://localhost:8080` | The BFF. All calls to other portal services go here |
| `INTERNAL_TOKEN` | `local-dev-internal-token` | Shared secret the BFF requires on `/internal` calls. Set a strong value outside local development |
