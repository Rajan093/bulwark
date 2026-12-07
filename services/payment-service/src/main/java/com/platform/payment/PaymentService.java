package com.platform.payment;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class PaymentService {
    private final JdbcTemplate jdbc;
    private final IdempotencyService idempotency;
    private final MockGateway gateway;
    private final MeterRegistry metrics;
    private final TransactionTemplate tx;

    public PaymentService(JdbcTemplate jdbc, IdempotencyService idempotency, MockGateway gateway,
                          MeterRegistry metrics, TransactionTemplate tx) {
        this.jdbc = jdbc; this.idempotency = idempotency; this.gateway = gateway; this.metrics = metrics; this.tx = tx;
    }

    public ApiResult charge(String key, String orderId, BigDecimal amount, String currency) {
        BigDecimal amt = amount.setScale(2, RoundingMode.HALF_UP);
        String hash = hash("charge|" + orderId + "|" + amt.toPlainString() + "|" + currency);
        return idempotency.execute(key, "charge", hash, () -> doCharge(orderId, amt, currency));
    }

    private ApiResult doCharge(String orderId, BigDecimal amount, String currency) {
        // A previous attempt may have charged and then died before storing its response.
        // The unique order_id row is the proof; never call the bank twice for the same order.
        List<Map<String, Object>> existing = jdbc.queryForList(
            "SELECT amount, currency, status FROM payment WHERE order_id = ?", orderId);
        if (!existing.isEmpty()) {
            Map<String, Object> p = existing.get(0);
            if (((BigDecimal) p.get("amount")).compareTo(amount) != 0)
                return ApiResult.rejected(422, "ORDER_ALREADY_CHARGED", "order was charged with a different amount");
            metrics.counter("payment.charge", "result", "already_charged").increment();
            return ApiResult.ok(chargedBody(orderId, amount, currency));
        }

        MockGateway.Outcome outcome = gateway.call();
        switch (outcome) {
            case DECLINED -> { metrics.counter("payment.charge", "result", "declined").increment(); return ApiResult.declined("the card was declined"); }
            case ERROR    -> { metrics.counter("payment.charge", "result", "gateway_error").increment(); return ApiResult.transientFailure(503, "GATEWAY_ERROR"); }
            case TIMEOUT  -> { metrics.counter("payment.charge", "result", "gateway_timeout").increment(); return ApiResult.transientFailure(504, "GATEWAY_TIMEOUT"); }
            case OK -> { /* fall through */ }
        }
        jdbc.update("INSERT INTO payment(order_id, amount, currency, status) VALUES (?, ?, ?, 'CHARGED') ON CONFLICT DO NOTHING",
                    orderId, amount, currency);
        metrics.counter("payment.charge", "result", "ok").increment();
        return ApiResult.ok(chargedBody(orderId, amount, currency));
    }

    public ApiResult refund(String key, String orderId, BigDecimal amount, String reason) {
        BigDecimal amt = amount.setScale(2, RoundingMode.HALF_UP);
        String hash = hash("refund|" + orderId + "|" + amt.toPlainString() + "|" + reason);
        return idempotency.execute(key, "refund", hash, () -> doRefund(orderId, amt, reason));
    }

    private ApiResult doRefund(String orderId, BigDecimal amount, String reason) {
        MockGateway.Outcome outcome = gateway.call();
        switch (outcome) {
            case ERROR   -> { return ApiResult.transientFailure(503, "GATEWAY_ERROR"); }
            case TIMEOUT -> { return ApiResult.transientFailure(504, "GATEWAY_TIMEOUT"); }
            default -> { /* OK; refunds are not declined */ }
        }
        // Row lock serialises concurrent refunds on the same order so the cap cannot be raced past.
        return tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT amount, refunded_amount FROM payment WHERE order_id = ? FOR UPDATE", orderId);
            if (rows.isEmpty()) return ApiResult.rejected(404, "NOT_FOUND", "no payment for order " + orderId);
            BigDecimal charged = (BigDecimal) rows.get(0).get("amount");
            BigDecimal refunded = (BigDecimal) rows.get(0).get("refunded_amount");
            BigDecimal total = refunded.add(amount);
            if (total.compareTo(charged) > 0)
                return ApiResult.rejected(422, "REFUND_EXCEEDS_CHARGE",
                    "already refunded " + refunded + " of " + charged + ", cannot refund " + amount + " more");
            String newStatus = total.compareTo(charged) == 0 ? "REFUNDED" : "PARTIALLY_REFUNDED";
            jdbc.update("INSERT INTO refund(order_id, amount, reason) VALUES (?, ?, ?)", orderId, amount, reason);
            jdbc.update("UPDATE payment SET refunded_amount = ?, status = ? WHERE order_id = ?", total, newStatus, orderId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("orderId", orderId); body.put("refunded", amount); body.put("totalRefunded", total); body.put("status", newStatus);
            metrics.counter("payment.refund", "result", "ok").increment();
            return ApiResult.ok(body);
        });
    }

    public Map<String, Object> get(String orderId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT order_id, amount, currency, refunded_amount, status FROM payment WHERE order_id = ?", orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long paymentCount(String orderId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM payment WHERE order_id = ?", Long.class, orderId);
        return n == null ? 0 : n;
    }

    private static Map<String, Object> chargedBody(String orderId, BigDecimal amount, String currency) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderId", orderId); body.put("amount", amount); body.put("currency", currency); body.put("status", "CHARGED");
        return body;
    }

    private static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
