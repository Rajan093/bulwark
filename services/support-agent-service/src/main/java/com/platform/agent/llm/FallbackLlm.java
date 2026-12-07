package com.platform.agent.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

/** primary -> secondary -> ... The first provider that answers wins; the reply says which one it was. */
public class FallbackLlm implements LlmClient {
    private static final Logger log = LoggerFactory.getLogger(FallbackLlm.class);
    private final List<LlmClient> chain;

    public FallbackLlm(List<LlmClient> chain) {
        if (chain.isEmpty()) throw new IllegalArgumentException("llm chain is empty");
        this.chain = chain;
    }

    @Override public String name() { return chain.stream().map(LlmClient::name).collect(Collectors.joining(" -> ")); }

    @Override public LlmReply chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        RuntimeException last = null;
        for (LlmClient c : chain) {
            try { return c.chat(messages, tools); }
            catch (RuntimeException e) { last = e; log.warn("llm provider {} failed ({}), trying next", c.name(), e.getMessage()); }
        }
        throw new Unavailable("no language model is available: " + (last == null ? "" : last.getMessage()), last);
    }
}
