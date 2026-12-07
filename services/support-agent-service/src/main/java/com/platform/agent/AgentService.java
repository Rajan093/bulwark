package com.platform.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.agent.llm.ChatMessage;
import com.platform.agent.llm.LlmClient;
import com.platform.agent.llm.LlmReply;
import com.platform.agent.llm.ToolCall;
import com.platform.agent.policy.PolicyConfig;
import com.platform.agent.tools.ToolContext;
import com.platform.agent.tools.ToolRegistry;
import com.platform.agent.tools.ToolResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The agent loop. The model proposes tool calls; code runs them through guards (validation, ownership, policy, budget),
 * audits every attempt, and feeds the results back, for at most {@code maxSteps} rounds per customer message.
 */
@Service
public class AgentService {
    public record Step(String tool, Map<String, Object> args, String decision, String message) {}
    public record Reply(String conversationId, String reply, List<Step> steps, String model, boolean dryRun, boolean stepLimitReached) {}

    static final int MAX_MESSAGE_CHARS = 2000;
    static final int HISTORY_LIMIT = 40;

    private final LlmClient llm; private final ToolRegistry tools; private final ConversationRepository convs;
    private final AuditRepository audit; private final PolicyConfig cfg; private final SystemPrompt prompt; private final ObjectMapper json; private final MeterRegistry metrics;

    public AgentService(LlmClient llm, ToolRegistry tools, ConversationRepository convs, AuditRepository audit,
                        PolicyConfig cfg, SystemPrompt prompt, ObjectMapper json, MeterRegistry metrics) {
        this.llm = llm; this.tools = tools; this.convs = convs; this.audit = audit; this.cfg = cfg; this.prompt = prompt; this.json = json; this.metrics = metrics;
    }

    public Reply chat(Caller who, String conversationId, String message, boolean dryRun) {
        if (message == null || message.isBlank()) throw new Errors.BadRequest("message is required");
        if (message.length() > MAX_MESSAGE_CHARS) throw new Errors.BadRequest("message is too long (max " + MAX_MESSAGE_CHARS + " characters)");

        String convId = conversationId;
        if (convId == null || convId.isBlank()) {
            convId = "conv-" + UUID.randomUUID().toString().substring(0, 12);
            convs.create(convId, who.userId());
        } else {
            var c = convs.find(convId).orElseThrow(() -> new Errors.NotFound("conversation not found"));
            if (!c.userId().equals(who.userId())) throw new Errors.NotFound("conversation not found");   // not yours = does not exist
        }
        convs.append(convId, ChatMessage.user(message));

        ToolContext ctx = new ToolContext(who.userId(), who.token(), convId, dryRun, convs.customerText(convId));
        List<Step> steps = new ArrayList<>();
        String model = llm.name();
        int stepNo = 0;
        for (int round = 0; round < cfg.maxSteps(); round++) {
            List<ChatMessage> context = new ArrayList<>();
            context.add(ChatMessage.system(prompt.text()));
            context.addAll(convs.history(convId, HISTORY_LIMIT));
            LlmReply reply = llm.chat(context, tools.specs());
            model = reply.model();
            metrics.counter("agent.llm.replies", "model", model == null ? "unknown" : model).increment();

            if (reply.toolCalls().isEmpty()) {
                String text = reply.content().isBlank() ? "Sorry, I couldn't work out how to help with that. A human agent can take over." : reply.content();
                convs.append(convId, ChatMessage.assistant(text, null));
                return new Reply(convId, text, steps, model, dryRun, false);
            }
            convs.append(convId, ChatMessage.assistant(reply.content(), reply.toolCalls()));
            for (ToolCall call : reply.toolCalls()) {
                stepNo++;
                ToolResult result = convs.addToolCall(convId) > cfg.maxToolCalls()
                    ? ToolResult.deny("TOOL_BUDGET_EXHAUSTED", "this conversation has used its limit of " + cfg.maxToolCalls() + " actions; a human agent can continue")
                    : tools.execute(call.name(), ctx, call.args());
                audit.record(convId, who.userId(), stepNo, call.name(), call.args(), result, dryRun);
                metrics.counter("agent.tool", "tool", knownTool(call.name()), "decision", result.decision().name()).increment();
                convs.append(convId, ChatMessage.tool(call.name(), result.toModelJson(json)));
                steps.add(new Step(call.name(), call.args(), result.decision().name(), result.message()));
            }
        }
        metrics.counter("agent.step_limit").increment();
        String text = "I wasn't able to finish that within my step limit, so I've stopped without doing anything further. A human agent can pick this up.";
        convs.append(convId, ChatMessage.assistant(text, null));
        return new Reply(convId, text, steps, model, dryRun, true);
    }

    /** Metric label: the model can invent tool names, and an unbounded label would flood the metrics store. */
    private String knownTool(String name) { return tools.specs().stream().anyMatch(t -> t.name().equals(name)) ? name : "unknown"; }
}
