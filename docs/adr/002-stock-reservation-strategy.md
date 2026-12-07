# ADR 002: Preventing overselling with one conditional UPDATE

**Status:** accepted

## Context
Many buyers can try to take the last units of one product at the same moment. A read-then-write ("check stock, then decrement") lets two buyers both see 1 and both take it. Two safe approaches were implemented side by side behind one interface (`StockStrategy`) and are switchable with `INVENTORY_STRATEGY`:

- **Atomic:** `UPDATE stock SET available = available - ? WHERE product_id = ? AND available >= ?`. The database row-locks, re-checks the condition against the latest committed value and either decrements or matches 0 rows.
- **Optimistic:** read `(available, version)`, then `UPDATE ... WHERE version = :seen`; if 0 rows match, someone else changed the row, so re-read and retry (up to 50 times, with random backoff).

A `CHECK (available >= 0)` constraint is a last line of defence under both.

## Decision
Default to **atomic**.

## Evidence
- **Correctness (tested):** with 100 threads racing for 10 units on a real Postgres, both strategies give exactly 10 winners, 90 turned away and stock exactly 0 (`ConcurrencyTestBase`, run once per strategy). Under load, all invariant checks passed for both strategies at 30 and 80 orders/s (see `load-tests/results/README.md`).
- **Performance (measured, one laptop, one hot product, 50 ms mock bank):** the strategies are indistinguishable up to about 150 orders/s (p95 70-80 ms for both). At 250 orders/s optimistic saturates, delivering about 190 orders/s with a p95 of 4.2 s, while atomic delivers 250/s with a p95 of 85 ms. Atomic's own ceiling on this machine is about 300 orders/s. Details and caveats: `load-tests/results/README.md`. An earlier, unreliable set of runs (the machine was sleeping) had been inconclusive; these supersede it.

## Why atomic anyway
- Same safety with one statement and no retry loop; there is no "retries exhausted" failure mode, which the optimistic version has by construction.
- On a single hot row the database serialises writers either way; optimistic locking only wins when conflicts are rare, and a flash sale on one product is the opposite case.
- Optimistic retries consume connections and CPU in proportion to contention, which is the wrong direction under a spike.

## Consequences
- A very hot product still serialises on one row. Past that, shard the counter, or reserve in Redis (`DECR` with a TTL) and reconcile to the database.
- Reservations are holds with a TTL (5 minutes): units held by an order that never finished return to stock automatically.
