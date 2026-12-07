-- A conversation belongs to exactly one user (taken from the token, never from the request body).
CREATE TABLE conversation (
    id          VARCHAR(64) PRIMARY KEY,
    user_id     VARCHAR(64) NOT NULL,
    tool_calls  INT         NOT NULL DEFAULT 0,        -- budget counter: stops runaway loops across messages
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX conversation_user ON conversation (user_id);

-- What the model saw and said. Replayable: this table plus audit_log reconstruct a conversation step by step.
CREATE TABLE message (
    id               BIGSERIAL PRIMARY KEY,
    conversation_id  VARCHAR(64) NOT NULL REFERENCES conversation(id),
    role             VARCHAR(16) NOT NULL,             -- user | assistant | tool
    content          TEXT        NOT NULL DEFAULT '',
    tool_calls       JSONB,                            -- assistant messages that asked for tools
    tool_name        VARCHAR(64),                      -- tool messages: which tool produced this
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX message_conversation ON message (conversation_id, id);

-- Every tool call the model asked for, including the ones code refused. Append-only by convention.
CREATE TABLE audit_log (
    id               BIGSERIAL PRIMARY KEY,
    conversation_id  VARCHAR(64),
    user_id          VARCHAR(64) NOT NULL,
    step             INT         NOT NULL,
    tool             VARCHAR(64) NOT NULL,
    args             JSONB,
    decision         VARCHAR(16) NOT NULL,             -- ALLOW | DENY | NEEDS_APPROVAL | DRY_RUN | ERROR
    code             VARCHAR(64),
    result           TEXT,
    dry_run          BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX audit_conversation ON audit_log (conversation_id, id);

-- Refunds above the limit wait here for a human. Approving runs the refund with the APPROVER's token.
CREATE TABLE approval (
    id               VARCHAR(64) PRIMARY KEY,
    conversation_id  VARCHAR(64) NOT NULL,
    user_id          VARCHAR(64) NOT NULL,             -- the customer who asked
    order_id         VARCHAR(64) NOT NULL,
    amount           NUMERIC(12,2) NOT NULL,
    reason           TEXT,
    status           VARCHAR(16) NOT NULL DEFAULT 'PENDING',   -- PENDING | APPROVING | APPROVED | REJECTED | FAILED
    decided_by       VARCHAR(64),
    decided_at       TIMESTAMPTZ,
    result           TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- the model asking twice for the same refund must not create two queue entries
    CONSTRAINT approval_once UNIQUE (conversation_id, order_id, amount)
);
CREATE INDEX approval_status ON approval (status, created_at);

-- Policy documents, chunked by heading, searchable with Postgres full-text search.
CREATE TABLE policy_chunk (
    id       BIGSERIAL PRIMARY KEY,
    source   VARCHAR(128) NOT NULL,
    heading  TEXT         NOT NULL,
    body     TEXT         NOT NULL,
    tsv      TSVECTOR GENERATED ALWAYS AS (to_tsvector('english', heading || ' ' || body)) STORED
);
CREATE INDEX policy_chunk_tsv ON policy_chunk USING GIN (tsv);
