CREATE TABLE payment (
    order_id        VARCHAR(64) PRIMARY KEY,   -- guard #2: one charge per order, enforced by the database
    amount          NUMERIC(12,2) NOT NULL,
    currency        VARCHAR(3)    NOT NULL,
    refunded_amount NUMERIC(12,2) NOT NULL DEFAULT 0,
    status          VARCHAR(24)   NOT NULL,    -- CHARGED | PARTIALLY_REFUNDED | REFUNDED
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT refund_within_charge CHECK (refunded_amount >= 0 AND refunded_amount <= amount)
);

CREATE TABLE refund (
    id         BIGSERIAL PRIMARY KEY,
    order_id   VARCHAR(64)   NOT NULL REFERENCES payment(order_id),
    amount     NUMERIC(12,2) NOT NULL,
    reason     VARCHAR(255),
    created_at TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- guard #1: the Idempotency-Key header. Stores the final answer so a replay returns it verbatim.
CREATE TABLE idempotency (
    key           VARCHAR(128) PRIMARY KEY,
    endpoint      VARCHAR(64)  NOT NULL,
    request_hash  VARCHAR(64)  NOT NULL,
    state         VARCHAR(16)  NOT NULL,       -- IN_PROGRESS | DONE
    http_status   INT,
    response_body TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
