# Design

High-level design of the order platform: what each part owns, how a request flows, what happens when things fail, and where the limits are. The reasoning behind individual choices is in [adr/](adr/); the animations in [animations/](animations/index.html) show the hard parts step by step.

## 1. Shape of the system

```
Client
  |
API Gateway :8000   JWT check - role rules - Redis token-bucket rate limit - X-Request-Id
  |        |            \
Auth Svc  Order Svc ---- (Kafka: order-events) ---> Notification Svc
:8090     :8080  \                                    (idempotent consumer, DLT)
  |         |     \-- REST + Resilience4j -->  Inventory Svc :8081
  |         |     \-- REST + Resilience4j -->  Payment Svc   :8082 (mock bank)
 auth DB  orders DB                              inventory DB / payments DB / notifications DB
                 (one Postgres instance, one database per service) | Redis (rate limits)
```

| Service | Owns | Notable behaviour |
|---|---|---|
| Gateway | nothing (stateless) | Validates tokens, rate-limits, routes. Per-user limit for logged-in traffic, per-IP for login. |
| Auth | users, roles per app, refresh tokens, signing key | RS256 JWTs + JWKS, single-use refresh tokens with theft detection. |
| Order | orders, saga log, outbox, product catalogue | Saga orchestrator, recovery job, cancel/refund policy, ownership checks. |
| Inventory | stock, reservations | Cannot oversell (two strategies); reservations expire after a TTL. |
| Payment | charges, refunds, idempotency keys | Two guards against double charge; mock bank fails/declines/hangs on demand. |
| Notification | processed events, notifications | De-duplicates on `eventId`; retries then dead-letters bad messages. |
| Console (nginx, :8088) | nothing | One static page for demos. Forwards `/api/*` to the gateway (same origin, so no CORS); the browser never talks to a service directly. Tokens are kept in memory only. |
| Support Agent | conversations, audit log, approval queue, policy passages | A language model proposes tool calls; code validates, authorises and audits every one. Calls the Order API with the customer's own token. See section 9. |

The Support Agent (:8085, `agent` database) sits beside Order and reaches the rest of the system only through the Order service's public API, as the logged-in customer. The gateway routes `/api/agent/**` to it.

The platform is one Postgres *instance* with a separate *database* per service. Services never read each other's tables. (A real deployment would use separate instances; one is used here to fit a 16 GB laptop.)

## 2. Placing an order

1. `POST /api/orders` reaches the gateway, which verifies the JWT and rate-limits the user.
2. Order service re-verifies the token, prices the items from its own catalogue, saves the order as `PENDING`.
3. **Saga** (see ADR 001): reserve stock → charge payment (`Idempotency-Key: pay-<orderId>`) → commit stock → `CONFIRMED`. The status change and an `OrderConfirmed` outbox row are one transaction.
4. The outbox publisher sends the event to Kafka; the Notification service records one notification per distinct event.
5. Response: `201 CONFIRMED`, `409 FAILED` (with a reason such as `OUT_OF_STOCK:p-5` or `PAYMENT_DECLINED`), or `202` while the saga is still settling.

A client may send its own `Idempotency-Key` on `POST /orders`; a retry returns the same order.

### The saga as a table (what the code in `SagaOrchestrator` really does)

