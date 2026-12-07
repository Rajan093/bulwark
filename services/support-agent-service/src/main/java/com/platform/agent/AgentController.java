package com.platform.agent;

import com.platform.agent.approval.ApprovalRepository;
import com.platform.agent.approval.ApprovalRepository.Approval;
import com.platform.agent.approval.ApprovalService;
import com.platform.agent.llm.LlmClient;
import com.platform.agent.orders.OrdersApi;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/agent")
public class AgentController {
    public record ChatRequest(String conversationId, @NotBlank @Size(max = 2000) String message, Boolean dryRun) {}

    private final AgentService agent; private final ConversationRepository convs; private final AuditRepository audit;
    private final ApprovalService approvals; private final ApprovalRepository approvalRepo;

    public AgentController(AgentService agent, ConversationRepository convs, AuditRepository audit, ApprovalService approvals, ApprovalRepository approvalRepo) {
        this.agent = agent; this.convs = convs; this.audit = audit; this.approvals = approvals; this.approvalRepo = approvalRepo;
    }

    @PostMapping("/chat")
    public AgentService.Reply chat(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest req) {
        return agent.chat(Caller.from(jwt), req.conversationId(), req.message(), Boolean.TRUE.equals(req.dryRun()));
    }

    /** The transcript and the audit trail of one conversation: the owner can read it, and so can an admin reviewing it. */
    @GetMapping("/conversations/{id}")
    public Map<String, Object> conversation(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        Caller who = Caller.from(jwt);
        var c = convs.find(id).orElseThrow(() -> new Errors.NotFound("conversation not found"));
        if (!who.admin() && !c.userId().equals(who.userId())) throw new Errors.NotFound("conversation not found");
        return Map.of("id", id, "messages", convs.transcript(id), "audit", audit.forConversation(id));
    }

    @GetMapping("/approvals")
    public List<Approval> pending(@RequestParam(defaultValue = "PENDING") String status) { return approvalRepo.byStatus(status); }

    @PostMapping("/approvals/{id}/approve")
    public Approval approve(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) { return approvals.approve(Caller.from(jwt), id); }

    @PostMapping("/approvals/{id}/reject")
    public Approval reject(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) { return approvals.reject(Caller.from(jwt), id); }

    // ---- errors ----
    @ExceptionHandler(Errors.NotFound.class)
    public ResponseEntity<Map<String, String>> notFound(Errors.NotFound e) { return err(404, "NOT_FOUND", e.getMessage()); }
    @ExceptionHandler(Errors.BadRequest.class)
    public ResponseEntity<Map<String, String>> bad(Errors.BadRequest e) { return err(400, "BAD_REQUEST", e.getMessage()); }
    @ExceptionHandler(Errors.Conflict.class)
    public ResponseEntity<Map<String, String>> conflict(Errors.Conflict e) { return err(409, "CONFLICT", e.getMessage()); }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) { return err(400, "INVALID_REQUEST", "message is required (max 2000 characters)"); }
    @ExceptionHandler({LlmClient.Unavailable.class, OrdersApi.Unavailable.class})
    public ResponseEntity<Map<String, String>> unavailable(RuntimeException e) { return err(503, "SERVICE_UNAVAILABLE", "the assistant is unavailable right now; nothing was changed"); }

    private static ResponseEntity<Map<String, String>> err(int status, String code, String msg) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", msg));
    }
}
