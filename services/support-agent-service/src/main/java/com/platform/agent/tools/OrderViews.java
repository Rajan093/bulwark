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
        return m;
    }
}
