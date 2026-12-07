package com.platform.agent.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Retrieval over the policy documents using Postgres full-text search (stemming, ranking), so it needs no embedding model
 * and costs nothing. A pgvector retriever can sit behind the same method once an embedding model is chosen.
 */
@Component
public class PolicyRetriever {
    private static final Set<String> STOP = Set.of("the", "and", "for", "can", "how", "what", "when", "was", "are", "does", "did",
        "you", "your", "with", "from", "that", "this", "have", "has", "not", "but", "any", "get", "give", "please", "want", "need", "would", "could", "about");
    private final JdbcTemplate jdbc;
    public PolicyRetriever(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<Map<String, Object>> search(String query, int limit) {
        // OR the words together: a customer's sentence rarely matches a policy paragraph word for word
        String terms = Arrays.stream(query.toLowerCase().split("[^a-z0-9]+"))
            .filter(w -> w.length() > 2 && !STOP.contains(w)).distinct().limit(12).collect(Collectors.joining(" | "));
        if (terms.isEmpty()) return List.of();
        return jdbc.queryForList("""
            SELECT source, heading, body, ts_rank(tsv, q) AS score
            FROM policy_chunk, to_tsquery('english', ?) q
            WHERE tsv @@ q ORDER BY score DESC, id LIMIT ?""", terms, limit);
    }
}
