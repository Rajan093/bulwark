package com.platform.agent.orders;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Component
public class RestOrdersApi implements OrdersApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RestClient http;

    public RestOrdersApi(@Value("${agent.order-url}") String baseUrl, @Value("${agent.http-timeout-ms}") int timeoutMs) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(timeoutMs);
        f.setReadTimeout(timeoutMs);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
    }

    @Override public List<OrderInfo> list(String token) {
        return call(() -> http.get().uri("/orders").header(HttpHeaders.AUTHORIZATION, bearer(token))
            .retrieve().body(new ParameterizedTypeReference<List<OrderInfo>>() {}));
    }

    @Override public OrderInfo get(String token, String orderId) {
        return call(() -> http.get().uri("/orders/{id}", orderId).header(HttpHeaders.AUTHORIZATION, bearer(token))
            .retrieve().body(OrderInfo.class));
    }

    @Override public OrderInfo cancel(String token, String orderId) {
        return call(() -> http.post().uri("/orders/{id}/cancel", orderId).header(HttpHeaders.AUTHORIZATION, bearer(token))
            .retrieve().body(OrderInfo.class));
    }

    @Override public Map<String, Object> refund(String token, String orderId, BigDecimal amount, String reason, String key) {
        return call(() -> http.post().uri("/orders/{id}/refunds", orderId)
            .header(HttpHeaders.AUTHORIZATION, bearer(token)).header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON).body(Map.of("amount", amount, "reason", reason == null ? "" : reason))
            .retrieve().body(new ParameterizedTypeReference<Map<String, Object>>() {}));
    }

    private static String bearer(String token) { return "Bearer " + token; }

    private static <T> T call(Supplier<T> action) {
        try {
            return action.get();
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is5xxServerError()) throw new Unavailable("order service answered " + e.getStatusCode().value());
            String code = "HTTP_" + e.getStatusCode().value(), message = "request refused";
            try {
                JsonNode body = JSON.readTree(e.getResponseBodyAsString());
                if (body.hasNonNull("error")) code = body.get("error").asText();
                if (body.hasNonNull("message")) message = body.get("message").asText();
            } catch (Exception ignored) { /* keep the generic code */ }
            throw new Rejected(e.getStatusCode().value(), code, message);
        } catch (ResourceAccessException e) {
            throw new Unavailable("order service unreachable: " + e.getMessage());
        }
    }
}
