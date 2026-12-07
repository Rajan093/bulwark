CREATE TABLE stock (
    product_id VARCHAR(64) PRIMARY KEY,
    available  INT    NOT NULL,
    version    BIGINT NOT NULL DEFAULT 0,
    -- last line of defence: even a buggy service cannot drive stock negative
    CONSTRAINT stock_non_negative CHECK (available >= 0)
);

CREATE TABLE reservation (
    id         BIGSERIAL PRIMARY KEY,
    order_id   VARCHAR(64) NOT NULL,
    product_id VARCHAR(64) NOT NULL,
    quantity   INT         NOT NULL,
    status     VARCHAR(16) NOT NULL,           -- RESERVED | COMMITTED | RELEASED
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- makes reserve() idempotent per (order, product)
    CONSTRAINT reservation_unique UNIQUE (order_id, product_id)
);
CREATE INDEX reservation_status_created ON reservation (status, created_at);
