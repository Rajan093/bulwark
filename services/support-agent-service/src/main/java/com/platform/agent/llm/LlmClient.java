package com.platform.agent.llm;

import java.util.List;

/** The one seam between the agent and any language model. Swap providers without touching the agent. */
public interface LlmClient {
    String name();
    LlmReply chat(List<ChatMessage> messages, List<ToolSpec> tools);

    /** The provider could not answer (down, timed out, garbage). The next provider in the chain is tried. */
    class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
        public Unavailable(String message, Throwable cause) { super(message, cause); }
    }
}
