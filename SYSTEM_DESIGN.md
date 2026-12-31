# FlashBook | Phase 3 system design

[Requirements](REQUIREMENTS.md) · [Database design](DATABASE_DESIGN.md) · [API map](api/README.md) · [OpenAPI](api/openapi.json) · [Checkout demo](api/checkout.http)

FlashBook uses a single Spring Boot process and a PostgreSQL database. The following sections describe module responsibilities, transaction boundaries and payment recovery.

## 1. Components and ownership

```mermaid
flowchart LR
    Client[Customer or admin client] --> HTTP
    subgraph App[Spring Boot]
        HTTP[Security filter and REST controllers] --> Account[Accounts]
        HTTP --> Catalog[Catalog and scheduling]
        HTTP --> Checkout[Booking and inventory]
        HTTP --> Pay[Payment submission]
        Jobs[Scheduled recovery worker] --> Pay
        Jobs --> Checkout
        Pay --> Adapter[Simulator adapter]
        Pay --> Checkout
    end
    Account --> DB[(PostgreSQL)]
    Catalog --> DB
    Checkout --> DB
    Pay --> DB
    Adapter --> Ledger[(Simulator ledger)]
```

Both cylinders live in the same PostgreSQL instance for the demo. The simulator commits separately. That models an external result surviving a service failure, but cannot model a complete outage of the shared database.

| Package under com.flashbook | Owns | Important boundary |
| --- | --- | --- |
| identity | users, login, block policy, authenticated identity | Check current blocked status for purchases. A valid old token cannot bypass a new block. |
| catalog | venues, halls, physical seats, event publication, category assignment | Owns static inventory setup. A published show has immutable pricing and schedule. |
| booking | bookings, booking_seats, inventory locking and expiry | Only this module decides who holds a seat, confirms a group or closes it. |
| billing | payments, refunds, simulator interface and recovery | Reports charge results to booking and records refund work durably. |
| operations | admin workflows spanning modules | Coordinate event cancellation, physical maintenance and blocking with booking and billing in one transaction. |
| shared | idempotency_keys, clock policy, trace IDs, problem responses | Common infrastructure only. Keep business rules in their modules. |

Within each feature, use controller → request DTO and validation → application service → repository. Return response DTOs. Put transaction boundaries on public service operations invoked through Spring. Use JPA for normal entity work and explicit SQL for lock ordering, conditional version writes and PostgreSQL-specific inventory queries. Keep schema changes in Flyway and configure Hibernate to validate. Never expose JPA graphs as JSON.

## 2. Trace one checkout

The UI reads the offer for event 101. Seats 42 and 43 are ₹500 each. The client asks for IDs only. The server owns the ₹1,000 price and five-minute deadline.

```mermaid
sequenceDiagram
    participant C as Customer
    participant A as Booking API
    participant D as PostgreSQL
    participant W as Recovery worker
    participant G as Simulator
    C->>A: POST /bookings (key H, event 101, seats 42 and 43)
    A->>D: TX1 reserve H, claim both seats, store receipt
    D-->>A: Commit booking 71, HELD
    A-->>C: 201 with booking 71 and deadline
    C->>A: POST /bookings/71/payments (key P)
    A->>D: TX2 persist PENDING attempt and 202 response
    A-->>C: 202 with Location for booking 71
    W->>D: Read committed work, finish transaction
    W->>G: Lookup or submit stable attempt reference
    G-->>W: Independent result
    W->>D: TX3 reread booking under lock and apply result
    alt Success while eligible
        D-->>W: Commit successful payment and CONFIRMED booking
    else Success after deadline or cancellation
        D-->>W: Commit charge and pending refund, leave seat free or with new owner
    else Definitive decline
        D-->>W: Close live group and release all lines
    end
    C->>A: GET /bookings/71
    A-->>C: 200 current booking, payments and refunds
```

A timeout leaves an attempt PENDING until its result is known. The client may poll with backoff. An accepted request is not proof of charge or confirmation. The UI shows the deadline in the venue's timezone. The backend uses database time for decisions.

## 3. Transaction rules

### TX1 | Protect the entire seat group

