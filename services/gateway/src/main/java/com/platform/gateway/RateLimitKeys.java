package com.platform.gateway;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import reactor.core.publisher.Mono;

import java.security.Principal;

/** Decides WHO a rate limit applies to. Per-IP for anonymous endpoints, per-user once logged in (so one noisy user cannot starve others). */
@Configuration
public class RateLimitKeys {

    /**
     * The anonymous limit is per client IP, and the IP is the one the TCP connection came from. The X-Forwarded-For header is
     * deliberately NOT used: any client can send it, so trusting it would let someone rotate fake addresses and walk straight past
     * the login limit. (Behind a reverse proxy every client then shares the proxy's address; honouring the header safely needs a
     * configured count of trusted proxies, which is not built. See README, known limits.)
     */
    @Bean
    @Primary   // Spring Cloud Gateway insists on one default resolver; routes still pick theirs by name
    KeyResolver ipKeyResolver() {
        return exchange -> {
            var addr = exchange.getRequest().getRemoteAddress();
            return Mono.just(addr == null || addr.getAddress() == null ? "unknown" : addr.getAddress().getHostAddress());
        };
    }

    @Bean
    KeyResolver userKeyResolver() {
        return exchange -> exchange.getPrincipal().map(Principal::getName)   // JWT 'sub'
            .switchIfEmpty(ipKeyResolver().resolve(exchange));
    }
}
