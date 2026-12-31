# FlashBook

FlashBook is a seat booking backend in development. It tackles a concrete concurrency problem. Two customers try to reserve **A1 + A2** and **A2 + A3** at the same time. One group should get both seats. The other should leave no partial reservation behind.

**Current status** — The local demo supports event scheduling, inventory, publication, cancellation and seat availability. PostgreSQL arbitrates simultaneous attempts to publish overlapping shows. Customer checkout, payment processing and JWT authentication are still to come.

## Run locally

Use JDK 21 or 25 and Docker Compose with Linux containers. The Maven Wrapper downloads Maven and project dependencies on first use. Run the following from the project root in Windows CMD. On macOS or Linux use `./mvnw` instead of `mvnw.cmd`.

1. For a new checkout, copy `.env.example` to `.env` and set a unique local `DB_PASSWORD` using letters and digits. If you already have a configured volume, keep its original credentials. Never commit `.env`.
2. Start PostgreSQL and build the application.

```bat
docker compose up -d --wait
mvnw.cmd clean package
java -jar target\flashbook-0.0.1-SNAPSHOT.jar
```

3. Visit [the health endpoint](http://127.0.0.1:8080/actuator/health). Expect HTTP 200 with `"status":"UP"`. Stop the server with Ctrl+C before rebuilding the JAR. Use `docker compose stop` to pause PostgreSQL while keeping its data.

## Run the event demo

The default profile leaves the catalog controllers disabled. For local exploration, set two distinct private random values for `DEMO_ADMIN_TOKEN` and `DEMO_CUSTOMER_TOKEN` in the ignored `.env` file. Keep this profile on loopback. These temporary bearer tokens are for development only.

Start the app with the following command instead of the default launch command.

```bat
java -jar target\flashbook-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo
```

The demo seeds two accounts, one Delhi venue, two halls and ten physical seats per hall. In a second PowerShell window, run [the catalog walkthrough](api/catalog-demo.ps1) from the project root.

```powershell
.\api\catalog-demo.ps1
```

The script reads local tokens without printing them. It creates a draft, assigns two Gold seats and one Silver seat, publishes the show and fetches the seat map as a customer. It reuses the upcoming demo show on subsequent runs. See the [API guide](api/README.md) for the route list.

The local application connects to `127.0.0.1:5433/flashbook`. The container listens on port 5432. The application JVM uses UTC before opening JDBC connections so the database session is independent of the host's local timezone. Keep the venue timezone for presentation.

Maven copies only versioned SQL files from `db/` to the JAR's `db/migration` directory. Flyway records successful migrations in `flyway_schema_history`. For a new schema change add a new versioned file such as `db/V2__add_example.sql` and leave V1 intact. Hibernate is set to validate mappings as entities are added.

## Run integration tests

The default build checks migration packaging. To run the PostgreSQL and HTTP startup checks, create a separate empty database once in the local container and pass its URL in your test shell. The commands below assume the default DB user and port.

```bat
docker compose exec -T postgres createdb -U flashbook flashbook_test
set "FLASHBOOK_TEST_DB_URL=jdbc:postgresql://127.0.0.1:5433/flashbook_test"
mvnw.cmd test
```

The integration tests start the real application on a random port and check the migration record, seat and schedule indexes, UTC session and HTTP health. The separate SQL exercise below uses a different database to avoid mixing manual scripts with Flyway.

## Try the database experiment

Use a fresh, disposable PostgreSQL database with permission to install `btree_gist`. From the repository root, run the following commands with a configured PostgreSQL client.

```sh
createdb flashbook_lab
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/V1__flashbook.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/checks.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/race_fixture.sql
```

The checks roll back their sample rows. The last command commits a one-time fixture for the [two-session race](DATABASE_DESIGN.md#5-repeat-the-checks). Open two SQL sessions connected to `flashbook_lab` and follow the Session A and Session B steps there.

In the two-connection test, the second transaction waited for A2. Once the first committed, PostgreSQL rejected the conflicting claim with SQLSTATE `23505`. Rolling back the second transaction freed A3. Only A1 and A2 remained claimed. This verifies database behavior for that scenario. Measuring performance under API load is a separate milestone.

## How a reservation works

1. A physical seat can appear in multiple shows. The pair of event ID and seat ID identifies one inventory entry.
2. A booking groups the selected seats in a single transaction. A partial unique index allows only one unreleased claim per event seat.
3. Closing a booking releases its claims while preserving the original ticket prices and booking history.
4. The API design uses idempotency keys for retries. A payment request returns `202 Accepted` while the charge is pending. Only a confirmed booking represents a ticket.

## Project guide

| Resource | What to look for |
| --- | --- |
| [Requirements](REQUIREMENTS.md) | Customer journeys, business rules and 12 acceptance scenarios |
| [Database design](DATABASE_DESIGN.md) | ER diagram, constraints, expiry and the concurrency experiment |
| [System design](SYSTEM_DESIGN.md) | Transaction boundaries, payment recovery and locking strategies |
| [REST API](api/README.md) | Access rules, response codes and retry behavior |
| [OpenAPI contract](api/openapi.json) · [HTTP examples](api/checkout.http) | Request and response models for the planned service |

## Next milestones

- Implement atomic seat holds, expiry and idempotent retries.
- Implement authenticated checkout with Spring Security, JWT and a simulated payment gateway.
- Compare optimistic and pessimistic locking under the same workload. Report conflicts, unexpected errors, throughput and p95 latency alongside the final seat counts.
