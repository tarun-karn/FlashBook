# Phase 7 | Follow one ticket from login to refund

Run the [catalog demo](catalog-demo.ps1) once to publish a show. Run [payment-demo.ps1](payment-demo.ps1) with `-Cancel` to pay and return a seat. Use the demo Spring profile on loopback only.

## 1. Identify the customer

[Accounts](../src/main/java/com/flashbook/identity/Accounts.java) verifies the supplied password against a BCrypt hash. The demo accounts are `admin@flashbook.invalid` and `customer@flashbook.invalid`. Demo startup reads their separate passwords from the ignored local environment file. Never share the file or a live access token.

[Tokens](../src/main/java/com/flashbook/identity/Tokens.java) issues a 15-minute signed JWT containing the user ID as its subject, a role, issuer, audience and validity times. It contains no password. The signing key lives in memory for this single-process demo. Restarting the app means logging in again. A deployed multi-instance service would need managed keys and a rotation plan.

[SecurityConfig](../src/main/java/com/flashbook/identity/SecurityConfig.java) configures Spring Security's bearer filter. Every protected request checks the signature, token validity and current database identity. Password checks happen at login. Current role checks cost a database read but can reject outdated permissions. The controllers use the authenticated principal to identify the caller.

| Caller | Access |
| --- | --- |
| Anonymous | POST login and GET health |
| Admin | Catalog and administrative endpoints, including customer blocking |
| Customer | Catalog, own holds, charges, history and cancellation |
| Blocked customer | Read history and cancel paid tickets. No new purchases. Existing unpaid holds close. |

Invalid credentials return 401. An authenticated customer trying to publish receives 403. Someone else's booking returns 404. A previously issued JWT cannot bypass the account check in hold or payment creation.

## 2. Accept a purchase

```mermaid
sequenceDiagram
    participant C as Customer
    participant A as API
    participant DB as PostgreSQL
    participant W as Worker
    participant G as Simulated gateway
    C->>A: POST payment with bearer and key
    A->>DB: Save PENDING attempt and response atomically
    A-->>C: 202 and booking Location
    W->>DB: Claim due work with a short lease
    W->>G: Charge using stable attempt reference
    G-->>W: Independently committed outcome
    W->>DB: Resolve payment and booking together
    C->>A: GET booking
    A-->>C: Current ticket and payment states
```

[PaymentService](../src/main/java/com/flashbook/billing/PaymentService.java) checks ownership, blocking, hold status and expiry. The amount comes from the saved booking. The client supplies no amount, user ID or success flag.

**Two identifiers solve different retries.** The HTTP idempotency key returns the same 202 receipt on a repeated submission. The provider attempt reference lets the worker recover an existing charge after a lost reply. A partial unique index prevents a new key from creating another active charge. Poll GET booking for current state.

## 3. Decide whether to issue the ticket

[BillingWorker](../src/main/java/com/flashbook/billing/BillingWorker.java) leases up to 25 due records at a time using PostgreSQL row locks with SKIP LOCKED. The statement commits before the simulator call. [V2](../db/V2__billing_queue.sql) adds retry timestamps. Pending charges become eligible again after five seconds. Refund retry delays increase from five seconds to a ceiling of 320 seconds.

| Outcome | Booking effect |
| --- | --- |
| Successful charge before expiry | Confirm the live group. |
| Decline | Close the hold and release all seats. |
| Result unknown | Retain PENDING and check again later. |
| Charge succeeded after the original seat was released | Record the charge, queue a full refund and leave the new owner alone. |
| Cancellation | Release the group, queue one refund and keep the original payment history. |
| Failed refund | Preserve cancellation. Retry the same refund reference. |

The [simulator](../src/main/java/com/flashbook/billing/Simulator.java) stores its result in a separate transaction in the same PostgreSQL database. It has no external gateway or card integration. Local demo charges normally succeed. Tests prepopulate ledger outcomes to exercise declines, delayed responses, a failed refund and recovery after the simulated gateway committed. This simulates the crash boundary without killing a production process.

## 4. Integration test coverage

[BookingHttpTest](../src/test/java/com/flashbook/catalog/BookingHttpTest.java) verifies authentication, payment retries and refund recovery against PostgreSQL.

1. `loginValidatesPasswordAndJwtAndEnforcesRoles` shows the distinction between identity and authorization.
2. `simultaneousPaymentRetriesAndRecoveryShareOneCharge` sends eight duplicate payment submissions and checks the original receipt and provider reference.
3. `pendingChargeResolvedAfterResaleIsRefundedOnce` demonstrates why successful payment and ticket ownership need separate states.
4. `cancelledShowRetriesFailedRefundWithoutReopeningTicket` preserves a cancellation during refund failure.

For background, see [Spring Security JWT validation](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html) and [password storage](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html).
