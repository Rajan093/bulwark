package com.platform.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.agent.tools.ToolResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/** Every tool call the model attempted, whether code allowed it or not. This is what makes the agent reviewable. */
@Repository
public class AuditRepository {
    private final JdbcTemplate jdbc; private final ObjectMapper json;
    public AuditRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public void record(String conversationId, String userId, int step, String tool, Map<String, Object> args, ToolResult r, boolean dryRun) {
        String argsJson;
        try { argsJson = json.writeValueAsString(args == null ? Map.of() : args); } catch (Exception e) { argsJson = "{}"; }
        jdbc.update("INSERT INTO audit_log (conversation_id, user_id, step, tool, args, decision, code, result, dry_run) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)",
            conversationId, userId, step, tool, argsJson, r.decision().name(), r.code(), r.message(), dryRun);
    }

    public List<Map<String, Object>> forConversation(String conversationId) {
        return jdbc.queryForList("SELECT step, tool, args::text AS args, decision, code, result, dry_run, created_at FROM audit_log WHERE conversation_id = ? ORDER BY id", conversationId);
    }
}
