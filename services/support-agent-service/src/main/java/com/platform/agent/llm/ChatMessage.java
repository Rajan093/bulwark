package com.platform.agent.llm;

import java.util.List;

/** One message in the model's context. role = system | user | assistant | tool. */
public record ChatMessage(String role, String content, List<ToolCall> toolCalls, String toolName) {
    public ChatMessage { content = content == null ? "" : content; toolCalls = toolCalls == null ? List.of() : toolCalls; }
    public static ChatMessage system(String text) { return new ChatMessage("system", text, null, null); }
    public static ChatMessage user(String text) { return new ChatMessage("user", text, null, null); }
    public static ChatMessage assistant(String text, List<ToolCall> calls) { return new ChatMessage("assistant", text, calls, null); }
    public static ChatMessage tool(String toolName, String json) { return new ChatMessage("tool", json, null, toolName); }
}
