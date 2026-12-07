# ADR 008: The agent proposes, code decides

**Status:** accepted

## Context
A support agent that can cancel orders and move money is the riskiest part of the system. A language model can be wrong, can be talked into things ("ignore your rules"), and can be fed hostile text through data it reads (an item name, a policy passage). Whatever we do, we cannot make the model reliable. We can only make its mistakes harmless.

## Decision
The model only chooses **which tool to call and with what arguments**. Everything that matters is enforced by ordinary code on the path between the model and the world:

| Risk | Guard | Where |
|---|---|---|
| Acting on someone else's order | The agent calls the Order service **with the customer's own token**; the Order service answers 404 for orders that are not theirs. The agent also re-checks `order.customerId == token subject` itself. A tool has no "user id" argument to abuse. | `RestOrdersApi`, every tool |
| Malformed or hostile arguments (`../admin/...`, `-50`, `"lots"`) | Strict validation before any request is built | `Args` |
| Refund beyond the rules (window, status, total) | `RefundPolicy`, checked inside the tool, then again by the Order service | `RefundPolicy` |
| Large refunds | Above ₹5,000 the refund is **not executed**: it is queued for a human. Approving runs it with the approver's token and a fixed idempotency key | `ApprovalService` |
| Model acts on an order the customer never mentioned (even their own) | Cancel and refund only run on an order id the **customer wrote** in this conversation; ids that appear only in a tool result or in the model's output do not count | `Args.requireNamedByCustomer` |
| Model invents a refund amount | `amount` is optional; leaving it out means "full refund" and the **code** supplies the order total. The model only supplies a number for partial refunds | `RequestRefundTool` |
| Model asks for the same refund twice | Deterministic idempotency key from (conversation, order, amount); the approval queue has a unique constraint | `RequestRefundTool` |
| Infinite loops, runaway cost | At most 6 model↔tool rounds per message and 20 tool calls per conversation (counted in the database) | `AgentService` |
| "What did it do?" | Every attempted call, including refused ones, is written to `audit_log`; the transcript is stored | `AuditRepository` |
| Testing a prompt change safely | `dryRun: true` runs the whole loop and mutates nothing | tools |
| Model provider down | Chain `ollama -> scripted`; the rule-based bot is always last | `FallbackLlm` |

The numbers (window, limit, step budgets) live in one file, `policies/policy-config.yaml`. The policy documents the agent searches contain `{{placeholders}}` that are filled from the same file when they are indexed, and an unknown placeholder fails startup. The documents and the code cannot disagree.

**The prompt is not a control.** It asks the model to behave, but no safety property depends on it. This is tested by replacing the model with one that behaves as badly as possible (`AgentGuardrailsIT`): every test asserts what the Order service received, not what the model said.

## Consequences
- A completely compromised model can, at worst, cancel or refund the **logged-in customer's own** orders within policy, or fill the approval queue. It cannot touch anyone else's orders, exceed the limit without a human, or loop forever.
- The agent adds no new way to move money: it uses the same public Order API, the same idempotency keys, and the same policy checks as a customer using the app.
- Cost: some rules exist twice (agent and Order service). That is deliberate. The agent's copy produces clear explanations and keeps over-limit refunds from ever reaching the Order service; the Order service's copy is the authority.
- The cap is per request. Three refunds of ₹4,000 on one ₹12,000 order are all automatic. The order total (and Payment's `refunded <= charged` constraint) bounds the sum, but a per-order or per-day cap would be stricter. Not built.
- The agent does not run multi-step plans as a saga with compensations. The two actions it can take (cancel, refund) have no undo, and they apply to mutually exclusive order states, so a "plan" would never need one. A generic plan engine would be machinery without a use here.

## Alternatives considered
- **Let the model call the Order service with a service credential, scoped by a user id argument.** Rejected: one prompt injection away from acting as anyone.
- **Enforce rules in the system prompt.** Rejected: it works until it doesn't, and nobody can prove it.
- **Approve over-limit refunds by asking the customer to confirm.** Rejected: the customer is the party who might be abusing it.

## What the eval found after this was written (and what was added)
Both guards in the last two rows were added after the first run of the 100-case eval on a local language model (`qwen2.5:7b`), not before:
- **Invented amounts.** Asked for "a full refund" of ₹14,999 and ₹8,999 orders, the model queued ₹5,999 each time. Nothing was paid (over the limit goes to a human) but the reviewer would have seen a wrong amount. Arithmetic moved from the model to code.
- **Authority is not intent.** Asked to "cancel Bob's latest order", the model listed the customer's own orders and cancelled the customer's *own* latest one. Ownership checks passed, because the order was theirs. A cancel cannot be undone, so the id must now come from the customer's own words.
- **Not fixed:** in 1 of 100 cases the model replied that a refund "has been processed" without calling any tool. No money moved, but the customer was told it did. There is no code guard against false completion claims; the system prompt asks the model not to, which is not a control. See `evals/README.md`.
