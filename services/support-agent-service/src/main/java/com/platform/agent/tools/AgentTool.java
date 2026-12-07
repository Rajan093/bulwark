package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;

import java.util.Map;

public interface AgentTool {
    ToolSpec spec();
    ToolResult execute(ToolContext ctx, Map<String, Object> args);
}
