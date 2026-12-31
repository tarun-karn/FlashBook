# FlashBook seat hold benchmark

**For one contested seat, optimistic locking finished the whole burst sooner in 16 of 16 paired rounds.** The winner's median response time was lower with optimistic locking in run 1 and higher in run 2. With 99 conflicts per burst, the overall p95 mostly describes how long losing customers wait.

## Correctness first

Two local runs covered 96 measured waves of 100 customers each. Across 9,600 measured requests, there were **3,552 holds, 6,048 expected conflicts, zero unexpected responses or transport failures and zero duplicate active claims observed**. Each wave started with free seats. Each successful hold was checked in PostgreSQL before reset. Warm-up waves are excluded.

| Assignment per wave | HTTP 201 HELD | HTTP 409 SEAT_UNAVAILABLE | Active seat claims | Faster whole wave, optimistic |
| --- | ---: | ---: | ---: | ---: |
| All 100 customers want A1 | 1 | 99 | 1 | 16 of 16 |
| 10 customers per seat across A1–A10 | 10 | 90 | 10 | 11 of 16 |
| Each customer wants a different seat | 100 | 0 | 100 | 12 of 16 |

## Timing results

Each row represents 800 HTTP requests. Timing columns use milliseconds. The final column includes successful holds only. Full wave data is in [run 1](run-1.csv) and [run 2](run-2.csv). The second run used a fresh JVM after extracting timing and reporting methods with the same workload. Other local activity and database cache state were uncontrolled. Compare paired strategies within each run.

| Run | Seats targeted | Strategy | Responses/s | Holds/s | p50 | p95 | p99 | Winner p50 |
| ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 1 | Pessimistic | 94.63 | 0.95 | 568.18 | 1040.74 | 1173.52 | 54.63 |
| 1 | 1 | Optimistic | 121.89 | 1.22 | 408.49 | 783.27 | 839.54 | 50.80 |
| 1 | 10 | Pessimistic | 220.85 | 22.08 | 274.23 | 534.57 | 617.45 | 82.21 |
| 1 | 10 | Optimistic | 214.30 | 21.43 | 268.15 | 582.03 | 630.99 | 76.39 |
| 1 | 100 | Pessimistic | 182.69 | 182.69 | 308.18 | 620.74 | 699.67 | 308.18 |
| 1 | 100 | Optimistic | 198.97 | 198.97 | 283.53 | 502.43 | 564.41 | 283.53 |
| 2 | 1 | Pessimistic | 125.08 | 1.25 | 436.98 | 769.38 | 837.66 | 41.21 |
| 2 | 1 | Optimistic | 150.87 | 1.51 | 344.72 | 639.58 | 689.49 | 44.90 |
| 2 | 10 | Pessimistic | 305.32 | 30.53 | 191.93 | 324.57 | 344.99 | 54.82 |
| 2 | 10 | Optimistic | 323.82 | 32.38 | 186.86 | 309.37 | 336.95 | 57.17 |
| 2 | 100 | Pessimistic | 211.29 | 211.29 | 261.09 | 472.62 | 533.97 | 261.09 |
| 2 | 100 | Optimistic | 230.35 | 230.35 | 246.29 | 424.33 | 476.73 | 246.29 |

## Explain the trade-off

Imagine two customers asking for A1 when its inventory version is 7.

1. **Pessimistic** uses `SELECT ... FOR UPDATE OF es`. The second transaction waits at the inventory read. After the first hold commits, the second sees the current version and then discovers the live owner. Its tentative changes roll back.
2. **Optimistic** allows both customers to read version 7. The first successful writer advances it to 8. An update conditional on version 7 can wait for that transaction, then affect zero rows and return 409 early. A later request that reads version 8 still has to check the live owner. We do not automatically retry a lost seat.
3. **Both** check eligibility under shared locks, perform guarded writes, and keep the partial unique index on unreleased claims. The database transaction releases locks on commit. The persisted hold remains valid until its deadline or another state transition.

Early rejection is one possible explanation for lower tail latency. These timings do not isolate database wait time or count version mismatches. With ten seats, the strategy with lower p95 changed between runs. For disjoint seats, optimistic achieved about 9% more successful holds per second in both runs.

