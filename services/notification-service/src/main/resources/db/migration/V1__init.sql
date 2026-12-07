-- Idempotent consumer: an event id can be recorded exactly once. A redelivered event hits the primary key and is skipped.
CREATE TABLE processed_event (
    event_id     VARCHAR(64) PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Stand-in for "an email was sent". One row per distinct event, never more.
CREATE TABLE notification (
    id          BIGSERIAL PRIMARY KEY,
    event_id    VARCHAR(64)  NOT NULL REFERENCES processed_event(event_id),
    order_id    VARCHAR(64)  NOT NULL,
    customer_id VARCHAR(64)  NOT NULL,
    type        VARCHAR(40)  NOT NULL,
    message     VARCHAR(500) NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX notification_order ON notification (order_id, id);
