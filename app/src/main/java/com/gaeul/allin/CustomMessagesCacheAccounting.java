package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 针对自定义中转站（custom-api）的 Anthropic {@code /v1/messages} 账本结算防重计辅助器。
 *
 * 部分中转站像 OpenAI 一样把 {@code cache_read_input_tokens} 计入了 {@code input_tokens}，
 * 按 Anthropic 规范累加会导致账本输入与缓存命中率严重失真。
 * 移动端红线：
 * 1) 仅作用于 custom-api 的账本结算，绝不改动客户端响应与 {@link CacheUsage}；
 * 2) CJK 按 1.5 token/字 估算，含图片/文档跳过，阈值收紧为 cacheRead >= 0.85*input 且 est <= 1.1*input，
 *    避免中文半缓存长文被误杀；
 * 3) 一旦观测到标准分离响应（input < cacheRead），按有界 LRU 记住该 (provider, model) 不再扣除。
 */
final class CustomMessagesCacheAccounting {
    private static final int MAX_APART_ENTRIES = 256;
    private static final int MAX_SCAN_CHARS = 4 * 1024 * 1024;

    private final LinkedHashMap<String, Boolean> cacheApart = new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_APART_ENTRIES;
        }
    };

    static String key(String providerId, String upstreamModel) {
        return key(providerId, "", upstreamModel);
    }

    static String key(String providerId, String baseUrl, String upstreamModel) {
        if (providerId == null || upstreamModel == null) return "";
        String p = providerId.trim().toLowerCase(Locale.ROOT);
        String m = upstreamModel.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty() || m.isEmpty()) return "";
        String url = baseUrl == null ? "" : baseUrl.trim().toLowerCase(Locale.ROOT);
        if (url.isEmpty()) return p + "|" + m;
        return p + "|" + shortHash(url) + "|" + m;
    }

    private static String shortHash(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < d.length; i++) sb.append(String.format(Locale.US, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception ignored) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 估算 Messages 请求体的 prompt token 数；含图片/文档或无法可靠估算时返回 -1（跳过启发式）。 */
    static long estimateMessagesPromptTokens(JSONObject body) {
        if (body == null) return -1;
        long[] stats = new long[3]; // [0]=cjkChars, [1]=otherChars, [2]=aborted(1 if media/too-large)
        scanValue(body.opt("system"), stats, 0);
        if (stats[2] != 0) return -1;
        scanValue(body.opt("messages"), stats, 0);
        if (stats[2] != 0) return -1;
        scanValue(body.opt("tools"), stats, 0);
        if (stats[2] != 0) return -1;
        long totalChars = stats[0] + stats[1];
        if (totalChars <= 0) return -1;
        return Math.max(1L, (long) Math.ceil(stats[0] * 1.5d + stats[1] * 0.25d));
    }

    private static void scanValue(Object value, long[] stats, int depth) {
        if (value == null || value == JSONObject.NULL || stats[2] != 0 || depth > 24) return;
        if (value instanceof String) {
            scanString((String) value, stats);
        } else if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length() && stats[2] == 0; i++) {
                scanValue(arr.opt(i), stats, depth + 1);
            }
        } else if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            String type = obj.optString("type", "");
            if ("image".equals(type) || "image_url".equals(type) || "document".equals(type)
                    || "input_image".equals(type) || "input_audio".equals(type)) {
                stats[2] = 1;
                return;
            }
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext() && stats[2] == 0) {
                String k = it.next();
                if ("data".equals(k) && obj.optString("media_type", "").length() > 0) {
                    stats[2] = 1;
                    return;
                }
                scanValue(obj.opt(k), stats, depth + 1);
            }
        }
    }

    private static void scanString(String s, long[] stats) {
        int n = s.length();
        if (stats[0] + stats[1] + n > MAX_SCAN_CHARS) {
            stats[2] = 1;
            return;
        }
        long cjk = 0, other = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                    || (c >= 0x3040 && c <= 0x30FF) || (c >= 0xAC00 && c <= 0xD7AF)
                    || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            } else {
                other++;
            }
        }
        stats[0] += cjk;
        stats[1] += other;
    }

    synchronized boolean isKnownApart(String scopeKey) {
        return scopeKey != null && !scopeKey.isEmpty() && Boolean.TRUE.equals(cacheApart.get(scopeKey));
    }

    synchronized void markApart(String scopeKey) {
        if (scopeKey != null && !scopeKey.isEmpty()) cacheApart.put(scopeKey, Boolean.TRUE);
    }

    synchronized void clearAll() {
        cacheApart.clear();
    }

    /**
     * 判断 custom-api 的 Messages 响应是否把 {@code cache_read_input_tokens} 算进了 {@code input_tokens}。
     * 返回应计入账本的「非缓存输入」值；若无需修正，返回原 {@code reportedInput}。
     */
    long adjustUncachedInputForLedger(String scopeKey, long reportedInput, long cacheRead, long estimatedPromptTokens) {
        return adjustUncachedInputForLedger(scopeKey, reportedInput, cacheRead, 0L, estimatedPromptTokens);
    }

    long adjustUncachedInputForLedger(String scopeKey, long reportedInput, long cacheRead, long cacheWrite, long estimatedPromptTokens) {
        if (reportedInput <= 0 || cacheRead <= 0) return reportedInput;
        if (reportedInput < cacheRead) {
            markApart(scopeKey);
            return reportedInput;
        }
        if (isKnownApart(scopeKey)) return reportedInput;
        if (estimatedPromptTokens <= 0) return reportedInput;
        long totalCached = cacheRead + Math.max(0L, cacheWrite);
        if ((double) cacheRead >= 0.85d * (double) reportedInput
                && (double) estimatedPromptTokens <= 1.10d * (double) reportedInput) {
            if (cacheWrite > 0 && reportedInput >= totalCached) {
                return Math.max(0L, reportedInput - totalCached);
            }
            return Math.max(0L, reportedInput - cacheRead);
        }
        return reportedInput;
    }
}