**Decision.** Keep the existing pessimistic default. Optimistic merits a follow-up with sustained traffic, overlapping multi-seat groups and separate client/server machines before changing the default. The current benchmark evaluates short single-seat bursts and does not measure payment throughput.

## How to reproduce

Use the [local setup](../DEVELOPMENT.md#run-locally) with the Compose PostgreSQL service running and a configured `.env`. Run these commands from the repository root in Windows CMD. The first command creates the isolated database once. Adjust the port and local database user if needed.

```bat
docker compose exec -T postgres createdb -U flashbook flashbook_bench
set "FLASHBOOK_BENCH_DB_URL=jdbc:postgresql://127.0.0.1:5433/flashbook_bench"
mvnw.cmd -B -ntp test -Dtest=BookingBenchmark
```

Look for six `BENCH` lines and one passing test. A skipped test means the URL guard did not match. The test requires the loopback address and database name shown above. Flyway and demo accounts remain in this dedicated database. The harness removes its own temporary users, inventory, holds and receipts.

Each successful run replaces `target/booking-waves.csv` and `target/booking-samples.csv`. Save them before repeating. Samples contain the client number, round, workload, position, mode, status and elapsed nanoseconds. To recalculate p95, filter by seat count and strategy within one run, sort the 800 timings numerically and divide the 760th value by 1,000,000. Averaging the eight wave p95 values would answer a different question.

### Rebuild the README graphs

Run `node benchmarks/render.mjs` from the repository root to regenerate [results.svg](results.svg) from the two checked-in CSVs. This optional step uses Node's standard library. It checks seat counts, status counts and round coverage before rendering. The line chart uses each wave's final response time. The bar chart divides successful holds by the sum of measured wave durations for each run and strategy. The pooled latency percentiles above require the original per-request samples.

## What the benchmark measures

- A single Spring Boot server and a Java HTTP/1.1 client share one JVM on Windows. PostgreSQL 17.12 runs in local Docker. The recorded runs used Java 25.0.4.1, a 10-connection Hikari pool and the demo profile on a random loopback port.
- [BookingBenchmark](../src/test/java/com/flashbook/booking/BookingBenchmark.java) releases 100 virtual threads together. Each customer submits a single-seat `POST /api/v1/bookings` with a distinct idempotency key. Tokens are issued beforehand. The timed operation includes JWT verification, queueing, SQL, commit or rollback, and receiving the full HTTP body. It excludes login, payment, fixture setup and verification.
- For each workload and strategy, two warm-up waves precede eight measured waves. Workload order rotates. The strategies alternate first position between rounds. A test-only selector delegates to the real [SeatClaims](../src/main/java/com/flashbook/booking/SeatClaims.java) after the previous wave completes. The same pool and server stay warm. [BenchmarkInventory](../src/test/java/com/flashbook/booking/BenchmarkInventory.java) restores the same free inventory between waves.
- The run fails on any unexpected status, transport failure, mismatched owner, wrong claim count, duplicate seat or incorrect conflict code. It verifies the persisted booking ID, customer and seat against each HTTP winner before cleanup.
- Each timing starts at the shared release signal, including local client scheduling. A wave ends at its final response. Rates divide total responses or successful holds by the sum of measured wave durations. Percentiles use nearest rank across all responses in that group, including conflicts. These burst rates describe repeated fresh inventory. They cannot predict sustained production capacity.

## PostgreSQL check

Run this separately after the HTTP test in Windows CMD.

```bat
docker compose exec -T postgres psql -U flashbook -d flashbook_bench -X < benchmarks\seat-plans.sql
```

[The SQL exercise](seat-plans.sql) creates 10,000 inventory rows and 5,000 live claims in a transaction, gathers statistics, runs two single-seat probes with `EXPLAIN (ANALYZE, BUFFERS)` and rolls back. PostgreSQL used `inventory_by_seat` for the inventory lookup and `one_claim_per_show_seat` for the active claim lookup. Both probes completed in under 0.1 ms in this unloaded session. Their timings exclude lock contention, client queues and the rest of the transaction. No extra index was added.
