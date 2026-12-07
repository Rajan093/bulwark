package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrdersApi;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class ListMyOrdersTool implements AgentTool {
    private final OrdersApi orders;
    public ListMyOrdersTool(OrdersApi orders) { this.orders = orders; }

    @Override public ToolSpec spec() {
        return new ToolSpec("listMyOrders", """
            List the logged-in customer's own orders, newest first, with id, status, total and dates.
            Use this when the customer asks about "my orders", or wants to cancel or refund but has not said which order.
            Takes no arguments. It can only ever show the current customer's orders.""", ToolSpec.object(Map.of()));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        var mine = orders.list(ctx.token()).stream()
            .filter(o -> ctx.userId().equals(o.customerId()))          // belt and braces: never show anything not ours
            .map(OrderViews::summary).toList();
        return ToolResult.ok(mine.size() + " order(s) found", mine);
    }
}
