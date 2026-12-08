package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 识别上游明确按字段名拒收 {@code temperature} / {@code top_p} 的 400/422 响应，
 * 执行单次剥离重试并按 {@code (providerId, baseUrlHash, upstreamModel)} 做有界 TTL 记忆。
 * 严排 {@code unsupported_value} 与值越界错误，避免掩盖用户配置错误。
 */
final class SamplingParamCompat {
    private static final int MAX_ENTRIES = 256;
    private static final long DEFAULT_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final long DYNAMIC_MODEL_TTL_MS = 20L * 60L * 1000L;

    private static final int FLAG_TEMPERATURE = 1;
    private static final int FLAG_TOP_P = 2;

    private static final Pattern VALUE_REJECTION = Pattern.compile(
            "(?i)unsupported_value|must be between|out of range|valid range|must be (?:greater|less|in|at least|at most)|invalid value");
    private static final Pattern FIELD_UNSUPPORTED = Pattern.compile(
            "(?i)unsupported_parameter|unsupported parameter|unknown parameter|extra_forbidden|extra inputs are not permitted|is not supported (?:with|for|by) this model|not supported (?:with|for|by) (?:this )?model|does not support|cannot be (?:used|set|specified)|cannot both be specified");
    private static final Pattern ONLY_DEFAULT_VALUE = Pattern.compile(
            "(?i)only the default \\([^)]+\\) value is supported");
    private static final Pattern MENTIONS_TEMPERATURE = Pattern.compile("(?i)(?:^|[^a-z0-9_])temperature(?:$|[^a-z0-9_])");
    private static final Pattern MENTIONS_TOP_P = Pattern.compile("(?i)(?:^|[^a-z0-9_])top_p(?:$|[^a-z0-9_])");

    private static final class StripEntry {
        final int flags;
        final long expiresAtMs;
        StripEntry(int flags, long expiresAtMs) {
            this.flags = flags;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final LinkedHashMap<String, StripEntry> cache = new LinkedHashMap<String, StripEntry>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, StripEntry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    static String scopeKey(String providerId, String baseUrl, String upstreamModel) {
        String p = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        String m = upstreamModel == null ? "" : upstreamModel.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty() || m.isEmpty()) return "";
        String urlHash = shortHash(baseUrl == null ? "" : baseUrl.trim());
        return p + "|" + urlHash + "|" + m;
    }

    static boolean isDynamicModel(String upstreamModel) {
        if (upstreamModel == null) return false;
        String m = upstreamModel.trim().toLowerCase(Locale.ROOT);
        return "auto".equals(m) || m.endsWith("/auto") || m.endsWith("-auto") || m.contains("router");
    }

    /** 识别报错明确拒收的采样参数位掩码（temperature=1, top_p=2）；非字段不支持或属值越界时返回 0。 */
    static int rejectedFields(int status, String rawBody) {
        if (status != 400 && status != 422) return 0;
        if (rawBody == null || rawBody.isEmpty()) return 0;
        String text = ContextLimitRetry.extractErrorText(rawBody).replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return 0;
        String rawLower = rawBody.toLowerCase(Locale.ROOT);
        boolean onlyDefault = ONLY_DEFAULT_VALUE.matcher(text).find();
        if (!onlyDefault && (rawLower.contains("\"unsupported_value\"") || VALUE_REJECTION.matcher(text).find())) {
            return 0;
        }
        boolean unsupported = onlyDefault
                || rawLower.contains("\"unsupported_parameter\"")
                || FIELD_UNSUPPORTED.matcher(text).find();
        if (!unsupported) return 0;
        int flags = 0;
        if (MENTIONS_TEMPERATURE.matcher(text).find()) flags |= FLAG_TEMPERATURE;
        if (MENTIONS_TOP_P.matcher(text).find()) flags |= FLAG_TOP_P;
        return flags;
    }

    synchronized void clearAll() {
        cache.clear();
    }

