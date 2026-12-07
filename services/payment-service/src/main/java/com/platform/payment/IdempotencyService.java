package com.platform.payment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Same Idempotency-Key => same answer, work done at most once.
 *   1. claim the key with INSERT ... ON CONFLICT DO NOTHING (the database picks exactly one winner)
 *   2. winner does the work and stores the final response under the key
 *   3. losers: replay the stored response, or get 409 if the winner is still running
 *   4. same key with a different payload => 422 (client bug, never silently treated as a replay)
 * Transient failures are NOT stored, so the client can retry the same key and try again.
 */
@Service
public class IdempotencyService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final long inProgressTimeoutSeconds;

    public IdempotencyService(JdbcTemplate jdbc, ObjectMapper mapper,
                              @Value("${payment.in-progress-timeout-seconds}") long inProgressTimeoutSeconds) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.inProgressTimeoutSeconds = inProgressTimeoutSeconds;
    }

    public ApiResult execute(String key, String endpoint, String requestHash, Supplier<ApiResult> work) {
        int claimed = jdbc.update(
            "INSERT INTO idempotency(key, endpoint, request_hash, state) VALUES (?, ?, ?, 'IN_PROGRESS') ON CONFLICT DO NOTHING",
            key, endpoint, requestHash);

        if (claimed == 0) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT endpoint, request_hash, state, http_status, response_body FROM idempotency WHERE key = ?", key);
            if (rows.isEmpty()) return execute(key, endpoint, requestHash, work);   // winner failed and cleaned up: try to claim again
            Map<String, Object> row = rows.get(0);
            if (!endpoint.equals(row.get("endpoint")) || !requestHash.equals(row.get("request_hash")))
                return ApiResult.rejected(422, "IDEMPOTENCY_KEY_REUSED", "this key was already used with a different request");
            if ("DONE".equals(row.get("state")))
                return new ApiResult((Integer) row.get("http_status"), parse((String) row.get("response_body")), true);
            // IN_PROGRESS: the original request is still running... unless its worker died.
            int reclaimed = jdbc.update(
                "UPDATE idempotency SET created_at = now() WHERE key = ? AND state = 'IN_PROGRESS' " +
                "AND created_at < now() - make_interval(secs => ?)", key, inProgressTimeoutSeconds);
            if (reclaimed == 0) return ApiResult.rejected(409, "REQUEST_IN_PROGRESS", "the original request is still being processed");
        }

        ApiResult result;
        try {
            result = work.get();
        } catch (RuntimeException e) {
            jdbc.update("DELETE FROM idempotency WHERE key = ?", key);
            throw e;
        }
        if (result.final_()) {
            jdbc.update("UPDATE idempotency SET state = 'DONE', http_status = ?, response_body = ? WHERE key = ?",
                        result.status(), write(result.body()), key);
        } else {
            jdbc.update("DELETE FROM idempotency WHERE key = ?", key);   // let the client retry with the same key
        }
        return result;
    }

    private String write(Map<String, Object> body) {
        try { return mapper.writeValueAsString(body); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private Map<String, Object> parse(String json) {
        try { return mapper.readValue(json, new TypeReference<>() {}); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
