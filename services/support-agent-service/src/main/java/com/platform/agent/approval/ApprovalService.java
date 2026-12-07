package com.platform.agent.approval;

import com.platform.agent.AuditRepository;
import com.platform.agent.Caller;
import com.platform.agent.Errors;
import com.platform.agent.approval.ApprovalRepository.Approval;
import com.platform.agent.orders.OrdersApi;
import com.platform.agent.tools.ToolResult;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * A human decides refunds above the limit. Approving runs the refund with the APPROVER's own token, so the Order service
 * still applies its rules (delivered, inside the window, not more than the total) and the payment shows who approved it.
 */
@Service
public class ApprovalService {
    private final ApprovalRepository repo; private final OrdersApi orders; private final AuditRepository audit;
    public ApprovalService(ApprovalRepository repo, OrdersApi orders, AuditRepository audit) { this.repo = repo; this.orders = orders; this.audit = audit; }

    public Approval approve(Caller admin, String id) {
        Approval a = repo.find(id).orElseThrow(() -> new Errors.NotFound("no such approval request"));
        if (!repo.claim(id)) throw new Errors.Conflict("this request was already decided or is being processed (status " + a.status() + ")");
        try {
            Map<String, Object> r = orders.refund(admin.token(), a.orderId(), a.amount(), "approved by " + admin.userId() + ": " + a.reason(), "approval-" + id);
            repo.finish(id, "APPROVED", admin.userId(), String.valueOf(r));
            audit.record(a.conversationId(), admin.userId(), 0, "approveRefund", Map.of("approvalId", id, "orderId", a.orderId(), "amount", a.amount()),
                ToolResult.ok("refund approved and issued", null), false);
        } catch (OrdersApi.Rejected e) {                 // the Order service's rules said no even after approval: record, do not retry
            repo.finish(id, "FAILED", admin.userId(), e.code + ": " + e.getMessage());
            audit.record(a.conversationId(), admin.userId(), 0, "approveRefund", Map.of("approvalId", id, "orderId", a.orderId()),
                ToolResult.deny(e.code, e.getMessage()), false);
        } catch (OrdersApi.Unavailable e) {              // nothing happened: put it back so it can be retried (same idempotency key)
            repo.release(id);
            throw e;
        }
        return repo.find(id).orElseThrow();
    }

    public Approval reject(Caller admin, String id) {
        Approval a = repo.find(id).orElseThrow(() -> new Errors.NotFound("no such approval request"));
        if (!repo.reject(id, admin.userId())) throw new Errors.Conflict("this request was already decided (status " + a.status() + ")");
        audit.record(a.conversationId(), admin.userId(), 0, "rejectRefund", Map.of("approvalId", id, "orderId", a.orderId(), "amount", a.amount()),
            ToolResult.ok("refund rejected", null), false);
        return repo.find(id).orElseThrow();
    }
}
