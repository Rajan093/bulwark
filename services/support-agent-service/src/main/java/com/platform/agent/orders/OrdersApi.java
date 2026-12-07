package com.platform.agent.orders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * The agent's ONLY way to touch orders: the Order service's public API, called with the customer's own token.
 * There is deliberately no method that takes a user id: who the caller is comes from the token, not from the model.
 */
public interface OrdersApi {
    List<OrderInfo> list(String token);
    OrderInfo get(String token, String orderId);
    OrderInfo cancel(String token, String orderId);
    Map<String, Object> refund(String token, String orderId, BigDecimal amount, String reason, String idempotencyKey);

    /** The Order service said no (404 not yours / not found, 422 a business rule, 400 bad input). */
    class Rejected extends RuntimeException {
        public final int status; public final String code;
        public Rejected(int status, String code, String message) { super(message); this.status = status; this.code = code; }
    }

    /** The Order service could not be reached or failed (5xx). Nothing was changed as far as we know. */
    class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
    }
}
