# FlashBook

[![Build and delivery](https://github.com/tarun-karn/FlashBook/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/tarun-karn/FlashBook/actions/workflows/ci.yml) &nbsp; **Java 21 · Spring Boot · PostgreSQL 17 · Docker**

FlashBook is a REST backend for reserved-seat ticket sales. If two customers request **A1 + A2** and **A2 + A3** at the same time, only one group can win. The other customer gets a conflict, and the uncontested seat stays free.

**9,600 measured requests · 3,552 holds · 6,048 expected conflicts · 0 duplicate active claims observed** in two local benchmark runs with 100 concurrent clients.

[Architecture](#architecture) · [Benchmark results](#benchmark-results) · [Run the demo](#run-the-container-demo) · [API examples](#api-examples) · [OpenAPI](api/openapi.json)

## Architecture

![A single Spring Boot app routes authenticated requests to catalog, booking and payment modules. PostgreSQL stores inventory, receipts and billing work. A worker processes charges and refunds through a local simulator.](docs/architecture.svg)

FlashBook runs as one Spring Boot application. Spring Data JPA manages the event lifecycle. The booking path uses explicit SQL through Spring JDBC so the lock order, version checks and rollback boundaries are visible in code.

| Failure case | How FlashBook handles it |
| --- | --- |
| Two groups want the same seat | [SeatClaims](src/main/java/com/flashbook/booking/SeatClaims.java) processes seats in ID order. A [partial unique index](db/V1__flashbook.sql) allows one unreleased claim per event and seat. A conflict rolls back the whole group. |
| A successful response gets lost | [RequestReceipts](src/main/java/com/flashbook/shared/RequestReceipts.java) commits the response with the business changes. A retry with the same customer, operation, key and input returns that receipt. |
| A hold expires before cleanup runs | [BookingService](src/main/java/com/flashbook/booking/BookingService.java) caps holds at five minutes or the sales deadline. A competing request can reclaim an expired group immediately. Database locks end at commit. |
| An event is cancelled as a payment commits | [CatalogService](src/main/java/com/flashbook/catalog/CatalogService.java) closes bookings, then reads payments in a second statement within the same transaction. This catches a settlement that committed while cancellation was waiting. [Regression test](src/test/java/com/flashbook/catalog/BookingHttpTest.java) |

### What happens if a charge succeeds after expiry?

```mermaid
sequenceDiagram
    participant A as Customer A
    participant API as Booking API
    participant DB as PostgreSQL
    participant W as Billing worker
    participant B as Customer B
    A->>API: Pay for a live hold on A2
    API->>DB: Commit pending payment
    API-->>A: 202 Accepted
    Note over DB,W: Charge result is still unknown when A's hold expires
    B->>API: Request A2
    API->>DB: Close expired hold and reserve A2 for B
    API-->>B: 201 Held
    W->>W: Recover successful charge from simulator
    W->>DB: Record success and queue one refund for A
    Note over DB,B: B keeps the seat
```

The [billing worker](src/main/java/com/flashbook/billing/BillingWorker.java) leases pending work with `SKIP LOCKED`. The simulator records its outcome separately, so a retried attempt can recover a lost reply. The demo accepts no card details and moves no money.

## Benchmark results

Two local runs exercised the real `POST /api/v1/bookings` endpoint with signed JWTs, PostgreSQL 17.12 and a ten-connection pool. Each strategy ran eight measured rounds per workload in each run. Each round started with free inventory and 100 distinct customers.

![In 16 rounds for one seat, optimistic locking finished each burst sooner. With 100 different seats, pessimistic and optimistic rates were 182.7 and 199.0 holds per second in run one, then 211.3 and 230.3 in run two.](benchmarks/results.svg)

| Seats targeted by 100 customers | Holds / conflicts per round | Pessimistic p95, runs 1 / 2 | Optimistic p95, runs 1 / 2 |
| --- | ---: | ---: | ---: |
| 1 shared seat | 1 / 99 | 1,041 / 769 ms | 783 / 640 ms |
| 10 seats, 10 customers each | 10 / 90 | 535 / 325 ms | 582 / 309 ms |
| 100 distinct seats | 100 / 0 | 621 / 473 ms | 502 / 424 ms |

**Why keep pessimistic locking as the default?** Optimistic locking finished all 16 single-seat bursts sooner, but 99 of each 100 replies were rejections. The winning customer's median latency favored a different strategy in each run. The p95 columns include all responses. Sustained traffic and overlapping multi-seat groups still need performance testing before changing the default.

[Method and limitations](benchmarks/README.md) · [Run 1 CSV](benchmarks/run-1.csv) · [Run 2 CSV](benchmarks/run-2.csv) · [Graph generator](benchmarks/render.mjs)

## Run the container demo

Use JDK 21 or 25, Docker Compose with Linux containers and PowerShell 7 for the walkthrough. From a fresh checkout, copy [`.env.example`](.env.example) to `.env`. Set `DB_PASSWORD`, `DEMO_ADMIN_PASSWORD` and `DEMO_CUSTOMER_PASSWORD` to three different random alphanumeric strings of 12–72 characters. Keep the original database password if you already have a volume.

```powershell
.\mvnw.cmd -B -ntp package
docker compose --profile app up -d --build --wait --wait-timeout 120
.\api\smoke.ps1 -Port 8081
.\api\catalog-demo.ps1 -Port 8081
.\api\payment-demo.ps1 -Port 8081 -Cancel
```

The scripts check authentication and health, publish a show, reserve a seat, retry a payment with the same key and verify a full refund. Expect **HELD → CONFIRMED → CANCELLED** and a single **SUCCEEDED** refund. To replay just a seat hold, run `.\api\hold-demo.ps1 -Port 8081`.

The demo binds to [localhost:8081](http://127.0.0.1:8081/actuator/health/readiness). Restarting the app invalidates its demo JWTs. Run `docker compose --profile app stop` to pause both containers and preserve the database. [Host setup and integration tests](DEVELOPMENT.md)

## API examples

The [HTTP walkthrough](api/checkout.http) covers all nine steps from login to refund. Store the password and token in a private client environment. These examples show abbreviated responses from a local demo. IDs vary by database.

<details>
<summary>Sign in and find available seats</summary>

```http
POST /api/v1/auth/login HTTP/1.1
Host: 127.0.0.1:8081
Content-Type: application/json

{"email":"customer@flashbook.invalid","password":"{{customerPassword}}"}
```

Save the returned `accessToken` as `token`. With the bearer header below, call `GET /api/v1/events` and choose an event with `salesOpen: true`. Use `GET /api/v1/events/{id}/seats?availableOnly=true` to select two seat IDs.

</details>

**1. Hold two seats atomically**

```http
POST /api/v1/bookings HTTP/1.1
Host: 127.0.0.1:8081
Authorization: Bearer {{token}}
Idempotency-Key: hold-7f38
Content-Type: application/json

{"eventId":1,"seatIds":[2,3]}
```

A successful request returns `201 Created`. FlashBook calculates the price from the event inventory. Amounts are in INR paise.

```json
{"bookingId":3,"eventId":1,"status":"HELD","totalPaise":80000}
```

If either seat is taken, the API returns `409 SEAT_UNAVAILABLE` and leaves no partial reservation. Retrying the original request with its key replays the original receipt. Changing the seat set with a committed key returns `409 KEY_REUSED`.

**2. Request payment and read the final state**

```http
POST /api/v1/bookings/3/payments HTTP/1.1
Host: 127.0.0.1:8081
Authorization: Bearer {{token}}
Idempotency-Key: pay-847b
```

`202 Accepted` means the payment is queued. Keep the same payment key for a retry. Read the booking to check settlement.

```http
GET /api/v1/bookings/3 HTTP/1.1
Host: 127.0.0.1:8081
Authorization: Bearer {{token}}
```

```json
{
  "bookingId": 3,
  "status": "CONFIRMED",
  "payments": [{"paymentId": 2, "status": "SUCCEEDED", "amountPaise": 80000}]
}
```

Only a confirmed booking is a ticket. Before the event starts, the owner can send `POST /api/v1/bookings/3/cancellations` with a fresh idempotency key and an empty body. Seats are released immediately while the refund settles asynchronously.

## Verification and delivery

[GitHub Actions](.github/workflows/ci.yml) runs PostgreSQL integration tests, repeats the booking suite with optimistic locking, builds the Docker image and checks health, authentication and trace IDs. Successful pushes to `main` publish that tested image to GitHub Container Registry with the commit SHA. The repository provides a local demo and a container image. There is no hosted production API.

[Requirements](REQUIREMENTS.md) · [Database design and ER diagram](DATABASE_DESIGN.md) · [System design](SYSTEM_DESIGN.md) · [All 23 API operations](api/README.md) · [Payment recovery](api/security-payments.md) · [Operations](OPERATIONS.md)
