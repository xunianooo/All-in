package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONTokener;
import java.util.LinkedHashMap;
import java.util.Map;

/** Short, per-gateway holds for a definite refusal by a Codex account and model. */
final class CodexOverloadCooldown {
    private static final int MAX_HOLDS = 256;
    private static final long DEFAULT_MS = 30000L;
    private static final long MAX_MS = 600000L;
    private final Map<String, Hold> holds = new LinkedHashMap<>();

    static final class Hold {
        final int status;
        final long until;
        Hold(int status, long until) { this.status = status; this.until = until; }
    }

    static int overloadStatus(int status, String body) {
        if (status != 529 && status != 503) return 0;
        if (status == 529) return 529;
        try {
            JSONTokener parser = new JSONTokener(body);
            Object value = parser.nextValue();
            if (!(value instanceof JSONObject) || parser.nextClean() != 0) return 0;
            return overloaded(((JSONObject)value).optJSONObject("error")) ? status : 0;
        } catch (Exception ignored) { return 0; }
    }

    static int streamOverloadStatus(JSONObject error) {
        if (!overloaded(error)) return 0;
        Object status = error.opt("status");
        if (status == null || status == JSONObject.NULL) return 529;
        if (status instanceof Number) {
            double value = ((Number)status).doubleValue();
            if (value == 503 || value == 529) return (int)value;
        }
        return 0;
    }

    private static boolean overloaded(JSONObject error) {
        if (error == null) return false;
        String code = error.optString("code"), type = error.optString("type");
        return "server_is_overloaded".equals(code) || "overloaded_error".equals(code)
                || (code.isEmpty() && "overloaded_error".equals(type));
    }

    synchronized Hold current(String key, long now) {
        if (key == null) return null;
        Hold hold = holds.get(key);
        if (hold != null && hold.until <= now) {
            holds.remove(key);
            return null;
        }
        return hold;
    }

    synchronized void observe(String key, int status, String hint, long now) {
        if (key == null || (status != 529 && status != 503)) return;
        String retry = ProviderRetryPolicy.safeRetryAfter(hint, now);
        long millis = retry == null ? DEFAULT_MS : Math.max(1L, Long.parseLong(retry)) * 1000L;
        long until = now + Math.min(millis, MAX_MS);
        Hold current = holds.get(key);
        if (current != null && current.until >= until) return;
        if (holds.size() >= MAX_HOLDS && current == null) {
            holds.entrySet().removeIf(entry -> entry.getValue().until <= now);
            if (holds.size() >= MAX_HOLDS) holds.remove(holds.keySet().iterator().next());
        }
        holds.put(key, new Hold(status, until));
    }
}
