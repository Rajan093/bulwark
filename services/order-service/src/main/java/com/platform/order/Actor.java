package com.platform.order;

import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;

/** Who is calling, taken ONLY from the verified token. Nothing in a request body or from the AI agent can change this. */
public record Actor(String userId, boolean admin) {
    public static Actor from(Jwt jwt) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        return new Actor(jwt.getSubject(), roles != null && roles.contains("ADMIN"));
    }
}
