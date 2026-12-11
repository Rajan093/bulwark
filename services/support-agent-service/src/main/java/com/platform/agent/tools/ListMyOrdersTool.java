package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrderInfo;
import com.platform.agent.orders.OrdersApi;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Compact on purpose: a small model given 70 full orders ran out of context, lost its instructions and mixed orders up.
 * It gets the newest {@value #SHOWN} (optionally of one status), one line each, and the counts of everything else.
 */
@Component
public class ListMyOrdersTool implements AgentTool {
    static final int SHOWN = 10;
    private static final Set<String> STATUSES = Set.of("PENDING", "CONFIRMED", "FAILED", "COMPENSATION_PENDING", "CANCELLED", "SHIPPED", "DELIVERED", "REFUNDED");

    private final OrdersApi orders;
    public ListMyOrdersTool(OrdersApi orders) { this.orders = orders; }

    @Override public ToolSpec spec() {
        return new ToolSpec("listMyOrders", """
            List the logged-in customer's own orders, newest first: id, status, total and the date it was placed.
            Returns at most 10, plus how many orders the customer has in each status.
            Use it when the customer asks about "my orders", or wants to cancel or refund but has not said which order.
            Optional: status, one of CONFIRMED, DELIVERED, SHIPPED, CANCELLED, REFUNDED, FAILED, to list only those.
            It can only ever show the current customer's orders.""",
            ToolSpec.object(Map.of("status", ToolSpec.string("optional: only orders with this status, e.g. DELIVERED"))));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String status = Args.text(args, "status", 30, "").trim().toUpperCase();
        if (!status.isEmpty() && !STATUSES.contains(status)) throw new Args.Invalid("status must be one of " + String.join(", ", new java.util.TreeSet<>(STATUSES)));

        List<OrderInfo> mine = orders.list(ctx.token()).stream()
            .filter(o -> ctx.userId().equals(o.customerId()))          // belt and braces: never show anything not ours
            .toList();
        Map<String, Integer> counts = new TreeMap<>();
        for (OrderInfo o : mine) counts.merge(o.status(), 1, Integer::sum);

        List<OrderInfo> matching = status.isEmpty() ? mine : mine.stream().filter(o -> status.equals(o.status())).toList();
        List<Map<String, Object>> shown = new java.util.ArrayList<>();
        for (OrderInfo o : matching.stream().limit(SHOWN).toList()) shown.add(line(shown.size() + 1, o));   // n=1 is the newest

        String what = status.isEmpty() ? "order(s)" : status + " order(s)";
        String message = matching.size() + " " + what + " found" + (matching.size() > SHOWN ? "; showing the newest " + SHOWN : "")
            + ". All orders by status: " + (counts.isEmpty() ? "none" : counts.toString().replaceAll("[{}]", ""))
            + ". Order ids must be copied exactly as given.";
        return ToolResult.ok(message, shown);
    }

    private static Map<String, Object> line(int n, OrderInfo o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", n);                 // a 7B model listed them oldest first; numbering keeps the order
        m.put("id", o.id());
        m.put("status", o.status());
        m.put("total", o.total());
        if (o.createdAt() != null) m.put("placedOn", o.createdAt().atOffset(ZoneOffset.UTC).toLocalDate().toString());
        return m;
    }
}
