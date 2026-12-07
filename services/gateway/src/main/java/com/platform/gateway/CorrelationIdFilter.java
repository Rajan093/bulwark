package com.platform.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Stamps every request with an X-Request-Id (kept if the caller sent one) so one request can be traced across all services' logs. */
@Component
public class CorrelationIdFilter implements GlobalFilter, Ordered {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String incoming = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        final String requestId = (incoming == null || incoming.isBlank()) ? UUID.randomUUID().toString() : incoming;

        // Response headers are read-only until just before commit, so set it then.
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set("X-Request-Id", requestId);
            return Mono.empty();
        });

        // Incoming request headers are read-only; hand downstream a writable copy that carries the id.
        ServerHttpRequest withId = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public HttpHeaders getHeaders() {
                HttpHeaders copy = new HttpHeaders();
                copy.addAll(super.getHeaders());   // a genuine copy; the original is backed by an immutable map
                copy.set("X-Request-Id", requestId);
                return copy;
            }
        };
        return chain.filter(exchange.mutate().request(withId).build());
    }

    @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 10; }
}
