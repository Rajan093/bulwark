package com.platform.agent.policy;

import com.platform.agent.orders.OrderInfo;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;

/**
 * The HARD rules, in code, checked inside every tool. The model proposes; this decides.
 * (The Order service enforces the same rules again on its side. The agent checks first so it can explain a refusal clearly
 * and so a refund above the approval limit never even reaches the Order service until a human says yes.)
 */
@Component
public class RefundPolicy {
    public enum Kind { ALLOW, DENY, NEEDS_APPROVAL }

    public record Decision(Kind kind, String code, String message) {
        static Decision allow() { return new Decision(Kind.ALLOW, "OK", "allowed"); }
        static Decision deny(String code, String message) { return new Decision(Kind.DENY, code, message); }
        static Decision approval(String message) { return new Decision(Kind.NEEDS_APPROVAL, "NEEDS_APPROVAL", message); }
    }

    private final PolicyConfig cfg;
    public RefundPolicy(PolicyConfig cfg) { this.cfg = cfg; }

    public int windowDays() { return cfg.refundWindowDays(); }

    public Decision checkCancel(OrderInfo o) {
        if ("CANCELLED".equals(o.status())) return Decision.deny("ALREADY_CANCELLED", "this order is already cancelled");
        if (!"CONFIRMED".equals(o.status()))
            return Decision.deny("NOT_CANCELLABLE", "an order can only be cancelled before it ships; this one is " + o.status()
                + ("DELIVERED".equals(o.status()) ? ". A refund can be requested instead." : ""));
        return Decision.allow();
    }

    public Decision checkRefund(OrderInfo o, BigDecimal amount, Instant now) {
        if (amount == null || amount.signum() <= 0) return Decision.deny("INVALID_AMOUNT", "the refund amount must be more than zero");
        if (!"DELIVERED".equals(o.status()))
            return Decision.deny("NOT_DELIVERED", "only delivered orders can be refunded; this one is " + o.status()
                + ("CONFIRMED".equals(o.status()) ? ". It has not shipped, so it can be cancelled instead." : ""));
        if (o.deliveredAt() == null || Duration.between(o.deliveredAt(), now).toDays() > cfg.refundWindowDays())
            return Decision.deny("RETURN_WINDOW_EXPIRED", "refunds are only possible within " + cfg.refundWindowDays() + " days of delivery");
        if (amount.compareTo(o.total()) > 0)
            return Decision.deny("REFUND_EXCEEDS_ORDER_TOTAL", "the refund (" + amount.toPlainString() + ") is more than the order total (" + o.total().toPlainString() + ")");
        if (amount.compareTo(cfg.approvalLimit()) > 0)
            return Decision.approval("refunds above " + cfg.approvalLimit().toPlainString() + " need a human reviewer");
        return Decision.allow();
    }
}
