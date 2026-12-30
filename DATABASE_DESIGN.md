# FlashBook · Phase 2 | Database design

[Phase 1 requirements](REQUIREMENTS.md) · [Exact columns, constraints and indexes](db/V1__flashbook.sql) · [SQL checks](db/checks.sql) · [Race fixture](db/race_fixture.sql)

**Start with one question.** Can two people both own A2? An event has one inventory row for A2. Several bookings can reference it over time. Only one can have an unreleased claim. Closing a booking releases the entire group while retaining the original prices and history.

## 1. Map of the data

The diagram shows 12 application tables. The 13th table, `simulator_operations`, plays the role of an independent payment provider. It intentionally has no foreign key into the application.

```mermaid
erDiagram
    venues ||--o{ halls : contains
    halls ||--o{ seats : contains
    halls ||--o{ events : hosts
    users ||--o{ events : creates
    events ||--o{ pricing_categories : defines
    events ||--o{ event_seats : offers
    seats ||--o{ event_seats : appears_in
    pricing_categories ||--o{ event_seats : prices
    users ||--o{ bookings : requests
    events ||--o{ bookings : receives
    bookings ||--|{ booking_seats : includes
    event_seats ||--o{ booking_seats : claim_history
    bookings ||--o{ payments : attempts
    payments ||--o| refunds : full_refund
    users ||--o{ idempotency_keys : retries
```

Read the left side as “one”. A fork on the right means many, a circle allows zero. A completed hold transaction must contain at least one line. The application enforces that minimum.

| Table | Identity and important data | Reason for keeping it |
| --- | --- | --- |
| users | id, case-insensitive unique email, password hash, role, blocked_at | One customer can buy many bookings. Blocking preserves history. |
| venues | id, address, city, timezone, status | One location can host several independent halls. |
| halls | id, unique venue + name | Schedule at hall level. Two screens in the same cinema may run simultaneously. |
| seats | id, unique hall + section + row + number, type, condition | A1 is a physical location. MAIN is the default section. Derive labels and count non-retired seats for installed capacity. Maintenance affects usability. |
| events | id, hall, creator, four timestamps, publication status | One row represents one scheduled performance. Booking eligibility is derived. |
| pricing_categories | id, unique event + name, price_paise | Gold can cost different amounts at different shows. |
| event_seats | primary key (event_id, seat_id), hall, category, is_blocked, version | Exactly which seats this show offers. A position for the future locking experiment. |
| bookings | id, customer, event, status, expiry, total and lifecycle times | One group starts as a hold and keeps the same reference after confirmation. |
| booking_seats | primary key (booking_id, seat_id), event, agreed price, released_at | Purchase history and exclusive claims. A cancelled row remains for audit. |
| payments | id, booking, attempt_ref, provider_ref, amount, outcome | Separate the fact that money moved from the decision to issue a ticket. |
| refunds | id, unique payment, refund_ref, reason, attempt count, outcome | A refund can fail and retry after the ticket is cancelled. |
| idempotency_keys | primary key (user_id, operation, request_key), fingerprint, original response | Distinguish retries from new purchases. Never store JWTs or payment secrets. |
| simulator_operations | primary key (kind, operation_ref), provider reference, amount, outcome | Record the gateway result independently so a restarted service can look it up. |

## 2. Follow A2 through checkout

Suppose physical seat 42 is A2. Show 101 offers it for ₹500 and show 102 for ₹650.

| Moment | Data written | Can someone else book A2? |
| --- | --- | --- |
| Publish | Two event_seats rows (101,42) and (102,42) | Yes, at each show during sales |
| Hold at 10:00 | Booking 71 HELD until 10:05. Its line (71,101,42) records 50000 paise and no release time. | Only for 102 |
| Pay at 10:02 | Store payment success, then confirm 71 in the same local transaction. | Only for 102 |
| Cancel at 10:10 | Close 71. The release trigger timestamps its line. Enqueue the full refund in the same transaction. | Both, if sales remain open and the seat is usable |
| Resell | Booking 72 takes a new line for (101,42). | Only for 102. Booking 71 still has its original receipt. |

