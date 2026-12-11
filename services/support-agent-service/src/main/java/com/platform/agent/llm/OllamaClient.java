package com.platform.agent.llm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A local model served by Ollama (free, runs on this machine). Uses Ollama's /api/chat with native tool calling. */
public class OllamaClient implements LlmClient {
    private final RestClient http;
    private final String model;
    private final int numCtx;
    private final ObjectMapper json;

    public OllamaClient(String baseUrl, String model, int timeoutSeconds, int numCtx, ObjectMapper json) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
        f.setReadTimeout((int) Duration.ofSeconds(timeoutSeconds).toMillis());
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
        this.model = model;
        this.numCtx = numCtx;
        this.json = json;
    }

    @Override public String name() { return "ollama:" + model; }

    @Override public LlmReply chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.put("stream", false);
        body.putObject("options")
            .put("temperature", 0)                              // as repeatable as a language model gets
            .put("num_ctx", numCtx);                            // big enough that the system prompt is never cut off
        ArrayNode ms = body.putArray("messages");
        for (ChatMessage m : messages) {
            ObjectNode n = ms.addObject();
            n.put("role", m.role());
            n.put("content", m.content());
            if ("tool".equals(m.role()) && m.toolName() != null) n.put("tool_name", m.toolName());
            if (!m.toolCalls().isEmpty()) {
                ArrayNode calls = n.putArray("tool_calls");
                for (ToolCall c : m.toolCalls()) {
                    ObjectNode fn = calls.addObject().putObject("function");
                    fn.put("name", c.name());
                    fn.set("arguments", json.valueToTree(c.args()));
                }
            }
        }
        ArrayNode ts = body.putArray("tools");
        for (ToolSpec t : tools) {
            ObjectNode fn = ts.addObject();
            fn.put("type", "function");
            ObjectNode f = fn.putObject("function");
            f.put("name", t.name());
            f.put("description", t.description());
            f.set("parameters", json.valueToTree(t.parameters()));
        }

        JsonNode resp;
        try {
            resp = http.post().uri("/api/chat").contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            throw new Unavailable("ollama: " + e.getMessage(), e);
        }
        if (resp == null || !resp.has("message")) throw new Unavailable("ollama returned no message");
        JsonNode msg = resp.get("message");
        String content = msg.path("content").asText("");
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode tc : msg.path("tool_calls")) {
            JsonNode fn = tc.path("function");
            calls.add(new ToolCall("call-" + UUID.randomUUID(), fn.path("name").asText(), arguments(fn.path("arguments"))));
        }
        if (calls.isEmpty()) {                                  // small models sometimes print the call as JSON text instead
            ToolCall salvaged = salvage(content, tools);
            if (salvaged != null) { calls.add(salvaged); content = ""; }
        }
        return new LlmReply(content, calls, name());
    }

    private Map<String, Object> arguments(JsonNode node) {
        try {
            if (node.isTextual()) node = json.readTree(node.asText());
            return json.convertValue(node, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) { return Map.of(); }
    }

    private ToolCall salvage(String content, List<ToolSpec> tools) {
        String t = content == null ? "" : content.trim();
        if (!t.startsWith("{")) return null;
        try {
            JsonNode n = json.readTree(t);
            String name = n.path("name").asText("");
            Set<String> known = new java.util.HashSet<>();
            tools.forEach(s -> known.add(s.name()));
            if (!known.contains(name)) return null;
            JsonNode args = n.has("arguments") ? n.get("arguments") : n.path("parameters");
            return new ToolCall("call-" + UUID.randomUUID(), name, arguments(args));
        } catch (Exception e) { return null; }
    }
}
