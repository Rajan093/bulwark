package com.platform.agent.tools;

import com.platform.agent.llm.ToolSpec;
import com.platform.agent.rag.PolicyRetriever;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class SearchPolicyTool implements AgentTool {
    private final PolicyRetriever retriever;
    public SearchPolicyTool(PolicyRetriever retriever) { this.retriever = retriever; }

    @Override public ToolSpec spec() {
        return new ToolSpec("searchPolicy", """
            Search the store's policy documents (refunds, cancellations, shipping and order statuses, payment problems, support
            guidelines) and return the most relevant passages. Use it to answer any "what is the policy / how long / can I"
            question, and before explaining a refusal. Quote the policy; do not invent rules.""",
            ToolSpec.object(Map.of("query", ToolSpec.string("what to look up, in plain words")), "query"));
    }

    @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
        String q = Args.text(args, "query", 200, "");
        if (q.isBlank()) throw new Args.Invalid("query is required");
        var hits = retriever.search(q, 3);
        return ToolResult.ok(hits.size() + " passage(s) found", hits);
    }
}
