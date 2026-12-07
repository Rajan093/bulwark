package com.platform.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.agent.llm.ChatMessage;
import com.platform.agent.llm.ToolCall;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class ConversationRepository {
    public record Conversation(String id, String userId, int toolCalls) {}

    private final JdbcTemplate jdbc; private final ObjectMapper json;
    public ConversationRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public void create(String id, String userId) { jdbc.update("INSERT INTO conversation (id, user_id) VALUES (?, ?)", id, userId); }

    public Optional<Conversation> find(String id) {
        return jdbc.query("SELECT id, user_id, tool_calls FROM conversation WHERE id = ?",
            (rs, i) -> new Conversation(rs.getString(1), rs.getString(2), rs.getInt(3)), id).stream().findFirst();
    }

    /** Atomically counts one more tool call and returns the new total (so concurrent messages cannot dodge the budget). */
    public int addToolCall(String id) {
        return jdbc.queryForObject("UPDATE conversation SET tool_calls = tool_calls + 1 WHERE id = ? RETURNING tool_calls", Integer.class, id);
    }

    public void append(String conversationId, ChatMessage m) {
        String calls = null;
        try { if (!m.toolCalls().isEmpty()) calls = json.writeValueAsString(m.toolCalls()); } catch (Exception e) { throw new IllegalStateException(e); }
        jdbc.update("INSERT INTO message (conversation_id, role, content, tool_calls, tool_name) VALUES (?, ?, ?, ?::jsonb, ?)",
            conversationId, m.role(), m.content(), calls, m.toolName());
    }

    /** The most recent {@code limit} messages, oldest first. */
    public List<ChatMessage> history(String conversationId, int limit) {
        List<ChatMessage> rows = new ArrayList<>(jdbc.query(
            "SELECT role, content, tool_calls::text, tool_name FROM message WHERE conversation_id = ? ORDER BY id DESC LIMIT ?",
            (rs, i) -> new ChatMessage(rs.getString(1), rs.getString(2), parseCalls(rs.getString(3)), rs.getString(4)), conversationId, limit));
        Collections.reverse(rows);
        return rows;
    }

    /** Everything the customer has written in this conversation, joined. Used to check that an order id came from them. */
    public String customerText(String conversationId) {
        return jdbc.queryForObject("SELECT coalesce(string_agg(content, E'\\n' ORDER BY id), '') FROM message WHERE conversation_id = ? AND role = 'user'", String.class, conversationId);
    }

    public List<Map<String, Object>> transcript(String conversationId) {
        return jdbc.queryForList("SELECT role, content, tool_calls::text AS tool_calls, tool_name, created_at FROM message WHERE conversation_id = ? ORDER BY id", conversationId);
    }

    private List<ToolCall> parseCalls(String s) {
        if (s == null) return List.of();
        try { return json.readValue(s, new TypeReference<List<ToolCall>>() {}); } catch (Exception e) { return List.of(); }
    }
}
