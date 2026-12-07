# Load-test results

Measured on one laptop (Apple M1 Pro, 16 GB) running **everything** on it: k6, the gateway-less Order path, all services, Postgres, Kafka and Redis, in Docker with 384-448 MB per service.
Workload: customers placing orders for ONE hot product (maximum stock-row contention), 30 s per run, constant arrival rate (open model).
Mock bank: 50 ms latency, 5% of cards declined ("healthy"); "flaky" adds 5% bank errors and 3% bank hangs of 3 s.
Latency is the full `POST /orders` saga: reserve stock, charge, commit stock, confirm. Test command: `./scripts/run-load-test.sh <atomic|optimistic> <rate> 30 <healthy|flaky>`.

## Results, healthy bank

| Strategy | Offered orders/s | Delivered orders/s | p50 | p95 | p99 | Offered but dropped |
|---|---|---|---|---|---|---|
| atomic | 30 | 30 | 69 ms | 77 ms | 104 ms | 0 |
| atomic | 80 (2 runs) | 80 | 64 ms | 70 ms (1 run: 1,658 ms, see below) | 103 ms | 0 |
| atomic | 150 | 149 | 63 ms | 103 ms | 660 ms | 32 |
| atomic | 250 | 250 | 64 ms | 85 ms | 186 ms | 12 |
| atomic | 350 | 334 | 68 ms | 862 ms | 2,120 ms | 474 |
| optimistic | 30 | 30 | 69 ms | 79 ms | 104 ms | 0 |
| optimistic | 80 (2 runs) | 80 | 64 ms | 69-72 ms | ~102 ms | 0 |
| optimistic | 150 | 150 | 63 ms | 78 ms | 113 ms | 0 |
| optimistic | 250 | 191 | 1,712 ms | 4,236 ms | 5,243 ms | 1,771 |

- **Both strategies are indistinguishable up to ~150 orders/s**, where the 50 ms bank call, not the stock row, dominates.
- **At 250 orders/s the optimistic strategy saturates** (about 190 orders/s delivered, multi-second latency) while atomic still delivers 250/s with a p95 of 85 ms. Under heavy contention on one row, optimistic retries burn connections and CPU. This is the measured basis for ADR 002.
- **Atomic's ceiling on this machine is roughly 300 orders/s**: at 350 offered it delivered about 334/s with a p95 of 862 ms.

## Results, flaky bank (atomic, 80 orders/s)
p50 63 ms, p95 317 ms, p99 3,476 ms (the p99 is requests that hit a 3 s bank hang and were retried). 2,270 confirmed, 127 declined, 3 briefly settling that recovery then resolved. Bank errors are absorbed by retries and the circuit breaker; nothing was lost or double-charged.

## Correctness (every run, checked against the databases)
`scripts/verify-invariants.sh` passed on **every run above, including the saturated and flaky ones**: no order stuck in `PENDING`/`COMPENSATION_PENDING`, no order charged twice, payments kept == orders confirmed, stock never negative, stock exact (initial - sold == available, plus any units still on hold awaiting TTL expiry).

## Caveats (read before quoting any number)
- One machine, load generator and services competing for the same CPU; numbers are a floor for the design, not a statement about production hardware.
- Each configuration was run once, except 80 orders/s (twice per strategy) after one outlier: an atomic 80/s run showed p95 1,658 ms against 70 ms in the repeat. Run-to-run variance at high load is real, so quote ranges and the run count.
- Single hot product, mock bank with fixed latency, 30-second runs; no gateway in the path (its per-user rate limit would throttle the test).
- Earlier runs on battery power were corrupted by macOS sleep (requests frozen ~15 minutes) and were discarded; all numbers above are from runs where the machine stayed awake.

## A bug this load test found
In an 80 orders/s run, 72 orders ended `FAILED` while their customers were still charged.
Cause: the inventory circuit breaker opened, so a paid order waited in `PENDING`; Inventory's 5-minute hold then expired; the recovery job re-ran the saga, the re-run's reserve was refused, and the saga treated a refused reserve as "nothing was charged yet". Fix: on a re-run (or if a charge was ever attempted) a refused reserve now goes through the same compensation path that refunds the customer. Regression tests: `OrderSagaIT.reRunWhoseReserveIsRefused_afterTheCustomerWasAlreadyCharged_refundsThem` and `firstRunRefusedReserve_doesNotBotherPayment`.

## Through the gateway (added later)
The runs above bypass the gateway on purpose (its per-user limit would throttle them). `scripts/run-gateway-test.sh` measures the gateway separately: same read load straight to Order and via the gateway, 20 fair users (5 req/s each) plus one abuser (100 req/s), 30 s each.

Result, run 1 (30 s): fair clients median 2 -> 3 ms, p95 5 -> 6 ms, p99 9 -> 9 ms, 0 rate-limited out of 3,000; the abuser got 640 of 3,001 through, which is the configured 20 per second plus the burst of 40. Run 2 (20 s, from a fresh clone, machine busy): median 2 -> 4 ms, p95 6 -> 24 ms, p99 31 -> 188 ms, 0 rate-limited out of 2,000; abuser 440 of 2,001 (again exactly the allowance). Quote the median and the isolation result; the tail latency is not stable between runs. Single runs, cheap read, one laptop. `gateway.txt` is run 1, `gateway-run2.txt` is run 2.
