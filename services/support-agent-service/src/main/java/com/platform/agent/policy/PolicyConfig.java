package com.platform.agent.policy;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Every number the agent enforces or quotes, read from {@code policies/policy-config.yaml}: one source of truth. */
public record PolicyConfig(int refundWindowDays, BigDecimal approvalLimit, int maxSteps, int maxToolCalls, Map<String, Object> raw) {

    public static PolicyConfig of(int windowDays, String approvalLimit, int maxSteps, int maxToolCalls) {
        return new PolicyConfig(windowDays, new BigDecimal(approvalLimit), maxSteps, maxToolCalls,
            Map.of("refund", Map.of("window_days", windowDays, "approval_limit_inr", new BigDecimal(approvalLimit))));
    }

    @SuppressWarnings("unchecked")
    public static PolicyConfig load(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            Map<String, Object> m = new Yaml().load(in);
            Map<String, Object> refund = (Map<String, Object>) m.get("refund");
            Map<String, Object> agent = (Map<String, Object>) m.get("agent");
            return new PolicyConfig(
                ((Number) refund.get("window_days")).intValue(),
                new BigDecimal(refund.get("approval_limit_inr").toString()),
                ((Number) agent.get("max_steps_per_message")).intValue(),
                ((Number) agent.get("max_tool_calls_per_conversation")).intValue(),
                m);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("cannot load policy config " + file + ": " + e.getMessage(), e);
        }
    }

    /** "refund.window_days" -> "30". Used to fill {{placeholders}} in the policy documents. */
    @SuppressWarnings("unchecked")
    public String lookup(String dottedPath) {
        Object cur = raw;
        for (String part : dottedPath.split("\\.")) {
            if (!(cur instanceof Map<?, ?> map) || !map.containsKey(part))
                throw new IllegalArgumentException("policy document refers to unknown setting: " + dottedPath);
            cur = ((Map<String, Object>) map).get(part);
        }
        return cur instanceof BigDecimal b ? b.stripTrailingZeros().toPlainString() : String.valueOf(cur);
    }
}
