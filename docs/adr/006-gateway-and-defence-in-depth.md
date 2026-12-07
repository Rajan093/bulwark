# ADR 006: API gateway at the edge, and services still verify the token

**Status:** accepted

## Context
Clients need one entry point; services should not each implement rate limiting or edge rules.

## Decision
Spring Cloud Gateway is the only port a client talks to. It validates the JWT (signature, expiry, issuer, audience), enforces role rules for `/api/admin/**`, applies a **Redis token-bucket** rate limit (per user for logged-in traffic, per IP for login), stamps `X-Request-Id`, and routes. Each downstream service **re-validates the same token** itself.

## Alternatives considered
- **Gateway-only auth, services trust a header.** One bypass (a service reachable directly) and every identity claim is forgeable.
- **No gateway, each service does everything.** Duplicated cross-cutting code.

## Consequences
- Bad requests are rejected before costing anything downstream.
- The rate-limit counter lives in Redis, so it stays correct with several gateway replicas.
- Ownership is derived from the verified token inside the Order service, never from request bodies or from an AI agent's claims.
- Known gap: an unreachable backend currently surfaces as `500` rather than `502/503`.
