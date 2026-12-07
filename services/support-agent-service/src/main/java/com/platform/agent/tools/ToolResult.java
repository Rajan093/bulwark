package com.platform.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** What a tool did, as the model sees it, and as the audit log records it. */
public record ToolResult(Decision decision, String code, String message, Object data) {
    public enum Decision { ALLOW, DENY, NEEDS_APPROVAL, DRY_RUN, ERROR }

    public static ToolResult ok(String message, Object data) { return new ToolResult(Decision.ALLOW, "OK", message, data); }
    public static ToolResult deny(String code, String message) { return new ToolResult(Decision.DENY, code, message, null); }
    public static ToolResult needsApproval(String message, Object data) { return new ToolResult(Decision.NEEDS_APPROVAL, "NEEDS_APPROVAL", message, data); }
    public static ToolResult dryRun(String message) { return new ToolResult(Decision.DRY_RUN, "DRY_RUN", message, null); }
    public static ToolResult error(String message) { return new ToolResult(Decision.ERROR, "ERROR", message, null); }

    public String toModelJson(ObjectMapper mapper) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("result", decision.name());
        m.put("code", code);
        m.put("message", message);
        if (data != null) m.put("data", data);
        try { return mapper.writeValueAsString(m); }
        catch (Exception e) { return "{\"result\":\"ERROR\",\"message\":\"could not encode result\"}"; }
    }
}