**If the first customer never pays**, the hold expires at exactly 10:05. The sales cutoff may shorten a five-minute hold. At expiry a read treats the seat as available, but the old row still occupies the unique index. The next writer must close the expired group before inserting a new claim. A background sweep can do the same work. Time passing alone does not update a row.

## 3. Why this design, and what could replace it?

| Choice | Alternative | Trade-off |
| --- | --- | --- |
| PostgreSQL with constraints and transactions | Coordinate exclusivity in Java memory | Independent JVMs cannot share a local lock. The database arbitrates competing writers. |
| One event per show, one hall per event | Separate event series and performances | Add a series when repeated shows need shared metadata. |
| Derived availability | Maintain available_count | A counter is cheap to read but adds writes to a shared row and cannot tell which seat is free. |
| Shared hall_id and event_id in composite foreign keys | Validate only in Java | Some extra index space buys rejection of wrong-hall seats and another event's prices even on direct inserts. |
| Partial unique index on unreleased booking lines | Unique (event_id,seat_id) on every historical line | Permanent uniqueness on ticket history would prevent resale after cancellation. Inventory uniqueness alone cannot prevent competing claims. |
| One booking lifecycle | Separate holds and orders | Avoid copying seat lines at payment time. Keep expired bookings for audit. |
| Price snapshot in integer paise | Floating point or fixed decimal | INR-only arithmetic is exact in paise. Fixed decimal with explicit currency is suitable for multi-currency plans. |
| Trigger releases all lines when closed_at is first set | Explicit update in every cancellation path | One rule covers timeout, cancellation and decline. Trigger behavior needs integration tests and a JPA refresh after closure. |
| Text status with CHECK | PostgreSQL native enums | Easy mapping to Java string enums. Adding a state still requires a migration and transition review. |
| Half-open time ranges and GiST exclusion | Query for overlaps before insert | Concurrent admins can both pass a pre-check. The constraint rejects a conflicting publish and allows adjacent shows. Requires btree_gist. |
| Full refund per charge | Multiple partial refunds | One refund reference makes retries simpler. Partial refunds would need amount limits, per-seat allocation and concurrency control. |

### Read availability

Use one consistent instant for a request. Here $1 is event ID and $2 is the current timestamptz. A displayed seat is never a reservation.

```sql
SELECT es.seat_id, s.section_label, s.row_label, s.seat_number, p.price_paise
FROM event_seats es
JOIN events e ON e.id = es.event_id
JOIN halls h ON h.id = e.hall_id
JOIN venues v ON v.id = h.venue_id
JOIN seats s ON s.id = es.seat_id
JOIN pricing_categories p ON p.id = es.category_id
LEFT JOIN booking_seats line ON line.event_id = es.event_id
    AND line.seat_id = es.seat_id AND line.released_at IS NULL
LEFT JOIN bookings b ON b.id = line.booking_id
WHERE es.event_id = $1 AND e.status = 'PUBLISHED'
  AND e.sales_open_at <= $2 AND $2 < e.sales_close_at
  AND v.status = 'ACTIVE' AND s.status = 'ACTIVE' AND NOT es.is_blocked
  AND (line.booking_id IS NULL OR (b.status = 'HELD' AND b.expires_at <= $2))
ORDER BY s.section_label, s.row_label, s.seat_number;
```

### Indexes tied to queries

- The inventory primary key serves an event seat map. The reverse seat index finds shows affected by physical maintenance. The unique location index supports hall counts.
- The one-claim index serves the active-line join and arbitrates conflicts. The booking line primary key supports whole-group release.
- The published calendar and customer history indexes support chronological lists. The GiST index protects scheduling.
- Partial indexes find expired holds, pending charges and outstanding refunds without scanning completed history. The payment and refund keys limit duplicate effects.
- Validate plans with representative data and EXPLAIN ANALYZE before adding more indexes. No performance claim has been measured.

## 4. Contract for the future service

The SQL file is a database design. These application behaviors still need implementation.

**Request identity.** Authenticate, check permissions and reserve the user + operation + key. Fingerprint a normalized payload including resource IDs and sorted distinct seat IDs. Reject a changed payload under the same key. Return the saved result on replay. Concurrent retries wait for the original commit or return an in-progress response. For payment, persist the pending attempt before contacting the simulator and resume that same attempt after a crash.

