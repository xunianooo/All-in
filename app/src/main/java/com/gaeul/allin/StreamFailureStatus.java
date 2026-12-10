package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;

/** Structured terminal SSE errors are evidence for accounting, independent of the HTTP status line. */
final class StreamFailureStatus {
    private StreamFailureStatus() {}

    static JSONObject detail(JSONObject event) {
        JSONObject error = event.optJSONObject("error");
        if (error != null) return error;
        JSONObject response = event.optJSONObject("response");
        if (response != null && "response.failed".equals(event.optString("type"))) {
            return response.optJSONObject("error");
        }
        return "error".equals(event.optString("type")) ? event : null;
    }

    static boolean rateLimited(JSONObject error) {
        if (error == null) return false;
        Object status = error.opt("status");
        if (status instanceof Number) return ((Number)status).doubleValue() == 429;
        if (status != null && status != JSONObject.NULL) return false;
        String code = error.optString("code");
        String type = error.optString("type");
        return "rate_limit_exceeded".equals(code) || "rate_limit".equals(code)
                || "rate_limit_error".equals(code) || "quota_exhausted".equals(code)
                || "user_model_rate_limited".equals(code) || "rate_limit_error".equals(type);
    }
}
