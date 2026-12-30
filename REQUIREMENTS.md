# FlashBook | Phase 1 · Requirements

## 1. Problem and success criteria

Two customers can see the same free seat before either finishes checkout. FlashBook must decide who gets it, tell the other customer what happened, and handle a retry without charging twice.

The demo succeeds when two customers compete for one seat, exactly one obtains the hold, and only that customer can confirm it. Replaying the successful payment must leave one confirmed booking and one successful charge. Verify both API responses and stored records.

## 2. Domain model and constraints

- **Product** — A seat-based event booking REST backend. Customers can choose multiple seats, pay and cancel. Administrators manage events and block customers. Cancelled paid bookings and cancelled events require refunds.
- **Location** — A venue contains halls. Each physical seat belongs to one hall. Each event uses one hall. Derive physical capacity from seats, and event capacity from the seats offered for that event. Current availability comes from event-specific inventory.
- **Identity and price** — The pair of event ID and seat ID identifies one inventory entry. The same seat can be sold independently for different events. Pricing categories belong to the event.
- **Time** — Store DRAFT, PUBLISHED or CANCELLED. Derive booking eligibility and event phase from timestamps. A restart cannot leave sales waiting for a missed scheduled job. Past events cannot be booked.
- **Engineering goals** — Java, Spring Boot, Spring Data JPA, PostgreSQL, Spring Security, JWT, role checks, DTO validation, centralized error handling and Docker. Demonstrate transactions, idempotency and concurrency control. Compare optimistic and pessimistic locking on the same workload before claiming a performance advantage.

## 3. Design choices and alternatives

| Decision | Recommendation and reason | Alternative and trade-off |
| --- | --- | --- |
| Checkout | Hold seats for up to 5 minutes, capped at sales close. The customer gets time to pay while abandoned seats return to inventory. Five minutes is a configurable starting value. | First payment wins. More customers can attempt checkout but a losing payment may need a refund. |
| Group purchase | Reserve all requested seats together or none. A family that requests three seats should never pay for only two without consent. | Offer the available subset with a second confirmation step. |
| Payments | Simulate success, decline, timeout and late success. This makes failure cases repeatable without real money. | Provider sandbox adds integration experience and setup, callback and reconciliation work. |
| Cancellations | Allow full cancellation before event start. Initiate a full refund and preserve the history. | Partial cancellations need per-seat refund tracking. Hard deletion loses the audit trail. |
| Blocked customer | Prevent new holds and payments. Release unpaid holds. Preserve paid tickets, history and the ability to cancel. | Cancel all tickets automatically, which can trigger unintended refunds. |
| Damaged seat | Stop new sales, release affected unpaid holds and flag confirmed bookings for admin resolution. Keep historical seats. | Automatic reassignment may split a group or change its price category. |
| Demo data | Preload a venue, two halls, seats and test accounts. Implement event management and customer booking flows. | Full venue layout editing and account signup consume time without exercising the main concurrency problem. |

## 4. User journeys and business rules

The following requirements use the proposed defaults above.

### Administrator

- **A1** Create and edit drafts, assign a hall, select seats and prices, publish and cancel events. Reject seats outside the hall and duplicate inventory entries. Seat location is unique within a hall by section, row and number. Use MAIN for an undivided hall. Derive display labels from these fields.
- **A2** Require sales opening < sales closing <= event start < event end. Published events cannot overlap in one hall. Adjacent events and simultaneous events in different halls are allowed. Freeze the hall, schedule and price list after publication for this demo.
- **A3** Cancel an upcoming published event even after sales. Stop sales immediately, release holds, cancel confirmed bookings and initiate one refund per paid booking. Preserve the event and financial history.
- **A4** Block or unblock customers using the policy in section 3. Customer accounts cannot perform administrative actions.

### Customer

- **C1** Sign in, list published events, view seat labels, prices and availability, and view only one's own bookings, payments and refunds. Availability is a snapshot. Only a successful hold reserves seats.
- **C2** Request distinct seats from one published event during its sales window. Opening is inclusive and closing is exclusive. Reject the entire request if any seat is invalid, unavailable or under maintenance. Return a hold identifier, total and expiry time.
- **C3** Only the owner may pay for a live hold. Calculate the total from server prices and retain the agreed per-seat prices. Confirm once on successful payment before expiry. A definite decline releases the hold. An unknown outcome stays pending until resolved or the hold expires.
- **C4** At the exact expiry time, the hold loses its claim. A late success must trigger a refund, even if the seats are still free. Never displace another customer's hold.
- **C5** Cancel an entire confirmed booking before event start. Release the seats immediately. Resale still requires an open event and usable seats. A failed refund stays visible for retry without restoring the cancelled booking.

### Reliability and quality

- **Q1** Never allow overlapping live claims on one event seat. Concurrent group requests must not leave a partially acquired group.
- **Q2** For hold, payment and cancellation requests, the same customer retrying the same operation with the same key and payload receives the original operation result without repeating the effect. Reject reuse with a different payload. A replay cannot extend a hold.
- **Q3** Retain booking, payment attempt, transaction and refund references, amounts, timestamps and outcomes. After a restart, resolve uncertain payments against the simulator's recorded result. Confirm only if still eligible, otherwise initiate a refund on successful charges. Reprocessing must not duplicate a charge or refund.
- **Q4** Reject invalid inputs consistently. Distinguish invalid requests, missing authentication, forbidden actions, unavailable seats and expired holds. Never trust a client-supplied customer identity or price.
- **Q5** Provide repeatable PostgreSQL tests and Docker startup instructions. Record request count, concurrency, successful holds, expected conflicts, unexpected failures, throughput and p95 latency with test conditions. Correctness comes first. No unmeasured speed or scale claim.

## 5. Acceptance checks

These are planned checks, not completed tests.

| ID | Scenario | Expected evidence |
| --- | --- | --- |
| T1 | 100 distinct customers simultaneously request one free seat with distinct keys | One live hold, 99 conflicts and zero unexpected errors. The winner pays and exactly one confirmed booking remains. |
| T2 | One request wants A1 + A2, another wants A2 + A3 | One complete group wins. The losing request holds no seats. |
| T3 | A1 is sold for one show and offered for a later show | The later show still offers A1. A seat from another hall is rejected. |
| T4 | Server is down at 10:00 opening and restarts at 10:30. Sales close at 12:00 | Open at 10:30 and closed at exactly 12:00. A hold at 11:59 expires at 12:00. |
| T5 | Payment succeeds but the response is lost. Customer retries | One charge and one confirmation. Changing the payload with the same key is rejected. |
| T6 | A hold expires, another customer claims the seat, then the original payment succeeds | The new claim survives. The original charge gets one refund. |
| T7 | Server stops after simulated charge but before booking confirmation | Restart resolves the existing attempt. Exactly one confirmation or one refund follows, with no second charge. |
| T8 | An admin cancels a paid event twice and one refund fails initially | No new sales. Each paid booking gets one successful refund after retry. Audit history remains visible. |
| T9 | Customer tries to cancel another customer's booking or publish an event | Access denied. No records change. |
| T10 | Two admins publish overlapping shows in the same hall | At most one publishes. Different halls permit both. |
| T11 | A customer is blocked with one unpaid hold and one confirmed booking | Hold releases, new purchases fail, paid booking remains visible and cancellable. |
| T12 | A seat under maintenance is selected, or a duplicate seat is added to the same event | The invalid operation fails without changing available inventory. |

## 6. Scope

The demo uses a local payment simulator and supports full cancellations. Real payments, partial refunds, seat reassignment, distributed caching, a frontend and cloud deployment are outside its scope.
