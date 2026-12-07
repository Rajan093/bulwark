package com.platform.agent;

import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;

/**
 * Who is talking, taken ONLY from the verified token. The token itself is kept so tools can call the Order service
 * AS THIS USER: the Order service then enforces ownership with its own check, not just ours.
 */
public record Caller(String userId, boolean admin, String token) {
    public static Caller from(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return new Caller(jwt.getSubject(), roles != null && roles.contains("ADMIN"), jwt.getTokenValue());
    }
}