1. Authenticate and authorize the principal. Validate distinct nonempty seat IDs before sorting. Claim the idempotency key within the transaction.
2. Use PostgreSQL READ COMMITTED with short transactions. For purchases take shared locks on the customer, event and selected physical seats. Admin state changes take conflicting locks. Lock seat rows in ascending ID order regardless of request order.
3. For the baseline, lock matching event_seats with FOR UPDATE in ascending seat order. Verify the number returned matches the number requested. Read conflicting unreleased booking lines and lock affected booking headers in ascending ID order. Re-read status and database clock after waiting.
4. If a conflicting HELD booking has expired, set it to EXPIRED and set closed_at once. The V1 trigger releases every line for that group. Read availability again. A background sweep is optional for correctness. Index membership does not change merely because the clock advanced.
5. Recheck account, physical seat, venue, inventory block, event and sales window. Compute the server price and deadline using the same instant. Set expiresAt to the earlier of now + 5 minutes and salesCloseAt. Insert the group and its agreed lines. Increment inventory versions for the claim. Flush constraints, record the response, then commit.
6. On any claim conflict roll back the whole group. Only the named one_claim_per_show_seat constraint indicates contention. Return 409 SEAT_UNAVAILABLE. Never map every unique violation to this code.

**Alternative experiment.** For optimistic claims use conditional updates where version equals the previously read version. Increment on success, require every requested row to match and repeat eligibility checks after acquiring write locks. Roll back on mismatch. Keep the partial unique index in both variants. Compare identical datasets and request mixes, including one hot seat and disjoint groups. Record expected 409s separately from 5xx errors. Measure latency and throughput only after correctness passes.

### TX2 and TX3 | Money and recovery

- TX2 locks the owner and booking, revalidates the unexpired hold, and creates a PENDING payment using a stable attempt_ref and booking amount. Persist the idempotent 202 receipt and commit before any simulator call. A second key cannot initiate another live charge for this booking.
- A worker scans committed PENDING payments and retryable refunds in small batches. Use one worker for the demo. The payment row itself is durable work. Do not hold a transaction open across a provider call. Lookup by stable reference first. If no charge was submitted and the booking is now closed, do not initiate a new charge. Resolve this as uncharged only with a definitive simulator result. Unknown outcomes remain pending.
- The simulator must return a consistent result per reference even when called twice. Simulated success, decline, delayed success, timeout and failure after the gateway commit are test modes chosen by the test harness. Customers cannot set outcomes in a request.
- TX3 takes the same relevant parent locks, then booking, then payment. Re-read the current outcome under lock. Ignore an already applied result. Success before the deadline on a still-eligible group confirms it. A missed deadline closes the old hold and atomically queues a refund for the successful charge. Never touch another group's replacement claims. If a previously closed booking later receives a success, preserve the closed state and enqueue its refund once.
- The refund worker retries the same refund_ref and tracks attempts and last_attempt_at. A transport error keeps the result uncertain. Reconcile by reference. A failed retry must never mark a ticket valid again. Back off repeated failures and surface outstanding work to the operator. Only full refunds are supported.

### Cancellation, block and maintenance

Lock shared resources in the same order everywhere when applicable. User → event → physical seats → event inventory → booking headers → payments → refunds. Sort each group by ID. Acquire only the subset needed. Never take earlier locks after a later lock. Bound transient deadlock retries to whole transactions, then return 503 if the database remains busy.

| Action | Atomic effect | Concurrent payment |
| --- | --- | --- |
| Customer cancellation | Lock owner and event, require owned CONFIRMED group before startsAt. Close group and insert refund intent together. | If still pending, reject cancellation of an unconfirmed group. |
| Event cancellation | Lock event exclusively, stop sales, close holds and paid groups, then insert owed refunds. Repeating the request checks for missing refunds without duplicating existing ones. | If payment wins first, cancellation refunds it. If cancellation wins, late success is refunded. |
| Customer block | Lock customer exclusively, release whole unpaid groups. Preserve paid tickets and history. | Any later successful charge for a closed group gets a refund. |
| Physical seat maintenance | Lock physical seat exclusively, close affected unpaid groups. Derive admin review from confirmed lines referencing unusable seats. | A confirmed ticket stays visible for manual resolution. |
| Expiry sweep | Lock due booking headers in small ordered batches, skip busy rows and recheck HELD and deadline before closing. | A stale worker cannot expire a confirmed group. |

For this demo, an event cancellation is one database transaction. For stadium-scale cancellation, stop sales immediately and use restartable batches with durable progress. That would require a new migration and explicit progress semantics.

### Why closing bookings and finding payments use separate statements

The [regression test](src/test/java/com/flashbook/catalog/BookingHttpTest.java) holds a payment settlement open until PostgreSQL reports that event cancellation is waiting for its booking lock. Then it allows settlement to commit. A single statement joining the updated bookings to payments saw the earlier pending payment in this race and queued zero refunds. [CatalogService](src/main/java/com/flashbook/catalog/CatalogService.java) now closes the bookings first. Under READ COMMITTED, the following statement sees the successful payment. Both statements commit together, and the unique payment ID on refunds guards retries. The test checks for one event refund and follows it through simulated settlement.

