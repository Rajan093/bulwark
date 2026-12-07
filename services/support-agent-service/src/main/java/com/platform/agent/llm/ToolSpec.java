package com.platform.agent.llm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What the model is told about a tool. The description IS a prompt: it decides when the model reaches for the tool. */
public record ToolSpec(String name, String description, Map<String, Object> parameters) {

    public static Map<String, Object> object(Map<String, Map<String, Object>> properties, String... required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", properties);
        m.put("required", List.of(required));
        return m;
    }
    public static Map<String, Object> string(String description) { return Map.of("type", "string", "description", description); }
    public static Map<String, Object> number(String description) { return Map.of("type", "number", "description", description); }
}
