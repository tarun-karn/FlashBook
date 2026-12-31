# FlashBook

FlashBook is a seat booking backend in development. It tackles a concrete concurrency problem. Two customers try to reserve **A1 + A2** and **A2 + A3** at the same time. One group should get both seats. The other should leave no partial reservation behind.

**Current status** — The local demo supports JWT login, role-based access, event management, concurrent seat holds, simulated payments, cancellation and refunds. The simulator accepts no card details and moves no real money.

## Run the container demo

Use Docker Compose with Linux containers and JDK 21 or 25. For a new checkout, copy `.env.example` to `.env`. Set a unique `DB_PASSWORD` and two distinct demo passwords of 12–72 ASCII letters and digits each. Keep existing database credentials if a volume already exists. Run these commands from the repository root in PowerShell.

```powershell
.\mvnw.cmd -B -ntp package
docker compose --profile app up -d --build --wait --wait-timeout 120
docker compose --profile app ps
Invoke-RestMethod http://127.0.0.1:8081/actuator/health/readiness
```

The [Dockerfile](Dockerfile) packages the JAR from `target`. Repeat both build steps after source changes. The optional Compose profile starts the demo on loopback port 8081 and uses the same development database as the host workflow below. Use one demo instance at a time. Each instance signs JWTs with its own process-local key. Log in again after a restart.

Run `.\api\smoke.ps1 -Port 8081` in PowerShell 7 for a read-only walkthrough of login, access control and logging. The catalog, hold and payment scripts below accept `-Port 8081` for the container. Use `docker compose --profile app stop` to pause both services while preserving their data. See [operations and delivery](OPERATIONS.md) for the pipeline, logs and outage test.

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

The default profile exposes health only. Set distinct random values for `DEMO_ADMIN_PASSWORD` and `DEMO_CUSTOMER_PASSWORD` in the ignored `.env` file. Use 12–72 ASCII letters and digits for each demo password. Old static demo tokens no longer work. Keep this profile on loopback. The demo startup synchronizes password hashes for its two reserved accounts.

Start the app with the following command instead of the default launch command.

```bat
java -jar target\flashbook-0.0.1-SNAPSHOT.jar --spring.profiles.active=demo
```

The demo seeds two accounts, one Delhi venue, two halls and ten physical seats per hall. In a second PowerShell window, run [the catalog walkthrough](api/catalog-demo.ps1) from the project root.

```powershell
.\api\catalog-demo.ps1
```

The script reads local tokens without printing them. It creates a draft, assigns two Gold seats and one Silver seat, publishes the show and fetches the seat map as a customer. It reuses the upcoming demo show on subsequent runs. See the [API guide](api/README.md) for the route list.

### Reserve one seat and replay the same request

```powershell
.\api\hold-demo.ps1
```

Each run reserves one available seat, retries with the same key and checks that the booking ID and expiry match. The script reads the current booking afterwards. A new run uses a new key, so after three successful runs wait for the seats to expire. Holds last up to five minutes, capped at sales close.

### Log in, pay and refund

With the demo event published and at least one free seat, run the following in PowerShell. Each script signs in automatically and keeps the JWT in memory.

```powershell
.\api\payment-demo.ps1 -Cancel
```

The script reserves a seat, submits a payment twice with one key, checks that only one attempt exists, polls until confirmation, cancels and verifies the full refund. Omit `-Cancel` to retain the confirmed ticket. Read [the security and payment walkthrough](api/security-payments.md) for the transaction boundaries and failure scenarios.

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

### Reproduce the HTTP race

With the test database URL set in the same CMD window, run each strategy separately.

```bat
mvnw.cmd test -Dtest=BookingHttpTest -Dflashbook.booking.strategy=PESSIMISTIC
mvnw.cmd test -Dtest=BookingHttpTest -Dflashbook.booking.strategy=OPTIMISTIC
```

The [HTTP tests](src/test/java/com/flashbook/catalog/BookingHttpTest.java) create 100 distinct customer records and issue signed JWTs using the application issuer. A barrier releases 100 Java virtual threads targeting the same free seat with different keys. Each run checks the HTTP responses and the committed rows in PostgreSQL, then submits a simulated payment for the winner.

| Local run on PostgreSQL 17.12 | 201 held | 409 seat unavailable | Other responses | Active claims |
| --- | ---: | ---: | ---: | ---: |
| Pessimistic seat locking | 1 | 99 | 0 | 1 |
| Optimistic version check | 1 | 99 | 0 | 1 |

### Compare performance

The [paired benchmark](benchmarks/README.md) compares 100 customers targeting 1, 10 or 100 seats. Two local runs produced 3,552 verified holds and 6,048 expected conflicts across 9,600 measured requests. No duplicate active claims or unexpected errors were observed.

Optimistic locking completed all 16 single-seat bursts sooner than pessimistic locking. The winner's median latency changed direction between runs. The report separates successful holds from total responses and includes p95, p99, per-wave CSV files, query plans and reproduction steps.

**Read the implementation** — [BookingService](src/main/java/com/flashbook/booking/BookingService.java) owns the transaction. [SeatClaims](src/main/java/com/flashbook/booking/SeatClaims.java) orders seats and acquires each inventory row. [RequestReceipts](src/main/java/com/flashbook/shared/RequestReceipts.java) saves the original successful response in the same transaction. [HoldExpiry](src/main/java/com/flashbook/booking/HoldExpiry.java) periodically closes stale groups. A competing request can also reclaim an expired group immediately.

Pessimistic mode selects inventory rows with `FOR UPDATE`. Optimistic mode reads their versions first and requires one successful conditional update per seat. Both modes share locks on customer, event, venue and physical seat eligibility, and both rely on PostgreSQL's partial unique index as the final guard. A failed group rolls back seat versions, claims, header and retry key together. Database locks end at commit. The five-minute reservation lives in the stored rows.

## Try the database experiment

Use a fresh, disposable PostgreSQL database with permission to install `btree_gist`. From the repository root, run the following commands with a configured PostgreSQL client.

```sh
createdb flashbook_lab
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/V1__flashbook.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/checks.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_lab -f db/race_fixture.sql
```

The checks roll back their sample rows. The last command commits a one-time fixture for the [two-session race](DATABASE_DESIGN.md#5-repeat-the-checks). Open two SQL sessions connected to `flashbook_lab` and follow the Session A and Session B steps there.

In the two-connection test, the second transaction waited for A2. Once the first committed, PostgreSQL rejected the conflicting claim with SQLSTATE `23505`. Rolling back the second transaction freed A3. Only A1 and A2 remained claimed.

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
| [Operations](OPERATIONS.md) | Docker, request tracing, probes and GitHub Actions delivery |
| [REST API](api/README.md) | Access rules, response codes and retry behavior |
| [OpenAPI contract](api/openapi.json) · [HTTP examples](api/checkout.http) | Request and response models for the planned service |

## Next experiment

Measure sustained traffic with overlapping multi-seat requests and capture database lock waits separately from connection pool wait time.
