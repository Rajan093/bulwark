package com.platform.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;

/**
 * When a backend cannot be reached, say so honestly: 503 "unavailable, retry shortly" for a service that is down, 504 for one that
 * answered too slowly. Without this the gateway reported a bare 500, which looks like a bug in the gateway and tells a client
 * nothing about whether retrying is sensible. Any other error is left to Spring's default handling.
 */
@Component
@Order(-2)           // ahead of Spring Boot's default error handler (-1)
public class UpstreamErrorHandler implements WebExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(UpstreamErrorHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        HttpStatus status = classify(error);
        if (status == null || exchange.getResponse().isCommitted()) return Mono.error(error);

        log.warn("upstream problem for {} {}: {}", exchange.getRequest().getMethod(), exchange.getRequest().getPath(), root(error));
        var response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        if (status == HttpStatus.SERVICE_UNAVAILABLE) response.getHeaders().set(HttpHeaders.RETRY_AFTER, "5");
        String requestId = exchange.getRequest().getHeaders().getFirst("X-Request-Id");
        String body = "{\"error\":\"" + (status == HttpStatus.SERVICE_UNAVAILABLE ? "SERVICE_UNAVAILABLE" : "GATEWAY_TIMEOUT") + "\","
            + "\"message\":\"" + (status == HttpStatus.SERVICE_UNAVAILABLE ? "the service is temporarily unavailable; nothing was changed by this request, try again shortly"
                                                                              : "the service took too long to answer; the request may or may not have been applied") + "\""
            + (requestId == null ? "" : ",\"requestId\":\"" + requestId + "\"") + "}";
        DataBuffer buf = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buf));
    }

    /** null = not an upstream-connectivity problem. */
    static HttpStatus classify(Throwable error) {
        HttpStatus found = null;
        for (Throwable t = error; t != null && t.getCause() != t; t = t.getCause()) {
            String name = t.getClass().getSimpleName();
            if (t instanceof ConnectException || t instanceof UnknownHostException || t instanceof NoRouteToHostException
                || t instanceof ClosedChannelException || name.startsWith("Dns") && name.endsWith("Exception")
                || name.equals("PrematureCloseException") || name.equals("AnnotatedConnectException"))
                return HttpStatus.SERVICE_UNAVAILABLE;                     // could not connect: the request never reached the service
            if (t instanceof TimeoutException || name.equals("ReadTimeoutException") || name.equals("WriteTimeoutException"))
                found = HttpStatus.GATEWAY_TIMEOUT;                         // connected but too slow: outcome unknown
        }
        return found;
    }

    private static String root(Throwable t) { while (t.getCause() != null && t.getCause() != t) t = t.getCause(); return t.getClass().getSimpleName() + ": " + t.getMessage(); }
}
