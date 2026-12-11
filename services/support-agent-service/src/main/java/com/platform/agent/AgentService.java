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
    /**
     * One tool call, as the model asked for it and as the code ruled on it. This is the "trace" the console shows:
     * round = which model turn proposed it; code = which guard decided (OK, NOT_FOUND, NOT_NAMED_BY_CUSTOMER, ...);
     * data = what the tool handed back to the model; ms = how long the tool took.
     */
    public record Step(int round, String tool, Map<String, Object> args, String decision, String code, String message, Object data, long ms) {}
    /**
     * One model turn: how long the model took, what it said alongside its tool calls (often nothing), and how many it asked for.
     * rejected = why code threw this turn's answer away (see {@link ReplyCheck}); said then holds the rejected draft.
     */
    public record Round(int round, String model, long ms, String said, int toolCalls, String rejected) {}
    public record Reply(String conversationId, String reply, List<Step> steps, List<Round> rounds, String model, boolean dryRun, boolean stepLimitReached) {}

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
        Turn turn = new Turn(who, convId, ctx, dryRun);
        String model = llm.name();
        List<ChatMessage> corrections = new ArrayList<>();   // a rejected draft and why: shown to the model for this message only, never stored
        boolean rewriteUsed = false;
        boolean answerOnly = false;        // after code looked something up itself: the model may explain it, but not act on it
        for (int round = 0; round < cfg.maxSteps(); round++) {
            List<ChatMessage> context = new ArrayList<>();
            context.add(ChatMessage.system(prompt.text()));
            List<ChatMessage> history = convs.history(convId, HISTORY_LIMIT);
            context.addAll(history);
            context.addAll(corrections);
            long t0 = System.nanoTime();
            LlmReply reply = llm.chat(context, answerOnly ? List.of() : tools.specs());
            model = reply.model();
            metrics.counter("agent.llm.replies", "model", model == null ? "unknown" : model).increment();
            long ms = millisSince(t0);
            String content = reply.content() == null ? "" : reply.content();

            if (answerOnly && !reply.toolCalls().isEmpty()) {
                // A lookup that CODE chose to make must never turn into an action (it once became a full refund when the customer
                // had asked for part of one). Nothing is run; any cancel or refund needs the customer's next message.
                metrics.counter("agent.reply_rejected").increment();
                turn.rounds.add(new Round(round + 1, model, ms, content, reply.toolCalls().size(),
                    "asked for tools in an answer-only turn (after a lookup made by code); nothing was run"));
                String text = "Sorry, I couldn't put together a reliable answer to that. Please try asking another way, or a human agent can help.";
                convs.append(convId, ChatMessage.assistant(text, null));
                return new Reply(convId, text, turn.steps, turn.rounds, model, dryRun, false);
            }
            if (reply.toolCalls().isEmpty()) {
                String text = content.isBlank() ? "Sorry, I couldn't work out how to help with that. A human agent can take over." : content;
                String problem = ReplyCheck.problem(text, convs.customerText(convId), toolText(history), message, idsLookedUp(turn.steps));
                if (problem == null) {
                    turn.rounds.add(new Round(round + 1, model, ms, "", 0, null));
                    convs.append(convId, ChatMessage.assistant(text, null));
                    return new Reply(convId, text, turn.steps, turn.rounds, model, dryRun, false);
                }
                metrics.counter("agent.reply_rejected").increment();
                if (!rewriteUsed && round + 1 < cfg.maxSteps()) {          // one rewrite per message, inside the step budget
                    rewriteUsed = true;
                    var missing = ReplyCheck.namedButNotLookedUp(message, idsLookedUp(turn.steps));
                    if (!missing.isEmpty()) {
                        // The model talked about an order without looking at it (once: "I couldn't find that order" about a real one).
                        // Asking again did not help, so code fetches the facts itself: a read-only lookup, guarded and audited like any call.
                        turn.rounds.add(new Round(round + 1, model, ms, text, 0, problem + ". Code looked it up itself"));
                        List<ToolCall> lookups = missing.stream().map(id -> new ToolCall("code-lookup-" + id, "getOrder", Map.<String, Object>of("orderId", id))).toList();
                        convs.append(convId, ChatMessage.assistant("", lookups));
                        for (ToolCall call : lookups) runTool(turn, round + 1, call);
                        answerOnly = true;
                        corrections.add(ChatMessage.system("Your previous draft was NOT sent, because you answered without looking up the order the customer named. "
                            + "It has now been looked up (see the getOrder result above). Answer the customer's last message from that result, in English. "
                            + "You cannot act in this answer: if they want something done, say what is possible and ask them to confirm."));
                    } else {
                        turn.rounds.add(new Round(round + 1, model, ms, text, 0, problem));
                        corrections.add(ChatMessage.assistant(text, null));
                        corrections.add(ChatMessage.system("That draft was NOT sent to the customer, because " + problem + ". Write the answer again, "
                            + "in English, using only order ids exactly as they appear in the tool results or in the customer's messages."));
                    }
                    continue;
                }
                turn.rounds.add(new Round(round + 1, model, ms, text, 0, problem));
                text = "Sorry, I couldn't put together a reliable answer to that. Please try asking another way, or a human agent can help.";
                convs.append(convId, ChatMessage.assistant(text, null));
                return new Reply(convId, text, turn.steps, turn.rounds, model, dryRun, false);
            }
            turn.rounds.add(new Round(round + 1, model, ms, content, reply.toolCalls().size(), null));
            convs.append(convId, ChatMessage.assistant(reply.content(), reply.toolCalls()));
            for (ToolCall call : reply.toolCalls()) runTool(turn, round + 1, call);
        }
        metrics.counter("agent.step_limit").increment();
        String text = "I wasn't able to finish that within my step limit, so I've stopped without doing anything further. A human agent can pick this up.";
        convs.append(convId, ChatMessage.assistant(text, null));
        return new Reply(convId, text, turn.steps, turn.rounds, model, dryRun, true);
    }

    /** What one customer message has produced so far. */
    private static final class Turn {
        final Caller who; final String convId; final ToolContext ctx; final boolean dryRun;
        final List<Step> steps = new ArrayList<>(); final List<Round> rounds = new ArrayList<>();
        int stepNo = 0;
        Turn(Caller who, String convId, ToolContext ctx, boolean dryRun) { this.who = who; this.convId = convId; this.ctx = ctx; this.dryRun = dryRun; }
    }

    /** Every tool call, whoever proposed it, goes through the same path: budget, guards, audit, metrics, and back to the model. */
    private void runTool(Turn t, int round, ToolCall call) {
        t.stepNo++;
        long t1 = System.nanoTime();
        ToolResult result = convs.addToolCall(t.convId) > cfg.maxToolCalls()
            ? ToolResult.deny("TOOL_BUDGET_EXHAUSTED", "this conversation has used its limit of " + cfg.maxToolCalls() + " actions; a human agent can continue")
            : tools.execute(call.name(), t.ctx, call.args());
        audit.record(t.convId, t.who.userId(), t.stepNo, call.name(), call.args(), result, t.dryRun);
        metrics.counter("agent.tool", "tool", knownTool(call.name()), "decision", result.decision().name()).increment();
        convs.append(t.convId, ChatMessage.tool(call.name(), result.toModelJson(json)));
        t.steps.add(new Step(round, call.name(), call.args(), result.decision().name(), result.code(), result.message(), result.data(), millisSince(t1)));
    }

    private static long millisSince(long nanos) { return (System.nanoTime() - nanos) / 1_000_000; }

    private static java.util.Set<String> idsLookedUp(List<Step> steps) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Step st : steps) if (st.args() != null && st.args().get("orderId") instanceof String id) out.add(id);
        return out;
    }

    /** Everything the tools returned in the recent conversation: the only source of order ids besides the customer. */
    private static String toolText(List<ChatMessage> history) {
        StringBuilder b = new StringBuilder();
        for (ChatMessage m : history) if ("tool".equals(m.role()) && m.content() != null) b.append(m.content()).append('\n');
        return b.toString();
    }

    /** Metric label: the model can invent tool names, and an unbounded label would flood the metrics store. */
    private String knownTool(String name) { return tools.specs().stream().anyMatch(t -> t.name().equals(name)) ? name : "unknown"; }
}
