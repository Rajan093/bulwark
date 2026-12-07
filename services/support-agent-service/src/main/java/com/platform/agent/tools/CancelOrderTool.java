package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrderInfo;
import com.platform.agent.orders.OrdersApi;
import com.platform.agent.policy.RefundPolicy;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class CancelOrderTool implements AgentTool {
    private final OrdersApi orders; private final RefundPolicy policy;
    public CancelOrderTool(OrdersApi orders, RefundPolicy policy) { this.orders = orders; this.policy = policy; }

    @Override public ToolSpec spec() {
        return new ToolSpec("cancelOrder", """
            Cancel one of the customer's orders that has NOT shipped yet (status CONFIRMED). The full amount is refunded automatically.
            Use only when the customer clearly asks to cancel a specific order. Do NOT use for delivered orders (use requestRefund)
            and do NOT guess which order: if it is unclear, call listMyOrders and ask the customer.""",
            ToolSpec.object(Map.of("orderId", ToolSpec.string("the order id, like ord-1a2b3c4d-5e6f")), "orderId"));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String id = Args.orderId(args);
        Args.requireNamedByCustomer(ctx, id);
        OrderInfo o = orders.get(ctx.token(), id);
        if (!ctx.userId().equals(o.customerId())) return ToolResult.deny("NOT_FOUND", "I can't find that order on your account.");
        var decision = policy.checkCancel(o);
        if (decision.kind() != RefundPolicy.Kind.ALLOW) return ToolResult.deny(decision.code(), decision.message());
        if (ctx.dryRun()) return ToolResult.dryRun("dry run: would cancel " + id + " and refund " + o.total().toPlainString());
        OrderInfo after = orders.cancel(ctx.token(), id);
        return ToolResult.ok("order " + id + " cancelled; the full amount is being refunded", OrderViews.summary(after));
    }
}
