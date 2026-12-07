package com.platform.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class UpstreamErrorHandlerTest {
    final UpstreamErrorHandler handler = new UpstreamErrorHandler();

    private MockServerWebExchange run(Throwable error) {
        MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders").header("X-Request-Id", "req-1"));
        handler.handle(ex, error).onErrorResume(e -> reactor.core.publisher.Mono.empty()).block();
        return ex;
    }

    @Test void aServiceThatRefusesTheConnection_is503_withRetryAfter() {
        var ex = run(new RuntimeException("wrapped", new ConnectException("Connection refused")));
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(ex.getResponse().getBodyAsString().block()).contains("SERVICE_UNAVAILABLE").contains("req-1").contains("nothing was changed");
    }

    @Test void aServiceThatDoesNotResolve_isAlso503() {      // what happens when its container is stopped
        assertThat(run(new IllegalStateException("x", new UnknownHostException("order-service"))).getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test void aServiceThatAnswersTooSlowly_is504_andSaysTheOutcomeIsUnknown() {
        var ex = run(new RuntimeException(new TimeoutException("read timeout")));
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(ex.getResponse().getBodyAsString().block()).contains("GATEWAY_TIMEOUT").contains("may or may not");
    }

    @Test void aConnectFailureWinsOverATimeoutInTheSameChain() {
        assertThat(UpstreamErrorHandler.classify(new RuntimeException(new TimeoutException("t")))).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(UpstreamErrorHandler.classify(new TimeoutException("t").initCause(new ConnectException("c")))).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test void anyOtherError_isLeftToTheDefaultHandler() {
        assertThat(UpstreamErrorHandler.classify(new IllegalArgumentException("bug"))).isNull();
        MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        var result = handler.handle(ex, new IllegalArgumentException("bug"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, result::block);
    }
}