## 4. Retry contract

| Case | Behavior |
| --- | --- |
| Same customer, operation, key and normalized payload | Return the committed original status and JSON. Reconstruct Location from the saved booking ID. Do not extend a hold. |
| Same key, changed resource or payload | 409 KEY_REUSED. Include the booking ID in fingerprints for payment and cancellation. |
| Concurrent duplicate | Insert the scoped key with ON CONFLICT DO NOTHING. A conflict waits for the winner or hits a bounded timeout. Read the committed receipt in a new statement. |
| Invalid request or rolled-back mutation | No committed effect or key. Revalidate on retry. Cache committed success receipts, including payment acceptance. |
| New key after uncertain payment | Existing payment uniqueness prevents a second accepted attempt. Poll the booking first. |

Canonicalize the operation, resource ID and sorted seat list before fingerprinting. Use the authenticated customer for scope. The V1 key stores code and JSON. Keep receipts for the demo lifetime. Login and admin event creation are outside this mechanism. If draft creation times out, check the admin list before resubmitting.

## 5. Choices and alternatives

| Chosen design | Why | When to reconsider |
| --- | --- | --- |
| Modular monolith | One deployment and local transactions across booking, billing and inventory | Separate services when independent scaling and team ownership justify messaging and consistency work. |
| REST and OpenAPI | A client can inspect DTOs, roles, errors and retries before implementation | GraphQL helps clients needing flexible read projections. It still needs explicit mutation rules. |
| One booking resource from hold to confirmation | Same identifier and URL throughout. No copying seats into another order | Separate carts if users need long-lived editable selections. |
| 202 and polling | Persist work before replying. Polling recovers after a lost connection | Synchronous payment is simpler for instant results. Webhooks or push updates help real providers and high read load. |
| PostgreSQL as the seat authority | Atomic group acquisition and existing uniqueness guard | Cache catalog reads after measuring. A Redis hold requires a plan for conflicts with writes in PostgreSQL. |
| JWT plus current account check | A token identifies the caller. A block takes effect on the next purchase | Server sessions simplify central invalidation. JWT alone cannot represent a new block immediately. |
| Small durable worker with a simulator | Reproduce crash and timeout cases using existing tables | Add an outbox and queue for reliable downstream fan-out. Multiple workers need coordination beyond a read-only scan. |
| Preloaded accounts, halls and seats | Preserve time for concurrency experiments | Add onboarding, token refresh, layouts and real payments in later phases. |

## 6. Failure handling, operations and acceptance

Use a central REST exception handler plus consistent authentication and access-denied handlers. Return the [problem format](api/README.md#error-contract). Log trace ID, operation, booking ID, outcome and elapsed time. Avoid raw tokens, passwords and payment details. Track request latency, hold conflicts, database waits, payment backlog age, expiry count and failed refunds. Provide internal liveness and database readiness checks when the application is built.

| Test | API path through the system | Required observation |
| --- | --- | --- |
| T1 | 100 distinct customers POST bookings for A1, winner pays | 1 hold, 99 conflicts, 1 confirmed group and charge |
| T2 | Concurrent groups A1+A2 and A2+A3 | One all-or-nothing commit and no orphan claim |
| T3 | List two shows and attempt a seat from another hall | Independent results, wrong seat rejected |
| T4 | Restart across opening, request a hold just before closing | Derived opening and capped deadline |
| T5 | Repeat payment after losing its response, then change booking ID with same key | Same 202, one charge, changed target conflicts |
| T6 | Delay success past expiry and reallocate seat | New owner stays, old charge refunded |
| T7 | Kill between simulator success and TX3 | Restart reconciles once by attempt_ref |
| T8 | Repeat admin cancellation and fail the first refund attempt | Sales closed, one successful refund per charge |
| T9 | Wrong customer cancellation, customer publishes | 404 on another owner's resource, 403 on admin action |
| T10 | Publish overlapping drafts simultaneously | One publish, one 409 HALL_OVERLAP in same hall |
| T11 | Block a user with a live token | New purchases forbidden, unpaid groups released, history retained |
| T12 | Set maintenance and send duplicate inventory entries | Reject unusable seats and invalid inventory atomically |

**Phase 4 handoff.** Scaffold the application, wire PostgreSQL and Flyway, verify the required extension and seed demo identities and venue data. Then implement a vertical slice from a published show to one held seat. Keep payment simulation separate from the first concurrency test.
