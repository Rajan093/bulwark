package com.platform.agent.llm;

import java.util.List;

/** Either final text, or a request to run tools (or both). {@code model} says which provider actually answered. */
public record LlmReply(String content, List<ToolCall> toolCalls, String model) {
    public LlmReply { content = content == null ? "" : content; toolCalls = toolCalls == null ? List.of() : toolCalls; }
    public static LlmReply text(String text, String model) { return new LlmReply(text, List.of(), model); }
    public static LlmReply call(String model, ToolCall... calls) { return new LlmReply("", List.of(calls), model); }
}