| # | Step | Undo (compensation) | Type | Idempotency key |
|---|---|---|---|---|
| T1 | Save the order as `PENDING` (local transaction in the Order database) | mark `FAILED` | compensatable | the client's `Idempotency-Key`, else a fresh order id |
| T2 | Reserve stock in Inventory (all items or none, with a TTL hold) | release the hold | compensatable | `orderId` (one reservation per order) |
| T3 | Charge payment | refund ("void") with key `void-<orderId>` | **pivot**: after this, money has moved | `pay-<orderId>` (plus `order_id` as Payment's primary key) |
| T4 | Make the stock hold permanent | none; **retriable** (the hold has a TTL, and the saga re-runs until it sticks) | retriable | `orderId` |
| T5 | Mark `CONFIRMED` and write the `OrderConfirmed` outbox row in one transaction | none; retriable | retriable | the guarded `UPDATE ... WHERE status = 'PENDING'` |
| T6 | Notify the customer (Notification service, from Kafka via the outbox) | none; cannot be unsent | retriable, **always last** | `eventId` (the consumer's primary key) |

Rules this follows: steps that cannot be undone go **after** the pivot; every step is safe to run twice, so crash recovery is simply "run the saga again"; a compensation that cannot complete is not abandoned: the order parks in `COMPENSATION_PENDING` and the recovery job retries it ([ADR 007](adr/007-compensation-pending-state.md)).

Two differences from the textbook version of this table, deliberately: the order is created *before* the saga rather than as a saga step with its own compensation, and "cancel" after confirmation is a separate operation (refund with key `cancel-<orderId>`, plus restock), not part of the placement saga.

## 3. State machine of an order

```
PENDING --> CONFIRMED --> SHIPPED --> DELIVERED --> REFUNDED (full refund)
   |            |
   |            +--> CANCELLED (refund + restock; completed by recovery if a dependency was down)
   +--> FAILED
   +--> COMPENSATION_PENDING --> FAILED   (money state unknown; recovery resolves it)
```
Every transition is a guarded `UPDATE ... WHERE status = <expected>`, so concurrent actors (customer cancel vs warehouse ship, inline saga vs recovery job) cannot both win.

## 4. What happens when something is down

| Failure | What the system does |
|---|---|
| Item out of stock | Reserve is all-or-nothing and fails first; payment is never contacted; `FAILED OUT_OF_STOCK`. |
| Card declined | Release stock; no refund (no money moved); `FAILED PAYMENT_DECLINED`. |
| Bank error / hang | Retries with backoff (same idempotency key), then check "was it charged?", release, `FAILED PAYMENT_UNAVAILABLE`. |
| Payment service dead | Cannot even check the charge: `COMPENSATION_PENDING`, `202` to the customer; recovery finishes the rollback when Payment returns. |
| Inventory commit fails after payment | Order stays `PENDING`; recovery re-runs the whole saga (all steps idempotent). |
| Order service crashes mid-saga | Same: recovery re-drives; stock holds also expire on a TTL as a last resort. |
| Cancel while Payment is down | Order is cancelled immediately; refund + restock are owed and completed by recovery. |
| Kafka down | Orders still confirm; events wait in the outbox and drain in order afterwards. |
| Duplicate Kafka delivery | Consumer's primary key on `eventId` makes it a no-op. |
| Poison message | Retried 3 times, then parked on `order-events.DLT`; the consumer carries on. |
| Redis down | Gateway rate limiting stops enforcing (fail-open); authentication is unaffected. |
| A backend service is down or too slow | Gateway answers `503` with `Retry-After` (could not connect, nothing was applied) or `504` (connected, outcome unknown), not a bare `500`. |

## 5. Consistency model
Within a service: ACID. Across services: **eventual consistency through compensation**. At any instant the system may be mid-saga (stock held but not committed, money taken but order `PENDING`), but every such state is recoverable and is resolved by re-running idempotent steps. Invariants checked after each load-test run (`scripts/verify-invariants.sh`, 7,449 orders across five runs, all passing): no order charged twice, stock never negative, stock exactly equal to initial minus confirmed units, money kept equals confirmed orders.

## 6. Security model
- The per-IP limit (login) keys on the connection's real address and ignores `X-Forwarded-For`, which any client can forge ([RateLimitKeysTest](../services/gateway/src/test/java/com/platform/gateway/RateLimitKeysTest.java)).
- Identity comes **only** from the verified token (`sub`, `roles`). It is never read from a request body.
- Another user's order returns `404`, not `403`, so ids cannot be probed.
- Admin endpoints need `ROLE_ADMIN`, checked at the gateway and again in the Order service.
- Refund/cancel policy (status, return window, amount cap) is enforced in service code, not by prompts. The support agent (section 9) acts through these same APIs with the *user's own token*, so a fully jailbroken agent still cannot touch another customer's order.

## 7. Where it would break first, and what to do
- **Inventory hot row:** every order for one popular product serialises on one row. Atomic `UPDATE` handles it well; beyond that, shard the counter or reserve in Redis and reconcile.
- **Synchronous saga latency** is the sum of three downstream calls and the customer waits for it. Making placement asynchronous (accept `202`, notify on completion) would trade immediacy for headroom.
- **Single Postgres instance and single Kafka broker** are single points of failure here by design.
- **Outbox polling** adds ~200 ms and constant light load; CDC (Debezium) is the scalable version.
- **Idempotency and outbox tables grow** without bound; they need retention jobs.

## 8. Not built (be precise about this)
- No separate User/Catalog services: users live in the Auth service; the catalogue is a table inside the Order service.
- Token-based auth only, not OIDC/SSO.
- Tests run against the Docker Compose Postgres, not Testcontainers.
- Performance numbers come from one laptop running everything; treat them as a floor (see `load-tests/results/README.md`).
- Observability is Prometheus-format metrics on every service (`/actuator/prometheus`), one provisioned Grafana dashboard (`observability/`), and a request id through the gateway. There is no distributed tracing and no alerting.
- The agent does not run multi-step plans as a saga with compensations (ADR 008: cancel and refund have no undo, and apply to different order states).
- Policy retrieval is keyword search (Postgres full-text), not embeddings: no embedding model is installed. It is weak on paraphrases (see `evals/README.md`).
- The agent has been evaluated with the rule-based bot; a language-model run needs a local model (Ollama) that is not installed yet. See `evals/README.md` for what has and has not been measured.

## 9. The support agent
A customer types a request. A language model, if one is available, turns it into a **tool call**; the agent service then decides whether to run it. The model never touches data directly. ([ADR 008](adr/008-agent-guardrails-in-code.md), [animation 7](animations/7-agent-guardrails.html).)

```
customer message
   -> model proposes   cancelOrder / requestRefund / getOrder / listMyOrders / searchPolicy   (+ arguments)
   -> Args             validate: ids match ^[A-Za-z0-9_-]{1,64}$, amounts are sane numbers
   -> named by customer cancel/refund only on an order id the customer wrote in this conversation
   -> ownership        order fetched WITH THE CUSTOMER'S TOKEN (404 if not theirs) + customerId == token subject
   -> RefundPolicy     delivered? inside 30 days? <= order total? > limit -> approval queue instead of paying (a full refund's amount is computed by code)
   -> Order service    the real cancel / refund, same idempotency and rules as the app
   -> audit_log        every attempt, allowed or refused;  result goes back to the model
```

- **Limits:** 6 model-and-tool rounds per message, 20 tool calls per conversation (counted in the database), `dryRun` mode that changes nothing.
- **Human approval:** refunds above the limit are stored in `approval` and **not executed**. An admin approves (the refund then runs with the admin's token and key `approval-<id>`) or rejects. Ten simultaneous approvals pay once.
- **One source for numbers:** `policies/policy-config.yaml` feeds the code and fills `{{placeholders}}` in the policy documents when they are indexed. An unknown placeholder fails startup.
- **Policy search:** documents are split by heading and searched with Postgres full-text search (headings weighted above body text). Top three passages go back to the model.
- **Models:** `LlmClient` interface; chain `ollama -> scripted`. `scripted` is a keyword-driven rule-based bot: the always-available last resort and the baseline for the rules-bot-versus-agent comparison. It uses the same tools and the same guards.
- **What the guards are tested against:** `AgentGuardrailsIT` replaces the model with one that behaves as badly as possible (other users' orders, path injection, over-limit refunds, unknown tools, endless loops) and asserts what the Order service received.
