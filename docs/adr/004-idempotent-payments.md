# ADR 004: Two independent guards against double charging

**Status:** accepted

## Context
Networks lose responses. A client that never got an answer must retry but cannot know whether the first attempt charged the card.

## Decision
1. **`Idempotency-Key` header.** The Payment service claims the key with `INSERT ... ON CONFLICT DO NOTHING` (the database picks exactly one winner), does the work once, and stores the final answer. A replay returns the stored answer; a concurrent duplicate gets `409 in progress`; the same key with a different body gets `422`.
2. **`payment.order_id` is the primary key.** Even with a *new* key, an order can only ever hold one charge.

Final outcomes (success, decline) are stored under the key. **Transient failures (bank 5xx/timeout) are not stored**, so the same key can retry; storing them would replay an outage forever.

The Order service builds keys from the business operation (`pay-<orderId>`, `cancel-<orderId>`, `void-<orderId>`), so automatic retries and recovery re-runs always reuse the same key.

## Alternatives considered
- **Key only.** Fails if a client loses its key.
- **Unique constraint only.** Gives no way to replay the original answer or to detect a conflicting retry.

## Consequences
- Verified under concurrency: 20 simultaneous retries with one key produce exactly one charge (`PaymentServiceIT`).
- An abandoned `IN_PROGRESS` key is re-claimable after 30 s, with the order-level constraint preventing a double charge if the crashed worker had already charged.
- Idempotency rows accumulate; a production system would expire them.
