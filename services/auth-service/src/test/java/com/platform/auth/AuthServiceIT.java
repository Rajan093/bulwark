package com.platform.auth;

import com.nimbusds.jwt.JWTClaimsSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "auth.seed-demo=false")
class AuthServiceIT {
    @Autowired AuthService auth;
    @Autowired KeyService keys;

    private static String email() { return "t-" + UUID.randomUUID() + "@x.test"; }

    private static int statusOf(Runnable r) {
        try { r.run(); return 200; } catch (AuthException e) { return e.status; }
    }

    @Test
    void signupThenLogin_issuesVerifiableToken_withRolesAndAudience() {
        String e = email();
        auth.signup(e, "password123", "ecommerce");
        AuthService.Tokens t = auth.login(e, "password123", "ecommerce");
        JWTClaimsSet c = assertDoesNotThrow(() -> keys.verify(t.accessToken()));
        assertEquals(List.of("ecommerce"), c.getAudience());
        assertEquals(List.of("CUSTOMER"), c.getClaim("roles"));
        assertEquals(e, c.getClaim("email"));
    }

    @Test
    void wrongPasswordAndUnknownEmail_looksTheSame() {
        String e = email();
        auth.signup(e, "password123", "ecommerce");
        assertEquals(401, statusOf(() -> auth.login(e, "wrong-password", "ecommerce")));
        assertEquals(401, statusOf(() -> auth.login(email(), "password123", "ecommerce")));
    }

    @Test
    void duplicateEmail_conflicts_andSignupNeverGrantsAdmin() {
        String e = email();
        AuthService.Tokens t = auth.signup(e, "password123", "ecommerce");
        assertEquals(409, statusOf(() -> auth.signup(e, "password123", "ecommerce")));
        assertFalse(((List<?>) keys.verify(t.accessToken()).getClaim("roles")).contains("ADMIN"));
    }

    @Test
    void loginToAClientTheUserHasNoRoleIn_isForbidden() {
        String e = email();
        auth.signup(e, "password123", "ecommerce");
        assertEquals(403, statusOf(() -> auth.login(e, "password123", "project2")));
        assertEquals(400, statusOf(() -> auth.login(e, "password123", "does-not-exist")));
    }

    @Test
    void refreshRotates_andReusingAnOldTokenRevokesTheWholeFamily() {
        String e = email();
        AuthService.Tokens t1 = auth.signup(e, "password123", "ecommerce");
        AuthService.Tokens t2 = auth.refresh(t1.refreshToken());
        assertNotEquals(t1.refreshToken(), t2.refreshToken());

        // attacker replays the OLD token
        AuthException reuse = assertThrows(AuthException.class, () -> auth.refresh(t1.refreshToken()));
        assertEquals("REFRESH_TOKEN_REUSED", reuse.code);
        // ...and now even the legitimate newest token is dead: everyone must log in again
        assertEquals(401, statusOf(() -> auth.refresh(t2.refreshToken())));
    }

    @Test
    void logoutKillsTheSession() {
        AuthService.Tokens t = auth.signup(email(), "password123", "ecommerce");
        auth.logout(t.refreshToken());
        assertEquals(401, statusOf(() -> auth.refresh(t.refreshToken())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void jwksContainsOnlyPublicKeyMaterial() {
        var key = ((List<java.util.Map<String, Object>>) keys.jwks().get("keys")).get(0);
        assertTrue(key.containsKey("n") && key.containsKey("e") && key.containsKey("kid"));
        for (String privateField : List.of("d", "p", "q", "dp", "dq", "qi"))
            assertFalse(key.containsKey(privateField), "private field '" + privateField + "' must never be published");
    }
}
