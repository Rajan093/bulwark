# ADR 001: Order placement as an orchestrated saga

**Status:** accepted

## Context
Placing an order changes three things owned by three services with three databases: stock (Inventory), money (Payment) and the order itself (Order). There is no transaction that spans them, so "all or nothing" has to be built from explicit steps and explicit undo steps.

## Decision
The Order service **orchestrates**: it calls reserve → charge → commit in order and decides the compensation when a step fails (`saga/SagaOrchestrator.java`). Compensations are the inverse of each step: release stock, refund-if-charged.

Every step is **idempotent** (reserve per order id, charge per `pay-<orderId>` key, commit, release), so recovering from a crash is "run the saga again". There is no separate recovery code path to get wrong (`RecoveryJob.java`).

## Alternatives considered
- **Choreography** (services react to each other's events, no central driver). Fewer direct calls, but the order flow is spread across services and hard to follow, test or explain. Failure handling becomes a distributed puzzle.
- **Two-phase commit.** Needs every participant to support a prepare/commit protocol and blocks on a coordinator failure. Not offered by REST services or Kafka.

## Consequences
- The flow is readable in one class and testable with every failure injected (`OrderSagaIT`).
- Order service is a coordinator and a single point of logic; it is stateless and replicas can share the work (`FOR UPDATE SKIP LOCKED`).
- The customer-facing request waits for the saga, so latency is the sum of three calls (see load results).
- **A bug found by load testing:** on a *re-run* of the saga, a refused reserve was treated as "nothing charged yet" and the order was failed without refunding a customer who had already paid (72 orders in one 80 orders/s run). Fixed: if any earlier attempt reached the payment step, a refused reserve goes through the refund path. Lesson: "what has already happened?" must be derived from the saga's recorded history, never assumed from which step failed.
- **A narrow race remains:** a charge that lands *after* the "was it charged?" check could still charge a customer for a failed order (e.g. a client-side timeout while Payment is still processing). Mitigated by the `void-` refund and the recovery job, not eliminated. The robust fix is for Payment to accept a "void order" tombstone that refuses or auto-refunds any later charge for that order, the same idea Inventory uses for a late reserve.
