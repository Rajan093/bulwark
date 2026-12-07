package com.platform.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitKeysTest {
    private final RateLimitKeys keys = new RateLimitKeys();

    private MockServerWebExchange from(String ip, String forwardedFor) throws Exception {
        var req = MockServerHttpRequest.post("/api/auth/login").remoteAddress(new InetSocketAddress(InetAddress.getByName(ip), 5555));
        if (forwardedFor != null) req.header("X-Forwarded-For", forwardedFor);
        return MockServerWebExchange.from(req);
    }

    @Test void theKeyIsTheConnectionsRealAddress() throws Exception {
        assertThat(keys.ipKeyResolver().resolve(from("203.0.113.7", null)).block()).isEqualTo("203.0.113.7");
    }

    @Test void aClientCannotChooseItsOwnKeyWithAForgedForwardedForHeader() throws Exception {
        // Rotating fake addresses must not buy a fresh rate-limit bucket each time.
        var a = keys.ipKeyResolver().resolve(from("203.0.113.7", "10.0.0.1")).block();
        var b = keys.ipKeyResolver().resolve(from("203.0.113.7", "10.0.0.2")).block();
        assertThat(a).isEqualTo("203.0.113.7").isEqualTo(b);
    }
}
