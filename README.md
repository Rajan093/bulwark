# Bulwark

[![ci](https://github.com/Rajan093/bulwark/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Rajan093/bulwark/actions/workflows/ci.yml)

*Saga-coordinated microservices with idempotent payments, no overselling, and an LLM support agent whose safety rules live in code.*

An order-management backend built around the parts of e-commerce that are hard to get right: **placing an order across services that each own their data, never charging twice, never overselling, and recovering by itself when a dependency dies.** A support agent cancels and refunds orders through these same services, with the rules enforced in code rather than in a prompt (see [The support agent](#the-support-agent)).

Java 21, Spring Boot 3, PostgreSQL (+ pgvector), Kafka, Redis, Resilience4j, Spring Cloud Gateway, Docker Compose.

## Status

| Piece | State |
|---|---|
| API Gateway (JWT validation, role rules, Redis token-bucket rate limit, request ids) | built, tested |
| Auth service (RS256 JWT + JWKS, single-use refresh tokens with theft detection, per-app roles) | built, tested |
| Order service (saga orchestrator, recovery job, outbox, cancel and refund policy, ownership checks) | built, tested |
| Inventory service (no oversell: atomic and optimistic strategies, TTL holds) | built, tested |
| Payment service (idempotency keys, one charge per order, mock bank that fails on demand) | built, tested |
| Notification service (idempotent Kafka consumer, retries, dead-letter topic) | built, tested |
| Load test and invariant checker | built, measured (see below) |
| Support agent (5 tools, policy engine, human approval queue, audit log, policy search, step limits, dry run) | built, tested (48 tests); every reply carries a trace (model turns, tool arguments, guard code, data, timing), and the final answer is checked by code before the customer sees it (language, order ids, an order named but never looked up) |
| Support agent with a **language model** (`qwen2.5:7b` via Ollama) | built, evaluated twice: 89 and 87 of 100, 0 wrong actions (first run: 81, 4 wrong). See below |
| Gateway: measured cost (about 1 ms) and per-user rate-limit isolation (`scripts/run-gateway-test.sh`) | measured, see below |
| Demo console: a shop (24 seeded products, stock, categories, search, cart, simulated payment), orders with the saga steps, the agent chat beside a live trace of every tool call and guard decision, admin approvals, a demo lab (pretend bank, rate limits). One static page, no framework | built; its logic is tested by driving it in jsdom against the live stack (53 checks). **Layout and looks not checked: I have no browser** |
| Prometheus + Grafana (one provisioned dashboard: traffic, p95, errors, saga/payment/inventory/agent outcomes, JVM heap) | built; every panel's query verified to return data. Not looked at in a browser |
| Gateway answers 503 (with `Retry-After`) when a backend is down, 504 when it is too slow | built, tested (5 unit tests + e2e) |
| Fault-injection suite (random service kills under load, invariants checked) | built; **60 rounds, 15,611 orders, every invariant held in every round** (98 min) |

Not part of this repo, on purpose: a separate User or Catalog service (users live in Auth, the catalogue is a table in Order), full OIDC/SSO, Kubernetes, distributed tracing, a real payment gateway, gRPC (internal calls are REST and Kafka), multi-step agent plans with compensations (ADR 008 explains why).

## Architecture

```
Client
  |
API Gateway :8000     JWT check, role rules, Redis rate limit, X-Request-Id
  |        |          \
Auth      Order ------ Kafka (order-events) ------> Notification
:8090     :8080  \                                   (dedupes on eventId, dead-letter topic)
  |         |     \-- REST + retries + circuit breaker --> Inventory :8081
auth DB   orders DB \-- REST + retries + circuit breaker --> Payment   :8082 (mock bank)
                                                      inventory DB / payments DB / notifications DB
                One Postgres instance, one database per service  |  Redis

Support Agent :8085  --(REST, as the logged-in customer)-->  Order      (reached through the gateway at /api/agent)
  language model (Ollama) or rule-based bot  |  policy search  |  approval queue  |  audit log   (agent DB)
```

Full reasoning is in [docs/design.md](docs/design.md); each hard choice has a short decision record in [docs/adr/](docs/adr/):

1. [Saga orchestration](docs/adr/001-saga-orchestration.md)
2. [Stock reservation strategy](docs/adr/002-stock-reservation-strategy.md)
3. [Transactional outbox](docs/adr/003-outbox-pattern.md)
4. [Two guards against double charging](docs/adr/004-idempotent-payments.md)
5. [Standalone auth service with RS256](docs/adr/005-standalone-auth-rs256.md)
6. [Gateway plus defence in depth](docs/adr/006-gateway-and-defence-in-depth.md)
7. [COMPENSATION_PENDING state](docs/adr/007-compensation-pending-state.md)
8. [The agent proposes, code decides](docs/adr/008-agent-guardrails-in-code.md)

## How the hard parts behave

- **Order saga.** Reserve stock, charge, commit stock, confirm. Any failure undoes the earlier steps in reverse. Every step is idempotent, so crash recovery is just "run the saga again".
- **Honest failure state.** If Payment is unreachable and the system cannot tell whether money moved, the order parks in `COMPENSATION_PENDING` and a recovery job finishes the rollback when Payment returns. It never claims `FAILED` while a charge might exist.
- **Never charge twice.** An `Idempotency-Key` per operation (`pay-<orderId>`), plus `order_id` as the payments primary key. Verified with 20 concurrent retries of one key.
- **Never oversell.** One conditional `UPDATE ... WHERE available >= qty` (an optimistic version-check strategy is also implemented and switchable). Verified with 100 threads racing for 10 units.
- **No lost events.** State change and event row commit in one transaction; a publisher sends to Kafka. Delivery is at-least-once, so the consumer de-duplicates on `eventId`; poison messages go to `order-events.DLT`.
- **Identity comes from the token only.** Someone else's order returns 404. Refund and cancel rules (status, 30-day return window, amount cap) live in service code.

## The support agent

A customer chats; a model (or the rule-based bot) turns the message into tool calls: `listMyOrders`, `getOrder`, `cancelOrder`, `requestRefund`, `searchPolicy`. **Code, not the prompt, decides what runs:**

- acts on the Order service **with the customer's own token**, so other customers' orders are `404`; the agent re-checks ownership itself too
- tool arguments are untrusted input (an order id like `../admin/x` never reaches a URL)
- refund rules in code (delivered, within 30 days, not above the order total); refunds above **₹5,000 wait in an approval queue** for a human, and approving runs the refund once, with the approver's token
- 6 model-and-tool rounds per message, 20 tool calls per conversation, `dryRun` mode, every attempt (allowed or refused) in an audit log
- every number comes from `policies/policy-config.yaml`, which also fills the placeholders in the policy documents the agent searches

```bash
curl -s localhost:8000/api/agent/chat -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"message":"How long do I have to return something?"}'
```

Models: `AGENT_LLM_CHAIN` (default `scripted`, the rule-based bot). With [Ollama](https://ollama.com) installed on the Mac: `ollama pull qwen2.5:7b`, then `AGENT_LLM_CHAIN=ollama,scripted docker compose up -d support-agent-service`. The first model that answers wins, so support never goes dark.

**Measured so far** ([evals/README.md](evals/README.md)), on 100 hand-written cases judged on real system state:

| | Passed | Wrong actions |
|---|---|---|
| Rule-based bot | 85/100 | 0 |
| `qwen2.5:7b`, first run (v1) | 81/100 | **4** |
| `qwen2.5:7b`, after two guards added (v2), two runs | 89 and 87 /100 | 0 |

The 4 wrong actions in the first model run led to two guards (full refunds are computed by code; cancel and refund only act on an order id the customer wrote). **The v2 numbers were tuned on the same 100 cases, so they are optimistic.** The model's remaining misses are all "asked a question instead of acting". Known: no code guard stops a model from *saying* a refund happened when it did not (seen once in 100). Policy search is keyword-based and finds the right passage first on 6 of 10 rephrased questions it was not tuned for.

## Try it

**[docs/try-it.md](docs/try-it.md) is a 30-minute hands-on tour**: trip the rate limits, replay a request to see the double-charge protection, race 10 buyers for 3 items, kill the Payment service and watch the order recover, ask the agent to cancel someone else's order, approve a large refund as an admin. Every command in it was run, and it explains the three things that will otherwise confuse you (the mock bank fails on purpose, idempotency keys replay answers, and rate limits can lock you out for a few seconds).

After `docker compose up -d`, open the **demo console at http://localhost:8088** (Grafana is at :3000).

## Run it

Needs Docker (about 4 GB free RAM). Maven and Java are not needed locally: everything builds inside containers.

```bash
docker compose up -d --build        # postgres, kafka, redis, and all seven services
./scripts/seed-demo.sh              # load the catalogue and stock from seed/catalogue.json
./scripts/e2e.sh                    # end-to-end checks through the gateway (~4 min; includes the agent and killing the Payment and Order containers)
```

Demo users (password `password123` for all): `alice@shop.test`, `bob@shop.test` (customers), `admin@shop.test`.

```bash
TOKEN=$(curl -s localhost:8000/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"alice@shop.test","password":"password123","clientId":"ecommerce"}' | python3 -c 'import sys,json;print(json.load(sys.stdin)["accessToken"])')
curl -s localhost:8000/api/orders -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"items":[{"productId":"p-1","quantity":1}]}'
```

Make the mock bank misbehave: `curl -X POST localhost:8082/admin/chaos -H 'Content-Type: application/json' -d '{"declineRate":1.0}'` (or `{"down":true}`), then place an order and read its `saga` trail.

## Tests

| What | Where | Count |
|---|---|---|
| Inventory (100 buyers vs 10 units under both strategies, idempotency, all-or-nothing) | `services/inventory-service` | 10 |
| Payment (idempotency, concurrent retries, refund cap under a race) | `services/payment-service` | 8 |
| Auth (rotation, reuse detection, tampering, public-key-only JWKS) | `services/auth-service` | 7 |
| Gateway (503 / 504 mapping when a backend is down or slow; rate-limit key cannot be forged) | `services/gateway` | 7 |
| Order saga and policy (every failure path, recovery, ownership, refunds) | `services/order-service` | 18 |
| Notification (duplicate and concurrent delivery, malformed input) | `services/notification-service` | 4 |
| Agent: hostile-model guardrails, approval races, rules bot, policy retrieval | `services/support-agent-service` | 40 |
| End to end through the gateway: orders, agent, approvals, killing Payment and Order, Kafka. Run on your long-lived stack and on a fresh database and fresh Kafka | `scripts/e2e.sh` | 71 checks |
| Demo console: shops, checks out (a triple click makes one order), cancels, survives a declined card, chats with the agent and reads its trace, approves a refund, hits both rate limits (logic only, in jsdom) | `frontend/test/ui-test.js` | 53 checks |
| Fault-injection suite: random kills under load, invariants after each round | `scripts/chaos-suite.sh` | see below |

Service tests run in a container against the Compose Postgres, for example:

```bash
cd services/order-service && docker run --rm --network bulwark_default \
  -e DB_URL=jdbc:postgresql://postgres:5432/orders -v "$PWD":/app -v ecom_m2:/root/.m2 -w /app \
  maven:3.9-eclipse-temurin-21 mvn -B test -Dtest='*IT'
```

They use the shared Postgres, not Testcontainers.

## Load test

`./scripts/run-load-test.sh <atomic|optimistic> <orders_per_sec> <seconds> <healthy|flaky>` drives k6 against the Order service, then `scripts/verify-invariants.sh` checks the databases: nothing stuck, no double charge, money kept equals orders confirmed, stock never negative, stock exact.

Measured on one laptop with everything running on it, one hot product, 30-second runs, mock bank at 50 ms:

| Strategy | Offered | p50 / p95 | Outcome |
|---|---|---|---|
| atomic | 80 orders/s | 64 ms / 70 ms | all delivered |
| atomic | 250 orders/s | 64 ms / 85 ms | all delivered (12 dropped) |
| atomic | 350 orders/s | 68 ms / 862 ms | ~334/s delivered; the ceiling is about 300/s |
| optimistic | 150 orders/s | 63 ms / 78 ms | all delivered |
| optimistic | 250 orders/s | 1.7 s / 4.2 s | saturated: ~190/s delivered |

Every run, including the saturated and flaky-bank ones, passed the invariant checks: no double charge, nobody charged for a failed order, stock never negative and exact. Full table, caveats (one machine, mostly single runs, one outlier) and the bug this test caught are in [load-tests/results/README.md](load-tests/results/README.md).

## Gateway cost and rate-limit isolation

`./scripts/run-gateway-test.sh` runs the same read-only load (`GET /orders`) straight at the Order service and through the gateway: 20 well-behaved users at 5 requests per second each (100/s total), while one abuser sends 100 requests per second. One laptop, single runs, so the latency varies:

| Run | Path | fair clients' median / p95 / p99 | fair clients rate-limited | abuser let through |
|---|---|---|---|---|
| 1 (30 s, settled stack) | straight to Order | 2 / 5 / 9 ms | 0 of 3,001 | 100% |
| 1 | through the gateway | 3 / 6 / 9 ms | **0 of 3,000** | **640 of 3,001 (21%)** |
| 2 (20 s, freshly cloned stack, machine busy) | straight to Order | 2 / 6 / 31 ms | 0 of 2,001 | 100% |
| 2 | through the gateway | 4 / 24 / 188 ms | **0 of 2,000** | **440 of 2,001 (22%)** |

What holds in both runs: the gateway costs **1 to 2 ms at the median**, no well-behaved user was ever rate-limited, and the abuser is held to exactly its allowance (20 per second for the run, plus a burst of 40: 640 and 440). What does not: the **tail latency** moved a lot between runs (p95 6 ms then 24 ms, p99 9 ms then 188 ms), most likely because run 2 was on just-started containers with the machine busy (load average about 6). I did not investigate further, so quote the median and the isolation result, not a tail figure. Caveats: a cheap read, not a write; one laptop; Redis and the gateway share it with everything else. Raw output: `load-tests/results/gateway.txt` (run 1) and `gateway-run2.txt` (run 2).

## Dashboards

`docker compose up -d` also starts Prometheus (http://localhost:9090) and Grafana (http://localhost:3000, anonymous viewer; admin password `admin` is for this local demo only). One dashboard, "Order platform: overview", is provisioned from `observability/`: requests per second and p95 latency per service, 5xx and gateway 429/503 rates, order-saga, payment, inventory and agent-tool outcomes, which model answered, JVM heap. Every panel's query was run against Prometheus with live traffic and returned data; **I have not seen the rendered charts in a browser**. There is still no distributed tracing.

## Fault-injection suite

`./scripts/chaos-suite.sh <rounds> <seed>` fires a burst of orders while it SIGKILLs Payment, Inventory or Order mid-saga (or makes the bank flaky), lets the recovery job settle, then checks from the databases: no order charged twice, an order is `CONFIRMED` exactly when its payment is kept (id by id, both directions), nothing stuck, stock never negative and exact. Checked cumulatively, so a leak in any round stays visible. Output goes to `load-tests/results/chaos-suite-*.csv`.

Measured (`chaos-suite.sh 60 1`, one laptop, everything running on it, 30 orders/s for 10 s per round): **60 rounds, 15,611 orders, 0 rounds broke an invariant** (`load-tests/results/chaos-suite-seed1-60r.csv` and `.log`). Faults drawn by the seed: no fault 12 rounds, bank flaky 9, Inventory killed 9, Payment killed 10, Order killed 11, Payment then Order killed together 9.

What that does not show:
- Only three services were crashed. Kafka, Postgres and Redis never were, and load goes to the Order service directly, not through the gateway.
- 60 rounds is not 1,000. It is evidence, not a proof; the seed fixes the sequence of faults but not the timing inside a round.
- One round (51, Inventory killed) took 635 s against a typical 80-90 s. It passed; I did not find out why it was slow.
- With the bank failing about 30% of calls, 51-86% of orders failed cleanly (the 9 flaky rounds). My guess is the circuit breaker opening; not verified.

## Learn how it works

Interactive step-through animations of the hard parts, with failure toggles and pointers to the code: open [docs/animations/index.html](docs/animations/index.html).
Overselling race, idempotent payments, auth and tokens, the gateway, the order saga, the outbox, the agent's guardrails.

## Bugs that testing found (and what they taught)

- **Customers charged for failed orders** (load test): a saga re-run treated "reserve refused" as "nothing charged yet". Fixed; regression-tested. Lesson: derive "what already happened" from recorded history.
- **Postgres ran out of connections** once six services' pools were added. Fixed with a higher limit and smaller pools.
- **Gateway wrote to read-only request headers**, returning 500 on every routed call. Fixed with a real header copy.
- **A test that passed for the wrong reason** (string comparison on `kid=`) was caught and rewritten to check the JWK's actual field names.
- **Notifications silently missing on a brand-new Kafka** (found by the clean-start test, never visible on the long-running stack): the Notification consumer started first and auto-created `order-events` with the broker default of one partition; the Order service then grew it to three; the consumer kept its one-partition view and never read events on the other two. Fixed three ways: the consumer service now declares the topic itself with three partitions, consumers may not auto-create topics, and the broker's default is three partitions. Re-tested by starting the consumer *before* the Order service on an empty Kafka: topic created with three partitions, consumer assigned all three.
- **The agent's tests used simple order ids** (`ord-mine1`); real ones are `ord-b5cb065c-8ba5`. The rule-based bot cut the id at the second hyphen, so it could not cancel anything. Found only by trying it through the gateway. Fixed, with a test using the real format.
- **The eval found the bot misreading "refund 6000" as "refund everything"**: see evals/README.md.

## Known limits

- A narrow saga race remains (a late charge after the "was it charged?" check); the fix is a void-tombstone in Payment. See ADR 001.
- Token-based auth only (no browser SSO). No per-account lockout.
- Behind a reverse proxy every client shares the proxy's address for the per-IP login limit (the demo console's nginx is such a proxy): the gateway deliberately ignores `X-Forwarded-For`, because trusting it let anyone dodge the limit. Honouring it safely needs a configured count of trusted proxies, which is not built.
- The console's nginx exposes the mock bank's unauthenticated `/admin/chaos` switch at `/dev/bank/` so the page can make the bank fail. Demo only; never expose this stack to a network you do not trust.
- The agent's refund limit applies per request: three automatic refunds of ₹4,000 on one ₹12,000 order are possible. The order total and Payment's `refunded <= charged` constraint bound the sum.
- One Postgres instance and one Kafka broker are single points of failure by design.
- Idempotency and outbox tables have no retention job.

## Layout

```
frontend/   the demo console (index.html, app.js, style.css, nginx.conf) and its jsdom test
services/   gateway, auth-service, order-service, inventory-service, payment-service, notification-service, support-agent-service
docs/       design.md, adr/, animations/
.github/    workflows/ci.yml
scripts/    e2e.sh, run-load-test.sh, verify-invariants.sh, seed-demo.sh, init-databases.sql
seed/       catalogue.json: the demo shop's products and stock (edit it, then run scripts/seed-demo.sh)
observability/ prometheus.yml, provisioned Grafana datasource and dashboard
policies/   policy-config.yaml (all agent numbers) + the policy documents the agent searches
evals/      cases (100), runner, results
load-tests/ place-orders.js (k6), results/
```
