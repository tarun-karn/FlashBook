# FlashBook

FlashBook is a seat booking backend in development. It tackles a concrete concurrency problem. Two customers try to reserve **A1 + A2** and **A2 + A3** at the same time. One group should get both seats. The other should leave no partial reservation behind.

**Current status** — The PostgreSQL schema and database checks are runnable. The Spring Boot service, payment simulator and HTTP load tests are planned. The OpenAPI file describes the intended interface.

## Try the database experiment

Use a fresh, disposable PostgreSQL database with permission to install `btree_gist`. From the repository root, run the following commands with a configured PostgreSQL client.

```sh
createdb flashbook_test
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/V1__flashbook.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/checks.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/race_fixture.sql
```

The checks roll back their sample rows. The last command commits a one-time fixture for the [two-session race](DATABASE_DESIGN.md#5-repeat-the-checks). Open two SQL sessions connected to `flashbook_test` and follow the Session A and Session B steps there.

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

- Connect Java and Spring Boot to PostgreSQL with Spring Data JPA and Flyway.
- Implement authenticated checkout with Spring Security, JWT and a simulated payment gateway.
- Compare optimistic and pessimistic locking under the same workload. Report conflicts, unexpected errors, throughput and p95 latency alongside the final seat counts.
