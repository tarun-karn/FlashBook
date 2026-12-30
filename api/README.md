# FlashBook API | Phase 3

[OpenAPI contract](openapi.json) · [System design](../SYSTEM_DESIGN.md) · [Example requests](checkout.http)

**Phase 6** — Base URL `http://127.0.0.1:8080/api/v1`. The [demo profile](../README.md#run-the-event-demo) implements the catalog, admin event and seat management, booking holds, history, detail and customer cancellation. It accepts the local demo bearer tokens from `.env`. JWT login, customer management and payment operations remain design contracts. All example IDs are illustrative. Replace them with IDs from your own demo data.

Run [the hold demo](hold-demo.ps1) after the catalog walkthrough. The same key and seat set in any order return the original 201 receipt, even after expiry. GET the booking to read its current state. A changed payload with a committed key returns 409 KEY_REUSED. Only confirmed bookings support customer cancellation. Integration tests simulate a prior charge for this flow and verify one pending refund on retry.

Trace the [sample requests](catalog-demo.ps1) through the [admin controller](../src/main/java/com/flashbook/catalog/AdminCatalogController.java), [transactional service](../src/main/java/com/flashbook/catalog/CatalogService.java) and [catalog queries](../src/main/java/com/flashbook/catalog/CatalogQueries.java). Cancellation creates refund intents for paid bookings. No money is moved in this phase.

## Route map

Auth is public. Catalog accepts either signed-in role. Customer routes are owner-only. Admin routes require ADMIN. “Key” means a required `Idempotency-Key` header. Send no body when the request column has no model.

| Access | Method and path | Request | Success | Purpose |
| --- | --- | --- | --- | --- |
| Auth | `POST /auth/login` | Login | 200 Session | Sign in |
| Catalog | `GET /events` | — | 200 EventPage | List upcoming published shows |
| Catalog | `GET /events/{eventId}` | — | 200 Event | Read published event details |
| Catalog | `GET /events/{eventId}/seats` | — | 200 SeatOfferPage | Read a seat map snapshot |
| Customer | `POST /bookings` | Hold + key | 201 Booking | Reserve all selected seats or none |
| Customer | `GET /bookings` | — | 200 BookingPage | List my bookings, newest first |
| Customer | `GET /bookings/{bookingId}` | — | 200 Booking | Read current booking, payments and refunds |
| Customer | `POST /bookings/{bookingId}/payments` | Key | 202 Payment | Queue payment for a live hold |
| Customer | `POST /bookings/{bookingId}/cancellations` | Key | 200 Booking | Cancel the entire confirmed group |
| Admin | `GET /admin/halls` | — | 200 HallPage | Find preloaded venues and halls |
| Admin | `GET /admin/halls/{hallId}/seats` | — | 200 PhysicalSeatPage | List physical seats and their condition |
| Admin | `PUT /admin/seats/{seatId}/condition` | SeatCondition | 200 PhysicalSeat | Set physical condition |
| Admin | `GET /admin/seat-reviews` | — | 200 ReviewItemPage | Find confirmed tickets affected by unusable seats |
| Admin | `GET /admin/events` | — | 200 EventPage | Find drafts, published and cancelled shows |
| Admin | `POST /admin/events` | Draft | 201 Event | Create a draft |
| Admin | `GET /admin/events/{eventId}` | — | 200 Event | Inspect any managed show |
| Admin | `PUT /admin/events/{eventId}` | Draft | 200 Event | Replace draft metadata |
| Admin | `GET /admin/events/{eventId}/inventory` | — | 200 Inventory | Read categories and seat assignments |
| Admin | `PUT /admin/events/{eventId}/inventory` | Inventory | 200 Inventory | Replace draft categories and assignments atomically |
| Admin | `PUT /admin/events/{eventId}/publication` | — | 200 Event | Publish and freeze a draft |
| Admin | `PUT /admin/events/{eventId}/cancellation` | — | 200 Event | Cancel an upcoming published show |
| Admin | `GET /admin/customers` | — | 200 CustomerPage | Find customers by optional exact email |
| Admin | `PUT /admin/customers/{customerId}/block` | Block | 200 Customer | Block or unblock purchases |

## How to read the contract

- Use `Authorization: Bearer <token>`. Sign in again when the token expires. The demo uses preloaded accounts. Never accept role, user ID or price from a checkout body. Keep demo credentials out of the repository.
- Use JSON with camelCase fields, ISO timestamps with explicit offset and positive integer IDs. Return UTC times and integer INR paise. One seat at ₹500 means 50000 paise. Unknown request properties, blank names, duplicate IDs and duplicate categories are invalid. Omit optional absent response fields.
- Page numbers start at zero. Default size 20, maximum 100. Pages include items, page, size and hasNext. Use start time then ID for events, newest timestamp then descending ID for bookings, section/row/number for seats and stable ID order otherwise. Seat offers are a snapshot. Refresh after a conflict.
- Customer GET on unpublished or cancelled events returns 404. The owner's booking remains visible. Sales run from opening inclusive to closing exclusive. Draft inventory can be empty. Publish requires at least one usable seat and a valid schedule. Published prices, hall and times are frozen.
- Use a fresh key for every new hold, payment and customer cancellation. Retry the same action with the same key after an uncertain response. For example, retrying the payment POST can replay 202 even after confirmation. GET the booking for the current status. Never treat acceptance as confirmation.
- Payment details and full refunds are embedded in GET booking. An accepted payment can end in DECLINED, CONFIRMED, EXPIRED or CANCELLED. A successful charge with a missed deadline results in a refund and no ticket. An expired hold cannot be paid. Blocked customers may log in, view history and cancel confirmed tickets.
- Physical maintenance is set per seat. Entire unpaid groups affected by maintenance are closed. Admin review is a live list of confirmed bookings on unusable seats. Restore the seat after repair, coordinate owner cancellation or cancel the event. Automated reassignment is outside the demo.

## Error contract

Use `application/problem+json`. The client branches on code rather than parsing English detail. Include a trace ID in the response and application logs. Keep raw SQL errors and credentials private.

```json
{
  "type": "urn:flashbook:problem:seat-unavailable",
  "title": "Seat unavailable",
  "status": 409,
  "code": "SEAT_UNAVAILABLE",
  "detail": "At least one requested seat is unavailable. No seats were reserved.",
  "traceId": "demo-41"
}
```

| Status | Representative codes | Client action |
| --- | --- | --- |
| 400 | INVALID_REQUEST, KEY_REQUIRED, INVALID_SCHEDULE, INVALID_SEAT_SELECTION | Fix syntax, field values or IDs. Return field errors where possible. |
| 401 | AUTH_REQUIRED, INVALID_CREDENTIALS | Sign in. |
| 403 | ROLE_FORBIDDEN, ACCOUNT_BLOCKED | Explain the restriction. A customer cannot publish. |
| 404 | NOT_FOUND | Missing resource or another customer's booking. |
| 409 | SEAT_UNAVAILABLE, SALES_CLOSED, HALL_OVERLAP, INVALID_STATE, PAYMENT_EXISTS, KEY_REUSED | Refresh state. Never retry a changed payload with the old key. |
| 410 | HOLD_EXPIRED | Start a new hold with a new key. |
| 503 | TEMPORARILY_UNAVAILABLE | Back off and retry the same operation with its key. |
| 500 | INTERNAL_ERROR | Keep the trace ID. Check current state before a keyed retry. |

## Changes to consider later

Add a separate payment history endpoint if embedded attempts become large. Add cursor pagination if changing lists skip rows under load. If layout editing becomes a requirement, add venue and hall management separately. The simulator is a private adapter controlled by test fixtures. There is no public endpoint that lets customers declare a payment successful.
