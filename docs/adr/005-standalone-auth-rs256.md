# ADR 005: A standalone auth service issuing RS256 JWTs

**Status:** accepted

## Context
Several services (and, later, a second project) need to know who is calling. Options range from a shared secret to a full identity provider.

## Decision
A separate **Auth Service** with its own database signs short-lived (15 min) JWTs with an **RSA private key** and publishes the public key at `/.well-known/jwks.json`. Everyone else verifies tokens against that URL. Refresh tokens are single-use and stored hashed; reusing an old one revokes the whole chain (token theft detection). Roles are per application (`app_client`), so another project can reuse the same service.

## Alternatives considered
- **HS256 shared secret.** Every service that can verify a token could also forge one; one leaked service compromises all.
- **Keycloak / an OIDC provider.** The production-standard choice with browser SSO built in, but it needs ~1 GB of RAM next to Kafka and a local model on a 16 GB machine, and the point of this project is to understand the mechanics.
- **Auth module inside the Order service.** Faster, but not reusable and not a separate service.

## Consequences
- Services verify tokens locally with a cached public key, so logins are not on the request path.
- This is **token-based auth, not full OIDC/SSO**: there is no redirect login flow or ID token. Keycloak or Spring Authorization Server would be the next step.
- The signing key lives in the database for demo simplicity; production would use a KMS/HSM and key rotation (the `kid` header is already in place).
- No per-account lockout; the gateway's per-IP rate limit is the only brute-force defence.
