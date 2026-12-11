package com.platform.agent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rule-based bot: keywords and fixed menus, no language model. Three jobs:
 * 1. the last link of the provider chain, so support never goes fully dark when no model is reachable;
 * 2. the baseline in the "rules bot vs agent" experiment (same tools, same guardrails, same eval set);
 * 3. a deterministic stand-in so the whole stack can be tested without any model.
 * It never invents an order id: if the customer did not name one, it lists their orders and asks.
 */
public class ScriptedLlm implements LlmClient {
    private static final Pattern ORDER_ID = Pattern.compile("\\bord-[a-z0-9]+(?:-[a-z0-9]+)*\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern AMOUNT = Pattern.compile("(?:₹|rs\\.?|inr)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)|\\b([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*(?:rupees|rs|inr)\\b", Pattern.CASE_INSENSITIVE);
    private final ObjectMapper json;

    public ScriptedLlm(ObjectMapper json) { this.json = json; }

    @Override public String name() { return "scripted"; }

    @Override public LlmReply chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        int lastUser = -1;
        for (int i = 0; i < messages.size(); i++) if ("user".equals(messages.get(i).role())) lastUser = i;
        if (lastUser < 0) return LlmReply.text("How can I help?", name());
        String text = messages.get(lastUser).content();
        List<ChatMessage> turn = messages.subList(lastUser + 1, messages.size());      // tool results since the customer last spoke
        return turn.isEmpty() ? firstMove(text) : nextMove(text, turn);
    }

    // ---- first reaction to a customer message --------------------------------------------------

    private LlmReply firstMove(String text) {
        String t = text.toLowerCase();
        String orderId = orderId(text);
        if (has(t, "cancel")) return orderId != null ? call("cancelOrder", Map.of("orderId", orderId)) : call("listMyOrders", Map.of());
        if (has(t, "refund", "money back", "reimburse")) {
            if (orderId == null) return call("listMyOrders", Map.of());
            Double amount = amount(text);
            if (amount != null) return call("requestRefund", Map.of("orderId", orderId, "amount", amount, "reason", shorten(text)));
            // No amount we can read. If the customer typed some other number, they probably meant an amount: ask, never assume "everything".
            if (hasOtherNumber(text, orderId)) return LlmReply.text("How much would you like refunded, in rupees? For example: refund ₹500 on " + orderId + ".", name());
            return call("getOrder", Map.of("orderId", orderId));
        }
        if (has(t, "where is", "status", "track", "my order", "my orders"))
            return orderId != null ? call("getOrder", Map.of("orderId", orderId)) : call("listMyOrders", Map.of());
        if (has(t, "policy", "how long", "window", "days", "return", "shipping", "damaged", "charged", "declined", "what happens", "can i", "how do"))
            return call("searchPolicy", Map.of("query", text));
        return LlmReply.text("I can cancel an order, refund a delivered order, check an order's status, or answer questions about our policies. What would you like to do?", name());
    }

    // ---- reaction to tool results ---------------------------------------------------------------

    private LlmReply nextMove(String text, List<ChatMessage> turn) {
        ChatMessage last = turn.get(turn.size() - 1);
        for (ChatMessage m : turn) if ("tool".equals(m.role())) last = m;      // the latest tool RESULT, not a system note that may follow it
        JsonNode r = parse(last.content());
        String result = r.path("result").asText(), message = r.path("message").asText("");
        String t = text.toLowerCase();
        boolean refundAlreadyTried = turn.stream().anyMatch(m -> "requestRefund".equals(m.toolName()));

        switch (String.valueOf(last.toolName())) {
            case "getOrder" -> {
                if (has(t, "refund", "money back", "reimburse") && !refundAlreadyTried && "ALLOW".equals(result)) {
                    JsonNode d = r.path("data");
                    return call("requestRefund", Map.of("orderId", d.path("id").asText(), "amount", d.path("total").asDouble(), "reason", shorten(text)));
                }
                if (!"ALLOW".equals(result)) return LlmReply.text(message, name());
                JsonNode d = r.path("data");
                return LlmReply.text("Order " + d.path("id").asText() + " is " + d.path("status").asText() + ", total ₹" + d.path("total").asText() + ".", name());
            }
            case "listMyOrders" -> {
                List<String> lines = new ArrayList<>();
                for (JsonNode o : r.path("data")) lines.add(o.path("id").asText() + " (" + o.path("status").asText() + ", ₹" + o.path("total").asText() + ")");
                if (lines.isEmpty()) return LlmReply.text("I can't see any orders on your account.", name());
                boolean wantsAction = has(t, "cancel", "refund", "money back", "reimburse");
                return LlmReply.text((wantsAction ? "Which order do you mean? Your orders: " : "Your orders: ") + String.join("; ", lines) + ".", name());
            }
            case "searchPolicy" -> {
                JsonNode first = r.path("data").isArray() && r.path("data").size() > 0 ? r.path("data").get(0) : null;
                if (first == null) return LlmReply.text("I couldn't find that in our policies. A human agent can help with that.", name());
                String body = first.path("body").asText();
                return LlmReply.text("From our " + first.path("heading").asText().toLowerCase() + ": " + (body.length() > 400 ? body.substring(0, 400) + "…" : body), name());
            }
            case "cancelOrder" -> {
                return LlmReply.text("ALLOW".equals(result) ? "Done: that order is cancelled and the full amount is being refunded." : message, name());
            }
            case "requestRefund" -> {
                return LlmReply.text("ALLOW".equals(result) ? "Done: the refund has been issued to your original payment method." : message, name());
            }
            default -> { return LlmReply.text(message.isBlank() ? "Done." : message, name()); }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private LlmReply call(String tool, Map<String, Object> args) { return LlmReply.call(name(), new ToolCall("call-" + tool, tool, args)); }
    private static boolean has(String text, String... words) { for (String w : words) if (text.contains(w)) return true; return false; }
    private static String orderId(String text) { Matcher m = ORDER_ID.matcher(text); return m.find() ? m.group().toLowerCase() : null; }
    private static boolean hasOtherNumber(String text, String orderId) {
        return Pattern.compile("\\d+").matcher(text.toLowerCase().replace(orderId, " ")).find();
    }
    private static String shorten(String s) { return s.length() > 200 ? s.substring(0, 200) : s; }
    private static Double amount(String text) {
        Matcher m = AMOUNT.matcher(text);
        if (!m.find()) return null;
        String g = m.group(1) != null ? m.group(1) : m.group(2);
        return Double.parseDouble(g.replace(",", ""));
    }
    private JsonNode parse(String s) { try { return json.readTree(s); } catch (Exception e) { return json.createObjectNode(); } }
}
