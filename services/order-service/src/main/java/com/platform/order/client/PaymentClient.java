package com.platform.order.client;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

/**
 * Calls to the Payment service. Every money-moving call carries an Idempotency-Key that is a pure function of the
 * business operation (e.g. "pay-<orderId>"), so retries, recovery re-runs and even a crashed-and-restarted saga reuse the same key.
 */
@Component
public class PaymentClient {
    public enum ChargeResult { OK, DECLINED }
    public record RefundResult(boolean ok, String error, String status) {}
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private final RestClient http;

    public PaymentClient(@Value("${downstream.payment-url}") String url,
                         @Value("${downstream.connect-timeout-ms}") int connect,
                         @Value("${downstream.read-timeout-ms}") int read) {
        this.http = Http.client(url, connect, read);
    }

    @CircuitBreaker(name = "payment") @Retry(name = "payment")
    public ChargeResult charge(String orderId, BigDecimal amount) {
        var body = Map.of("orderId", orderId, "amount", amount, "currency", "INR");
        return Http.call(() -> http.post().uri("/payments").header("Idempotency-Key", "pay-" + orderId)
            .contentType(MediaType.APPLICATION_JSON).body(body).exchange((req, res) -> {
                int s = res.getStatusCode().value();
                if (s == 200) return ChargeResult.OK;
                if (s == 402) return ChargeResult.DECLINED;
                if (s >= 500 || s == 409) throw new TransientDownstreamException("payment charge -> " + s);   // 409 = original still in flight
                throw new IllegalStateException("unexpected payment status " + s);
            }));
    }

    @CircuitBreaker(name = "payment") @Retry(name = "payment")
    public RefundResult refund(String orderId, BigDecimal amount, String reason, String idempotencyKey) {
        var body = Map.of("amount", amount, "reason", reason == null ? "" : reason);
        return Http.call(() -> http.post().uri("/payments/{id}/refunds", orderId).header("Idempotency-Key", idempotencyKey)
            .contentType(MediaType.APPLICATION_JSON).body(body).exchange((req, res) -> {
                int s = res.getStatusCode().value();
                if (s == 200) { Map<String, Object> b = res.bodyTo(MAP); return new RefundResult(true, null, String.valueOf(b.get("status"))); }
                if (s == 404 || s == 422) { Map<String, Object> b = res.bodyTo(MAP); return new RefundResult(false, String.valueOf(b.get("error")), null); }
                if (s >= 500 || s == 409) throw new TransientDownstreamException("payment refund -> " + s);
                throw new IllegalStateException("unexpected payment status " + s);
            }));
    }

    @CircuitBreaker(name = "payment") @Retry(name = "payment")
    public Optional<Map<String, Object>> payment(String orderId) {
        return Http.call(() -> http.get().uri("/payments/{id}", orderId).exchange((req, res) -> {
            int s = res.getStatusCode().value();
            if (s == 200) return Optional.of(res.bodyTo(MAP));
            if (s == 404) return Optional.<Map<String, Object>>empty();
            if (s >= 500) throw new TransientDownstreamException("payment get -> " + s);
            throw new IllegalStateException("unexpected payment status " + s);
        }));
    }
}