    synchronized void clearProvider(String providerId) {
        if (providerId == null || providerId.trim().isEmpty()) return;
        String prefix = providerId.trim().toLowerCase(Locale.ROOT) + "|";
        Iterator<Map.Entry<String, StripEntry>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getKey().startsWith(prefix)) it.remove();
        }
    }

    synchronized int rememberedFlags(String key, long nowMs) {
        if (key == null || key.isEmpty()) return 0;
        StripEntry e = cache.get(key);
        if (e == null) return 0;
        if (e.expiresAtMs <= nowMs) {
            cache.remove(key);
            return 0;
        }
        return e.flags;
    }

    synchronized void remember(String key, int flags, boolean dynamicModel, long nowMs) {
        if (key == null || key.isEmpty() || flags == 0) return;
        StripEntry prev = cache.get(key);
        int merged = (prev != null && prev.expiresAtMs > nowMs) ? (prev.flags | flags) : flags;
        long ttl = dynamicModel ? DYNAMIC_MODEL_TTL_MS : DEFAULT_TTL_MS;
        cache.put(key, new StripEntry(merged, nowMs + ttl));
    }

    /** 发送前按记忆剥离已知不支持的采样字段；若未修改返回原对象。 */
    JSONObject applyRemembered(JSONObject body, String scopeKey) {
        return applyRemembered(body, scopeKey, System.currentTimeMillis());
    }

    JSONObject applyRemembered(JSONObject body, String scopeKey, long nowMs) {
        if (body == null || scopeKey == null || scopeKey.isEmpty()) return body;
        int flags = rememberedFlags(scopeKey, nowMs);
        if (flags == 0) return body;
        boolean removeTemp = (flags & FLAG_TEMPERATURE) != 0 && body.has("temperature");
        boolean removeTopP = (flags & FLAG_TOP_P) != 0 && body.has("top_p");
        if (!removeTemp && !removeTopP) return body;
        try {
            JSONObject copy = new JSONObject(body.toString());
            if (removeTemp) copy.remove("temperature");
            if (removeTopP) copy.remove("top_p");
            return copy;
        } catch (Exception ignored) {
            return body;
        }
    }

    private static final Pattern BOTH_CONFLICT_RE = Pattern.compile(
            "(?i)(?:cannot\\s+(?:both\\s+be\\s+specified|be\\s+used\\s+together|specify\\s+both)|mutually\\s+exclusive|only\\s+one\\s+of)");

    static final class StripPlan {
        final JSONObject body;
        final int learnedFlags;

        StripPlan(JSONObject body, int learnedFlags) {
            this.body = body;
            this.learnedFlags = learnedFlags;
        }
    }

    static StripPlan planStripOnRejection(JSONObject body, int status, String errBody) {
        if (body == null) return null;
        int flags = rejectedFields(status, errBody);
        if (flags == 0) return null;
        // 若两者同时被提及互斥（如 "cannot both be specified" / "cannot be used together" / "mutually exclusive"），仅剥离 top_p 保留 temperature
        boolean bothConflict = errBody != null
                && (flags & FLAG_TEMPERATURE) != 0 && (flags & FLAG_TOP_P) != 0
                && BOTH_CONFLICT_RE.matcher(errBody).find();
        if (bothConflict) flags = FLAG_TOP_P;
        boolean removeTemp = (flags & FLAG_TEMPERATURE) != 0 && body.has("temperature");
        boolean removeTopP = (flags & FLAG_TOP_P) != 0 && body.has("top_p");
        if (!removeTemp && !removeTopP) return null;
        try {
            JSONObject copy = new JSONObject(body.toString());
            int applied = 0;
            if (removeTemp) { copy.remove("temperature"); applied |= FLAG_TEMPERATURE; }
            if (removeTopP) { copy.remove("top_p"); applied |= FLAG_TOP_P; }
            return new StripPlan(copy, bothConflict ? 0 : applied);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 收到 400/422 拒收时检查是否可剥离采样参数并记忆；可重试时返回修改后副本，否则返回 null。 */
    JSONObject stripOnRejection(JSONObject body, int status, String errBody, String scopeKey, boolean dynamicModel) {
        return stripOnRejection(body, status, errBody, scopeKey, dynamicModel, System.currentTimeMillis());
    }

    JSONObject stripOnRejection(JSONObject body, int status, String errBody, String scopeKey, boolean dynamicModel, long nowMs) {
        StripPlan plan = planStripOnRejection(body, status, errBody);
        if (plan == null) return null;
        if (plan.learnedFlags != 0 && scopeKey != null && !scopeKey.isEmpty()) {
            remember(scopeKey, plan.learnedFlags, dynamicModel, nowMs);
        }
        return plan.body;
    }

    private static String shortHash(String s) {
        if (s == null || s.isEmpty()) return "0";
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.US, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
