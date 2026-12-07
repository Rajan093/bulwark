package com.platform.agent.tools;

import com.platform.agent.approval.ApprovalRepository;
import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrderInfo;
import com.platform.agent.orders.OrdersApi;
import com.platform.agent.policy.RefundPolicy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Component
public class RequestRefundTool implements AgentTool {
    private final OrdersApi orders; private final RefundPolicy policy; private final ApprovalRepository approvals;
    public RequestRefundTool(OrdersApi orders, RefundPolicy policy, ApprovalRepository approvals) {
        this.orders = orders; this.policy = policy; this.approvals = approvals;
    }

    @Override public ToolSpec spec() {
        return new ToolSpec("requestRefund", """
            Refund part or all of a DELIVERED order to the original payment method. Use when the customer wants money back
            for a delivered order (damaged, missing or wrong item, or a return). For a FULL refund of the order, leave amount out:
            the system uses the exact order total, never guess a number. For a partial refund (one damaged item) give the amount in
            rupees; it cannot exceed the order total. Refunds above the approval limit are sent to a human reviewer instead of being
            paid immediately. Do NOT use for orders that have not shipped (use cancelOrder). Only say a refund happened if the result says so.""",
            ToolSpec.object(Map.of(
                "orderId", ToolSpec.string("the order id, like ord-1a2b3c4d-5e6f"),
                "amount", ToolSpec.number("rupees to refund; OMIT for a full refund of the whole order"),
                "reason", ToolSpec.string("short reason in the customer's words")), "orderId"));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String id = Args.orderId(args);
        Args.requireNamedByCustomer(ctx, id);
        String reason = Args.text(args, "reason", 300, "customer request");
        OrderInfo o = orders.get(ctx.token(), id);
        if (!ctx.userId().equals(o.customerId())) return ToolResult.deny("NOT_FOUND", "I can't find that order on your account.");
        BigDecimal amount = Args.hasAmount(args) ? Args.amount(args) : o.total().setScale(2);   // full refund: the amount is computed by code, not by the model

        var decision = policy.checkRefund(o, amount, Instant.now());
        switch (decision.kind()) {
            case DENY: return ToolResult.deny(decision.code(), decision.message());
            case NEEDS_APPROVAL:
                if (ctx.dryRun()) return ToolResult.dryRun("dry run: refund of " + amount.toPlainString() + " on " + id + " would be sent for human approval");
                String approvalId = approvals.queue(ctx.conversationId(), ctx.userId(), id, amount, reason);
                return ToolResult.needsApproval("This refund is above the automatic limit, so it has been sent to a human reviewer (request " + approvalId
                    + "). It has NOT been issued yet.", Map.of("approvalId", approvalId, "status", "PENDING"));
            default:
                if (ctx.dryRun()) return ToolResult.dryRun("dry run: would refund " + amount.toPlainString() + " on " + id);
                // Deterministic key: if the model asks for the same refund twice in one conversation, the money moves once.
                String key = "agent-" + UUID.nameUUIDFromBytes((ctx.conversationId() + "|" + id + "|" + amount.toPlainString()).getBytes(StandardCharsets.UTF_8));
                Map<String, Object> r = orders.refund(ctx.token(), id, amount, reason, key);
                return ToolResult.ok("refunded " + amount.toPlainString() + " on " + id, r);
        }
    }
}
