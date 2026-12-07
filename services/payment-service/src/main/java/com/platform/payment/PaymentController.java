package com.platform.payment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.Map;

@RestController
public class PaymentController {
    public record ChargeRequest(@NotBlank String orderId, @NotNull @DecimalMin("0.01") BigDecimal amount,
                                String currency) {}
    public record RefundRequest(@NotNull @DecimalMin("0.01") BigDecimal amount, String reason) {}
    public record ChaosRequest(Long latencyMs, Double declineRate, Double errorRate, Double timeoutRate,
                               Long timeoutMs, Boolean down) {}

    private final PaymentService service;
    private final MockGateway gateway;

    public PaymentController(PaymentService service, MockGateway gateway) { this.service = service; this.gateway = gateway; }

    @PostMapping("/payments")
    public ResponseEntity<Map<String, Object>> charge(@RequestHeader("Idempotency-Key") @NotBlank String key,
                                                      @Valid @RequestBody ChargeRequest req) {
        ApiResult r = service.charge(key, req.orderId(), req.amount(), req.currency() == null ? "INR" : req.currency());
        return ResponseEntity.status(r.status()).body(r.body());
    }

    @PostMapping("/payments/{orderId}/refunds")
    public ResponseEntity<Map<String, Object>> refund(@RequestHeader("Idempotency-Key") @NotBlank String key,
                                                      @PathVariable String orderId,
                                                      @Valid @RequestBody RefundRequest req) {
        ApiResult r = service.refund(key, orderId, req.amount(), req.reason());
        return ResponseEntity.status(r.status()).body(r.body());
    }

    @GetMapping("/payments/{orderId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String orderId) {
        Map<String, Object> p = service.get(orderId);
        return p == null ? ResponseEntity.status(404).body(Map.of("error", "NOT_FOUND")) : ResponseEntity.ok(p);
    }

    /** Chaos switch for demos/tests: make the mock bank slow, flaky or completely down. Not for production. */
    @PostMapping("/admin/chaos")
    public Map<String, Object> chaos(@RequestBody ChaosRequest c) {
        gateway.configure(
            c.latencyMs() == null ? 20 : c.latencyMs(),
            c.declineRate() == null ? 0 : c.declineRate(),
            c.errorRate() == null ? 0 : c.errorRate(),
            c.timeoutRate() == null ? 0 : c.timeoutRate(),
            c.timeoutMs() == null ? 3000 : c.timeoutMs(),
            c.down() != null && c.down());
        return Map.of("ok", true);
    }
}
