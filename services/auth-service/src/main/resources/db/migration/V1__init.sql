-- Which applications (projects) trust this auth service. Project 2 just adds a row here.
CREATE TABLE app_client (
    id   VARCHAR(64) PRIMARY KEY,
    name VARCHAR(128) NOT NULL
);
INSERT INTO app_client VALUES ('ecommerce', 'Agentic E-commerce Platform'), ('project2', 'Second project (placeholder)');

CREATE TABLE app_user (
    id            VARCHAR(64) PRIMARY KEY,
    email         VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One identity, different roles per application.
CREATE TABLE user_role (
    user_id   VARCHAR(64) NOT NULL REFERENCES app_user(id),
    client_id VARCHAR(64) NOT NULL REFERENCES app_client(id),
    role      VARCHAR(32) NOT NULL,
    PRIMARY KEY (user_id, client_id, role)
);

-- Refresh tokens are stored hashed (like passwords). family_id groups a rotation chain for reuse detection.
CREATE TABLE refresh_token (
    id         BIGSERIAL PRIMARY KEY,
    user_id    VARCHAR(64) NOT NULL REFERENCES app_user(id),
    client_id  VARCHAR(64) NOT NULL REFERENCES app_client(id),
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    family_id  VARCHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX refresh_token_family ON refresh_token(family_id);

-- RSA signing key (private+public JWK). Demo simplification: in production this lives in a KMS/HSM, not the DB.
CREATE TABLE signing_key (
    kid        VARCHAR(64) PRIMARY KEY,
    jwk_json   TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
