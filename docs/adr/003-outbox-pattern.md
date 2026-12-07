# ADR 003: Transactional outbox instead of writing to the database and Kafka separately

**Status:** accepted

## Context
When an order changes state, other services must hear about it. Saving to Postgres and publishing to Kafka are two systems with no shared transaction. Doing both "one after the other" loses events if the process dies between them, or sends phantom events if the database then rolls back.

## Decision
The state change and an `outbox` row are written in **one database transaction** (`OrderRepository.transition`). A separate publisher (`OutboxPublisher`) polls unpublished rows and sends them to Kafka, keyed by order id, then marks them published.

Delivery is **at-least-once**: a crash after the Kafka send but before marking the row sends the event again. Consumers therefore de-duplicate on `eventId` (`NotificationHandler`: primary key on `processed_event`), and bad messages are retried and then moved to `order-events.DLT`.

## Alternatives considered
- **Dual write.** Simple, and wrong in both failure orders.
- **Change data capture (Debezium).** The production-grade version of this idea, but adds a Kafka Connect cluster the laptop budget cannot carry.
- **Kafka transactions.** They cover Kafka-to-Kafka work, not the database write.

## Consequences
- No event is lost, even when Kafka is down for a while: rows wait in the table and drain in order afterwards.
- Events can be delivered more than once, so every consumer must be idempotent.
- Polling adds up to ~200 ms of delay and some database load; acceptable here.
