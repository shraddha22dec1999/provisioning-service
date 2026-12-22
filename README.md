# provisioning-service

Gives and removes access through connectors, runs the expiry job and publishes approved OPA changes. Part of the self service portal. Runs on port 8083.

The UI never calls this service directly: every call comes through the BFF
(`self-service-portal`). It grants access when the request service publishes `portal.provisioning.requested` (Kafka), and
reports each grant, retry and revocation on `portal.provisioning.completed`. A repeated request for
the same requestId re-publishes the existing outcome instead of granting twice. Audit entries and
notifications go out as Kafka events. Needs Kafka: `KAFKA_BOOTSTRAP_SERVERS` (default `localhost:9092`).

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

## Directory groups (development simulator)

The Identity & Access catalogue supports approved group creation, owner changes, and member
additions/removals. New and existing employees use the same member request; group-required KTs are
checked before provisioning, and incomplete or unrecorded KTs block the grant. Temporary group
membership is removed by the existing expiry job.

The Directory groups page provides super-admin-only lookups by group name or username and lets an
admin record KT completion with an evidence reference. It can also register existing groups and
members in the local inventory. These operations only update this service's PostgreSQL database:
they do not connect to Active Directory, Intune, the workbook, or PeopleHub. The current directory
data is therefore a development simulation, not an authoritative inventory or production connector.
