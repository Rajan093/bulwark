package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.orders.OrdersApi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The only door from the model to the world. Unknown tool, bad arguments, downstream refusal: all become a result, never a crash. */
@Component
public class ToolRegistry {
    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    public ToolRegistry(List<AgentTool> all) { all.forEach(t -> tools.put(t.spec().name(), t)); }

    public List<ToolSpec> specs() { return tools.values().stream().map(AgentTool::spec).toList(); }

    public ToolResult execute(String name, ToolContext ctx, Map<String, Object> args) {
        AgentTool tool = tools.get(name);
        if (tool == null) return ToolResult.deny("UNKNOWN_TOOL", "there is no tool called '" + name + "'; available: " + String.join(", ", tools.keySet()));
        try {
            return tool.execute(ctx, args == null ? Map.of() : args);
        } catch (Args.Invalid e) {
            return ToolResult.deny("INVALID_ARGUMENT", e.getMessage());
        } catch (OrdersApi.Rejected e) {
            if (e.status == 404) return ToolResult.deny("NOT_FOUND", "I can't find that order on your account.");
            return ToolResult.deny(e.code, e.getMessage());
        } catch (OrdersApi.Unavailable e) {
            return ToolResult.error("the order system is not reachable right now and nothing was changed; please try again in a moment");
        } catch (RuntimeException e) {
            log.error("tool {} failed", name, e);
            return ToolResult.error("something went wrong and nothing was changed");
        }
    }
}
