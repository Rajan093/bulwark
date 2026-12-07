package com.platform.payment;

import java.util.Map;

/** What an endpoint answers. {@code final_} results are stored under the idempotency key and replayed verbatim. */
public record ApiResult(int status, Map<String, Object> body, boolean final_) {
    public static ApiResult ok(Map<String, Object> body)      { return new ApiResult(200, body, true); }
    public static ApiResult declined(String msg)              { return new ApiResult(402, Map.of("error", "CARD_DECLINED", "message", msg), true); }
    public static ApiResult transientFailure(int status, String error) { return new ApiResult(status, Map.of("error", error), false); }
    public static ApiResult rejected(int status, String error, String msg) { return new ApiResult(status, Map.of("error", error, "message", msg), false); }
}
