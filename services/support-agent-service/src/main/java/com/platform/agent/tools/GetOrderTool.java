package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrderInfo;
import com.platform.agent.orders.OrdersApi;
import com.platform.agent.policy.RefundPolicy;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class GetOrderTool implements AgentTool {
    private final OrdersApi orders; private final RefundPolicy policy;
    public GetOrderTool(OrdersApi orders, RefundPolicy policy) { this.orders = orders; this.policy = policy; }

    @Override public ToolSpec spec() {
        return new ToolSpec("getOrder", """
            Look up one of the customer's orders by id: status, total, items, dates, and which actions are currently allowed
            (allowedActions). Use it before cancelling or refunding, and to answer "where is my order" / "what is the status".
            Only the customer's own orders can be found; for any other id the answer is "not found".""",
            ToolSpec.object(Map.of("orderId", ToolSpec.string("the order id, like ord-1a2b3c4d-5e6f")), "orderId"));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        OrderInfo o = orders.get(ctx.token(), Args.orderId(args));
        if (!ctx.userId().equals(o.customerId())) return ToolResult.deny("NOT_FOUND", "I can't find that order on your account.");
        return ToolResult.ok("order found", OrderViews.detail(o, policy));
    }
}
