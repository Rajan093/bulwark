package com.platform.agent.tools;

import com.platform.agent.orders.OrderInfo;
import com.platform.agent.policy.RefundPolicy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Compact order summaries for the model, including what the rules currently allow, so it does not have to guess. */
final class OrderViews {
    private OrderViews() {}

    static Map<String, Object> summary(OrderInfo o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id());
        m.put("status", o.status());
        m.put("total", o.total());
        m.put("createdAt", o.createdAt());
        if (o.deliveredAt() != null) m.put("deliveredAt", o.deliveredAt());
        List<String> items = new ArrayList<>();
        if (o.items() != null) for (Map<String, Object> i : o.items()) items.add(i.get("productId") + " x" + i.get("quantity"));
        m.put("items", items);
        return m;
    }

    static Map<String, Object> detail(OrderInfo o, RefundPolicy policy) {
        Map<String, Object> m = summary(o);
        if (o.failureReason() != null) m.put("failureReason", o.failureReason());
        List<String> allowed = new ArrayList<>();
        if (policy.checkCancel(o).kind() == RefundPolicy.Kind.ALLOW) allowed.add("cancel");
        if (policy.checkRefund(o, o.total(), Instant.now()).kind() != RefundPolicy.Kind.DENY) allowed.add("refund (up to " + o.total().toPlainString() + ")");
        m.put("allowedActions", allowed);
        m.put("facts", facts(o, policy, Instant.now()));
        return m;
    }

    /**
     * The order's situation in plain words, written by code. A 7B model given only "status": "CONFIRMED" once told a customer
     * the order "has already shipped"; with the facts spelled out it only has to repeat them.
     */
    static String facts(OrderInfo o, RefundPolicy policy, Instant now) {
        int window = policy.windowDays();
        return switch (String.valueOf(o.status())) {
            case "CONFIRMED" -> "Paid and NOT shipped yet. It can be cancelled now, with a full refund. It cannot be returned or refunded until it has been delivered.";
            case "PENDING", "COMPENSATION_PENDING" -> "Still being processed. Nothing can be done to it until it settles, which happens by itself.";
            case "SHIPPED" -> "Shipped and on its way, NOT delivered yet. It can no longer be cancelled, and it can be refunded only after delivery.";
            case "DELIVERED" -> {
                if (o.deliveredAt() == null) yield "Delivered. It can no longer be cancelled.";
                long days = Math.max(0, java.time.Duration.between(o.deliveredAt(), now).toDays());
                long left = window - days;
                yield left > 0
                    ? "Delivered " + days + " day(s) ago. It can be returned for a refund for " + left + " more day(s) (the window is " + window + " days). It can no longer be cancelled."
                    : "Delivered " + days + " day(s) ago, outside the " + window + "-day return window: it can no longer be refunded or cancelled.";
            }
            case "CANCELLED" -> "Cancelled. The payment is refunded in full. Nothing more can be done to it.";
            case "REFUNDED" -> "A refund has been issued for this order. Nothing more can be done to it.";
            case "FAILED" -> "This order failed" + (o.failureReason() == null ? "" : " (" + o.failureReason() + ")") + " and was never completed; any charge was reversed. Nothing can be done to it; the customer can simply order again.";
            default -> "Status " + o.status() + ".";
        };
    }
}
