# ADR 007: An explicit COMPENSATION_PENDING state

**Status:** accepted

## Context
If payment is unreachable we cannot tell whether a charge happened. Marking the order `FAILED` would risk leaving the customer charged for a "failed" order.

## Decision
When the saga must void a possible charge and cannot even *check*, the order moves to **`COMPENSATION_PENDING`** and the recovery job retries the void until it can answer: refund if a charge exists, then release stock, then `FAILED`. The customer is told `202 Accepted` (being sorted out), not success and not failure.

## Alternatives considered
- **Fail immediately.** Wrong when money may have moved.
- **Retry forever inside the request.** Ties up the caller; the request would hang during an outage.

## Consequences
- The system tells the truth about uncertainty and fixes itself without human help (verified by killing the Payment container in `scripts/e2e.sh`).
- A new state means every consumer of order status must understand it.
- After 5 re-drive attempts a stuck `PENDING` order is given up cleanly (refund if charged, release, `FAILED`).
