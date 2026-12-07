package com.platform.auth;

import com.nimbusds.jwt.JWTClaimsSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

@Service
public class AuthService {
    public record Tokens(String accessToken, String refreshToken, String tokenType, long expiresIn) {}

    private final JdbcTemplate jdbc;
    private final KeyService keys;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();
    private final String issuer;
    private final long accessTtl;
    private final long refreshTtlDays;
    /** Compared against when the email is unknown, so "no such user" and "wrong password" take the same time. */
    private final String dummyHash = encoder.encode("dummy-password");

    public AuthService(JdbcTemplate jdbc, KeyService keys,
                       @Value("${auth.issuer}") String issuer,
                       @Value("${auth.access-token-ttl-seconds}") long accessTtl,
                       @Value("${auth.refresh-token-ttl-days}") long refreshTtlDays) {
        this.jdbc = jdbc; this.keys = keys; this.issuer = issuer; this.accessTtl = accessTtl; this.refreshTtlDays = refreshTtlDays;
    }

    @Transactional
    public Tokens signup(String email, String password, String clientId) {
        requireClient(clientId);
        String userId = "u-" + UUID.randomUUID();
        try {
            jdbc.update("INSERT INTO app_user(id, email, password_hash) VALUES (?, ?, ?)",
                        userId, email.toLowerCase(), encoder.encode(password));
        } catch (DuplicateKeyException e) {
            throw new AuthException(409, "EMAIL_TAKEN", "an account with this email already exists");
        }
        // Self-signup can only ever create a CUSTOMER. ADMIN is granted out-of-band, never through this endpoint.
        jdbc.update("INSERT INTO user_role(user_id, client_id, role) VALUES (?, ?, 'CUSTOMER')", userId, clientId);
        return issue(userId, email.toLowerCase(), clientId, List.of("CUSTOMER"), UUID.randomUUID().toString());
    }

    @Transactional
    public Tokens login(String email, String password, String clientId) {
        requireClient(clientId);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, password_hash FROM app_user WHERE email = ?", email.toLowerCase());
        boolean found = !rows.isEmpty();
        boolean ok = encoder.matches(password, found ? (String) rows.get(0).get("password_hash") : dummyHash);
        if (!found || !ok) throw new AuthException(401, "INVALID_CREDENTIALS", "wrong email or password");
        String userId = (String) rows.get(0).get("id");
        List<String> roles = rolesFor(userId, clientId);
        if (roles.isEmpty()) throw new AuthException(403, "NOT_REGISTERED_FOR_CLIENT", "this account has no access to " + clientId);
        return issue(userId, email.toLowerCase(), clientId, roles, UUID.randomUUID().toString());
    }

    /**
     * Refresh-token ROTATION: every refresh invalidates the old token and returns a new one.
     * If an already-used token shows up again, someone copied it: kill the whole family so both the thief and the victim must log in again.
     */
    @Transactional(noRollbackFor = AuthException.class)   // the family revocation must commit even though we then throw 401
    public Tokens refresh(String refreshToken) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, user_id, client_id, family_id, expires_at < now() AS expired FROM refresh_token WHERE token_hash = ?", sha256(refreshToken));
        if (rows.isEmpty()) throw new AuthException(401, "INVALID_REFRESH_TOKEN", "unknown refresh token");
        Map<String, Object> row = rows.get(0);
        String family = (String) row.get("family_id");

        int claimed = jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE id = ? AND revoked_at IS NULL", row.get("id"));
        if (claimed == 0) {
            jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL", family);
            throw new AuthException(401, "REFRESH_TOKEN_REUSED", "token reuse detected; all sessions in this chain were revoked");
        }
        if ((Boolean) row.get("expired")) throw new AuthException(401, "REFRESH_TOKEN_EXPIRED", "refresh token expired");

        String userId = (String) row.get("user_id"), clientId = (String) row.get("client_id");
        String email = jdbc.queryForObject("SELECT email FROM app_user WHERE id = ?", String.class, userId);
        List<String> roles = rolesFor(userId, clientId);     // re-read: a revoked role takes effect at the next refresh
        if (roles.isEmpty()) throw new AuthException(403, "NOT_REGISTERED_FOR_CLIENT", "access removed");
        return issue(userId, email, clientId, roles, family);
    }

    @Transactional
    public void logout(String refreshToken) {
        List<String> fam = jdbc.queryForList("SELECT family_id FROM refresh_token WHERE token_hash = ?", String.class, sha256(refreshToken));
        fam.forEach(f -> jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL", f));
    }

    /** Out-of-band role grant (used by the seeder; in production an admin console). */
    @Transactional
    public void createUser(String id, String email, String password, String clientId, String role) {
        jdbc.update("INSERT INTO app_user(id, email, password_hash) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", id, email, encoder.encode(password));
        jdbc.update("INSERT INTO user_role(user_id, client_id, role) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", id, clientId, role);
    }

    private Tokens issue(String userId, String email, String clientId, List<String> roles, String family) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
            .issuer(issuer).subject(userId).audience(clientId)
            .claim("email", email).claim("roles", roles)
            .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(accessTtl)))
            .jwtID(UUID.randomUUID().toString()).build();

        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.update("INSERT INTO refresh_token(user_id, client_id, token_hash, family_id, expires_at) " +
                    "VALUES (?, ?, ?, ?, now() + make_interval(days => ?))", userId, clientId, sha256(refresh), family, (int) refreshTtlDays);
        return new Tokens(keys.sign(claims), refresh, "Bearer", accessTtl);
    }

    private List<String> rolesFor(String userId, String clientId) {
        return jdbc.queryForList("SELECT role FROM user_role WHERE user_id = ? AND client_id = ? ORDER BY role", String.class, userId, clientId);
    }

    private void requireClient(String clientId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM app_client WHERE id = ?", Integer.class, clientId);
        if (n == null || n == 0) throw new AuthException(400, "UNKNOWN_CLIENT", "unknown client " + clientId);
    }

    static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
