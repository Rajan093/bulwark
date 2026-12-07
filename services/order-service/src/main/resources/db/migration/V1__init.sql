CREATE TABLE product (
    id       VARCHAR(64) PRIMARY KEY,
    name     VARCHAR(200)  NOT NULL,
    price    NUMERIC(12,2) NOT NULL CHECK (price > 0),
    category VARCHAR(64)   NOT NULL
);

CREATE TABLE orders (
    id              VARCHAR(64) PRIMARY KEY,
    customer_id     VARCHAR(64)   NOT NULL,
    status          VARCHAR(24)   NOT NULL,   -- PENDING CONFIRMED FAILED COMPENSATION_PENDING CANCELLED SHIPPED DELIVERED REFUNDED
    total_amount    NUMERIC(12,2) NOT NULL,
    currency        VARCHAR(3)    NOT NULL DEFAULT 'INR',
    failure_reason  VARCHAR(255),
    client_key      VARCHAR(128),             -- the client's Idempotency-Key for POST /orders
    saga_attempts   INT           NOT NULL DEFAULT 0,
    cleanup_pending BOOLEAN       NOT NULL DEFAULT false,   -- cancelled but refund / restock not finished yet
    delivered_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT orders_client_key_unique UNIQUE (customer_id, client_key)
);
CREATE INDEX orders_customer ON orders (customer_id, created_at DESC);
CREATE INDEX orders_status_updated ON orders (status, updated_at);

CREATE TABLE order_item (
    order_id   VARCHAR(64)   NOT NULL REFERENCES orders(id),
    product_id VARCHAR(64)   NOT NULL,
    quantity   INT           NOT NULL CHECK (quantity > 0),
    unit_price NUMERIC(12,2) NOT NULL,
    PRIMARY KEY (order_id, product_id)
);

-- Human-readable trail of what the saga did. The support agent reads this to explain failures.
CREATE TABLE saga_log (
    id         BIGSERIAL PRIMARY KEY,
    order_id   VARCHAR(64)  NOT NULL,
    step       VARCHAR(40)  NOT NULL,
    outcome    VARCHAR(40)  NOT NULL,
    detail     VARCHAR(500),
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX saga_log_order ON saga_log (order_id, id);

-- Transactional outbox: written in the SAME transaction as the business change, published to Kafka afterwards.
CREATE TABLE outbox (
    id           BIGSERIAL PRIMARY KEY,
    event_id     VARCHAR(64)  NOT NULL UNIQUE,
    aggregate_id VARCHAR(64)  NOT NULL,
    event_type   VARCHAR(40)  NOT NULL,
    payload      TEXT         NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