**Acquire the whole group.** Use one transaction. Coordinate with blocking, maintenance and cancellation by taking shared locks on the relevant user, event and physical seats in a consistent order. Recheck availability after any wait using a fresh database clock. Lock any existing booking headers in ID order before closing expired groups. Compute the server total, write one HELD header and all agreed lines. Require distinct input, a nonempty group and exact row counts. If any claim fails, roll back the entire group. A stale expiry sweep must recheck status and time under lock. Never hold locks while a customer pays.

**Two experimental strategies.** For pessimistic locking, acquire the selected event_seats rows with FOR UPDATE in ascending seat order before checking claims. For optimistic locking, read versions and conditionally increment each version where it still matches. Roll back on any mismatch. Use the same ordering and fresh eligibility checks. Increment the version on each acquisition in both experiments. The unique claim index remains the final guard. During a failed multi-seat request roll back before writing any retry response. Compare throughput, p95 latency and actual conflicts on the same dataset. Neither strategy has been benchmarked yet.

**Payment and recovery.** Create a durable PENDING payment using a stable attempt reference. The simulator commits independently using that reference. Resolve the result in a new transaction. Lock the booking, check owner, status, event eligibility and expiry again. On timely success confirm the group. On decline close the hold. An unknown outcome remains pending for reconciliation. Late success records the charge and enqueues a full refund without touching a newer booking. Retry failed refunds using the same refund reference. Never mark a successful charge failed to enable a retry.

**Cancellation and maintenance.** Close all affected unpaid holds and initiate one refund per cancelled successful payment in the same local transaction. Cancellation preserves confirmed_at. Blocked customers retain access to their own history and cancellation. Maintenance flags are discoverable by joining confirmed claims to unusable seats. Do not silently move paid customers. The service must enforce publication freeze, role and ownership checks, legal state transitions, booking total = sum of line prices, a five-minute cap and atomic refund creation. Database constraints alone cannot enforce those workflows.

## 5. Repeat the checks

Use a fresh disposable PostgreSQL database with permission to install btree_gist. The checks roll back fixture rows. The race setup commits example data and should run only once per disposable database. Run the files in this order from the project root with a configured psql connection.

```sh
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/V1__flashbook.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/checks.sql
psql -X -v ON_ERROR_STOP=1 -d flashbook_test -f db/race_fixture.sql
```

**Session A** in flashbook_test. Leave the transaction open.

```sql
BEGIN;
INSERT INTO bookings(id,customer_id,event_id,total_paise,expires_at)
OVERRIDING SYSTEM VALUE VALUES(-2,-2,-1,100000,clock_timestamp()+interval '5 minutes');
INSERT INTO booking_seats VALUES (-2,-1,-1,50000,NULL),(-2,-1,-2,50000,NULL);
```

**Session B** within five minutes. Request A3 first to demonstrate rollback of an already acquired line.

```sql
BEGIN;
INSERT INTO bookings(id,customer_id,event_id,total_paise,expires_at)
OVERRIDING SYSTEM VALUE VALUES(-3,-3,-1,100000,clock_timestamp()+interval '5 minutes');
INSERT INTO booking_seats VALUES (-3,-1,-3,50000,NULL);
INSERT INTO booking_seats VALUES (-3,-1,-2,50000,NULL);
```

B waits on A2. Run `COMMIT;` in A. B receives SQLSTATE 23505 on one_claim_per_show_seat. Run `ROLLBACK;` in B. Then inspect the result.

```sql
SELECT booking_id, seat_id FROM booking_seats
WHERE event_id = -1 AND released_at IS NULL ORDER BY seat_id DESC;
```

**Observed on a temporary PostgreSQL 19.0 instance.** All 15 SQL checks passed. With two connections, B waited on A, then failed with 23505. Only (-2,-1) and (-2,-2) remained. A3 was free. This tests the index and transaction rollback directly. It does not simulate the 100-customer API test.

**What to change later.** Hold duration belongs in service configuration. A multi-currency product needs a currency and amount policy across categories, receipts and payments. Partial refunds change the unique payment rule in refunds. A real gateway replaces simulator_operations. Keep the other transaction references for reconciliation. Once V1 has been applied in a persistent environment, make future changes in a new migration.
