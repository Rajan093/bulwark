package com.platform.agent.approval;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ApprovalRepository {
    public record Approval(String id, String conversationId, String userId, String orderId, BigDecimal amount, String reason,
                           String status, String decidedBy, Instant decidedAt, String result, Instant createdAt) {}

    private static final RowMapper<Approval> MAP = (rs, i) -> new Approval(rs.getString("id"), rs.getString("conversation_id"),
        rs.getString("user_id"), rs.getString("order_id"), rs.getBigDecimal("amount"), rs.getString("reason"), rs.getString("status"),
        rs.getString("decided_by"), rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant(),
        rs.getString("result"), rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;
    public ApprovalRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** Queue a refund for review. Asking twice for the same refund in a conversation returns the same request. */
    public String queue(String conversationId, String userId, String orderId, BigDecimal amount, String reason) {
        jdbc.update("""
            INSERT INTO approval (id, conversation_id, user_id, order_id, amount, reason) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (conversation_id, order_id, amount) DO NOTHING""",
            "apr-" + UUID.randomUUID().toString().substring(0, 8), conversationId, userId, orderId, amount, reason);
        return jdbc.queryForObject("SELECT id FROM approval WHERE conversation_id = ? AND order_id = ? AND amount = ?", String.class, conversationId, orderId, amount);
    }

    public Optional<Approval> find(String id) { return jdbc.query("SELECT * FROM approval WHERE id = ?", MAP, id).stream().findFirst(); }

    public List<Approval> byStatus(String status) { return jdbc.query("SELECT * FROM approval WHERE status = ? ORDER BY created_at", MAP, status); }

    /** Exactly one caller wins the right to decide a pending request. */
    public boolean claim(String id) { return jdbc.update("UPDATE approval SET status = 'APPROVING' WHERE id = ? AND status = 'PENDING'", id) == 1; }

    public void release(String id) { jdbc.update("UPDATE approval SET status = 'PENDING' WHERE id = ? AND status = 'APPROVING'", id); }

    public void finish(String id, String status, String decidedBy, String result) {
        jdbc.update("UPDATE approval SET status = ?, decided_by = ?, decided_at = now(), result = ? WHERE id = ?", status, decidedBy, result, id);
    }

    public boolean reject(String id, String decidedBy) {
        return jdbc.update("UPDATE approval SET status = 'REJECTED', decided_by = ?, decided_at = now() WHERE id = ? AND status = 'PENDING'", decidedBy, id) == 1;
    }
}
