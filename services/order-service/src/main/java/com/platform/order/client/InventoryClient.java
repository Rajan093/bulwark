package com.platform.order.client;

import com.platform.order.OrderRepository.Item;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/** Calls to the Inventory service. Retry sits outside the circuit breaker (Resilience4j default ordering). */
@Component
public class InventoryClient {
    public record ReserveResult(boolean ok, String reason, String productId) {}
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private final RestClient http;

    public InventoryClient(@Value("${downstream.inventory-url}") String url,
                           @Value("${downstream.connect-timeout-ms}") int connect,
                           @Value("${downstream.read-timeout-ms}") int read) {
        this.http = Http.client(url, connect, read);
    }

    @CircuitBreaker(name = "inventory") @Retry(name = "inventory")
    public ReserveResult reserve(String orderId, List<Item> items) {
        var body = Map.of("orderId", orderId,
            "items", items.stream().map(i -> Map.of("productId", i.productId(), "quantity", i.quantity())).toList());
        return Http.call(() -> http.post().uri("/inventory/reservations").contentType(MediaType.APPLICATION_JSON).body(body)
            .exchange((req, res) -> {
                int s = res.getStatusCode().value();
                if (s == 200) return new ReserveResult(true, null, null);
                if (s == 409) { Map<String, Object> b = res.bodyTo(MAP); return new ReserveResult(false, String.valueOf(b.get("error")), (String) b.get("productId")); }
                if (s >= 500) throw new TransientDownstreamException("inventory reserve -> " + s);
                throw new IllegalStateException("unexpected inventory status " + s);
            }));
    }

    @CircuitBreaker(name = "inventory") @Retry(name = "inventory")
    public void release(String orderId) {
        Http.call(() -> http.post().uri("/inventory/reservations/{id}/release", orderId).exchange((req, res) -> {
            int s = res.getStatusCode().value();
            if (s == 200) return Boolean.TRUE;
            if (s >= 500) throw new TransientDownstreamException("inventory release -> " + s);
            throw new IllegalStateException("unexpected inventory status " + s);
        }));
    }

    /** @return false if the reservation no longer exists (expired / released), true if committed (or already committed). */
    @CircuitBreaker(name = "inventory") @Retry(name = "inventory")
    public boolean commit(String orderId) {
        return Http.call(() -> http.post().uri("/inventory/reservations/{id}/commit", orderId).exchange((req, res) -> {
            int s = res.getStatusCode().value();
            if (s == 200) return true;
            if (s == 404) return false;
            if (s >= 500) throw new TransientDownstreamException("inventory commit -> " + s);
            throw new IllegalStateException("unexpected inventory status " + s);
        }));
    }
}
