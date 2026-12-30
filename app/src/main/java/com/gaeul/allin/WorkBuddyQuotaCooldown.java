package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** An explicit WorkBuddy model-window refusal, kept for the life of the gateway. */
final class WorkBuddyQuotaCooldown {
    private static final String MODEL = "deepseek-v4.1-flash";
    private static final long MAX_WINDOW_MS = 24 * 60 * 60 * 1000L + 5 * 60 * 1000L;
    private static final int MAX_ENTRIES = 256;
    private final Map<String, Long> deadlines = new LinkedHashMap<>();

    static String window(String provider, String model) {
        if (!("workbuddy".equals(provider) || "workbuddy-ai".equals(provider))) return null;
        return MODEL.equals(model) || (MODEL + "-sg").equals(model) ? MODEL : null;
    }

    static long resetAt(int status, String errorBody, long now) {
        if (status != 429 || errorBody == null || errorBody.length() > 65536) return 0;
        try {
            JSONObject body = new JSONObject(errorBody);
            if (creditExhausted(body) || "11140".equals(code(body))) return 0;
        } catch (Exception invalidJson) { return 0; }
        long reset = CooldownFeedback.upstreamResetAt(errorBody, now);
        return reset > 0 && reset - now <= MAX_WINDOW_MS ? reset : 0;
    }

    static boolean creditExhausted(String errorBody) {
        try { return creditExhausted(new JSONObject(errorBody)); }
        catch (Exception invalidJson) {
            return errorBody != null && errorBody.length() <= 65536
                    && (errorBody.contains("14018") || errorBody.contains("额度已用尽"));
        }
    }

    private static boolean creditExhausted(JSONObject body) {
        String code = code(body);
        return "14018".equals(code) || "credits_exhausted".equals(code);
    }

    private static String code(JSONObject body) {
        return WorkBuddyFailure.errorCode(body);
    }

    synchronized long active(String key, long now) {
        Long reset = deadlines.get(key);
        if (reset == null) return 0;
        if (reset > now) return reset;
        deadlines.remove(key);
        return 0;
    }

    synchronized void observe(String key, long reset, long now) {
        if (reset <= now) return;
        deadlines.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (deadlines.size() == MAX_ENTRIES && !deadlines.containsKey(key)) {
            deadlines.remove(deadlines.keySet().iterator().next());
        }
        deadlines.merge(key, reset, Math::max);
    }
}
