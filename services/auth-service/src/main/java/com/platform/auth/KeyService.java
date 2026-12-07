package com.platform.auth;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.ParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Owns the RSA key pair. Private half signs tokens; public half is published at /.well-known/jwks.json
 * so any other service can verify tokens WITHOUT being able to forge them (that is why RS256, not a shared HS256 secret).
 * The key is persisted so tokens survive a restart.
 */
@Service
public class KeyService {
    private final RSAKey key;

    public KeyService(JdbcTemplate jdbc) throws Exception {
        List<String> existing = jdbc.queryForList("SELECT jwk_json FROM signing_key ORDER BY created_at DESC LIMIT 1", String.class);
        if (existing.isEmpty()) {
            RSAKey generated = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).algorithm(JWSAlgorithm.RS256)
                .keyUse(com.nimbusds.jose.jwk.KeyUse.SIGNATURE).generate();
            // ON CONFLICT: two replicas starting at once -> one wins; both then re-read the winner's key.
            jdbc.update("INSERT INTO signing_key(kid, jwk_json) VALUES (?, ?) ON CONFLICT DO NOTHING",
                        generated.getKeyID(), generated.toJSONString());
            existing = jdbc.queryForList("SELECT jwk_json FROM signing_key ORDER BY created_at DESC LIMIT 1", String.class);
        }
        this.key = RSAKey.parse(existing.get(0));
    }

    public String sign(JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) { throw new IllegalStateException(e); }
    }

    /** Public keys only. Never include the private part here. */
    public Map<String, Object> jwks() { return new JWKSet(key.toPublicJWK()).toJSONObject(); }

    /** Verify signature + expiry. Used by tests and /auth/me style checks; other services use the JWKS URL instead. */
    public JWTClaimsSet verify(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!jwt.verify(new RSASSAVerifier(key.toRSAPublicKey()))) throw new AuthException(401, "INVALID_TOKEN", "bad signature");
            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            if (claims.getExpirationTime() == null || claims.getExpirationTime().before(new java.util.Date()))
                throw new AuthException(401, "TOKEN_EXPIRED", "token expired");
            return claims;
        } catch (ParseException | JOSEException e) { throw new AuthException(401, "INVALID_TOKEN", "malformed token"); }
    }
}
