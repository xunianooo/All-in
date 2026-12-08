package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Scoped in-memory round trips for signed WorkBuddy Chat tool replies.
 * Uses a heap-proportional char budget (8–32 MiB heap = 4M–16M UTF-16 chars) with LRU eviction,
 * 2-hour sliding TTL, and Android {@code onTrimMemory} pressure eviction.
 */
final class WorkBuddyChatSignatures {
    static final int MAX_TURNS = 512;
    static final int MAX_TURN_CHARS = 2 * 1024 * 1024;
    static final int MAX_IDS = 256;
    static final long TTL_NANOS = TimeUnit.HOURS.toNanos(2);
    // UTF-16 consumes 2 bytes/char on ART, so maxMemory/32 chars targets 1/16 of heap (8–32 MiB = 4M–16M chars).
    static final long MAX_TOTAL_CHARS = Math.max(4L * 1024 * 1024,
            Math.min(16L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 32L));

    private final long maxTotalChars;
    private final LinkedHashMap<String, Turn> turns = new LinkedHashMap<>(64, 0.75f, true);
    private long totalChars;

    WorkBuddyChatSignatures() {
        this(MAX_TOTAL_CHARS);
    }

    WorkBuddyChatSignatures(long maxTotalChars) {
        this.maxTotalChars = Math.max(256L * 1024L, maxTotalChars);
    }

    private static final class Turn {
        final String fields, reasoning;
        final int chars;
        long touched = System.nanoTime();
        Turn(String fields, String reasoning) {
            this.fields = fields;
            this.reasoning = reasoning;
            this.chars = fields.length() + reasoning.length();
        }
    }

    private static void collect(Set<String> ids, JSONArray calls) {
        for (int i = 0; calls != null && i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            String id = call == null ? "" : call.optString("id", "");
            if (id.isEmpty()) continue;
            if (id.length() > 256 || (ids.size() >= MAX_IDS && !ids.contains(id))) throw new IllegalArgumentException();
            ids.add(id);
        }
    }

    private static String key(String scope, Set<String> ids) { return scope + new JSONArray(ids).toString(); }

    private void pruneExpiredLocked(long now) {
        Iterator<Map.Entry<String, Turn>> it = turns.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Turn> entry = it.next();
            if (now - entry.getValue().touched > TTL_NANOS) {
                totalChars = Math.max(0L, totalChars - entry.getValue().chars);
                it.remove();
            }
        }
    }

    private void evictToBudgetLocked(long targetChars) {
        Iterator<Map.Entry<String, Turn>> it = turns.entrySet().iterator();
        while (it.hasNext() && (turns.size() > MAX_TURNS || totalChars > targetChars)) {
            Map.Entry<String, Turn> oldest = it.next();
            totalChars = Math.max(0L, totalChars - oldest.getValue().chars);
            it.remove();
        }
    }

    synchronized void trimMemory(int level) {
        pruneExpiredLocked(System.nanoTime());
        if (level >= 15) {
            // TRIM_MEMORY_RUNNING_CRITICAL (15), BACKGROUND (40), MODERATE (60), COMPLETE (80)
            if (level >= 80) {
                turns.clear();
                totalChars = 0L;
            } else {
                evictToBudgetLocked(maxTotalChars / 4L);
            }
        } else if (level >= 10) {
            // TRIM_MEMORY_RUNNING_LOW (10)
            evictToBudgetLocked(maxTotalChars / 2L);
        }
    }

    synchronized int size() { return turns.size(); }
    synchronized long totalChars() { return totalChars; }

    static String canonicalJson(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        if (v instanceof JSONObject) {
            JSONObject obj = (JSONObject) v;
            TreeSet<String> keys = new TreeSet<String>();
            for (Iterator<String> it = obj.keys(); it.hasNext(); ) keys.add(it.next());
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                sb.append(JSONObject.quote(k)).append(':').append(canonicalJson(obj.opt(k)));
            }
            return sb.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray arr = (JSONArray) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalJson(arr.opt(i)));
            }
            return sb.append(']').toString();
        }
        if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? "true" : "false";
        if (v instanceof Number) {
            try {
                BigDecimal bd = new BigDecimal(v.toString()).stripTrailingZeros();
                if (bd.compareTo(BigDecimal.ZERO) == 0) return "0";
                return bd.toPlainString();
            } catch (NumberFormatException ignored) {
                return JSONObject.quote(v.toString());
            }
        }
        return JSONObject.quote(String.valueOf(v));
    }

    synchronized Map<String, String> restore(String scope, JSONObject body) {
        if (body == null) return Collections.<String, String>emptyMap();
        JSONArray messages = body.optJSONArray("messages");
        long now = System.nanoTime();
        Map<String, String> restoredFields = null;
        for (int i = 0; messages != null && i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || !"assistant".equals(message.optString("role")) || message.has("extra_fields")) continue;
            Set<String> calls = new TreeSet<>();
            try { collect(calls, message.optJSONArray("tool_calls")); } catch (IllegalArgumentException invalid) { continue; }
            if (calls.isEmpty()) continue;
            String key = key(scope, calls);
            Turn turn = turns.get(key);
            if (turn == null) continue;
            if (now - turn.touched > TTL_NANOS) {
                turns.remove(key);
                totalChars = Math.max(0L, totalChars - turn.chars);
                continue;
            }
            String reasoning = message.optString("reasoning", "");
            if (!reasoning.isEmpty() && !reasoning.equals(turn.reasoning)) continue;
            turn.touched = now; // sliding TTL on active conversation hit
            JSONObject injected = new JSONObject(turn.fields);
            message.put("extra_fields", injected);
            if (reasoning.isEmpty() && !turn.reasoning.isEmpty()) message.put("reasoning", turn.reasoning);
            if (restoredFields == null) restoredFields = new LinkedHashMap<>();
            restoredFields.put(key, canonicalJson(injected));
        }
        return restoredFields == null ? Collections.<String, String>emptyMap() : Collections.unmodifiableMap(restoredFields);
    }

    /** Evicts specific cache keys whose injected extra_fields were rejected by upstream 400/11159. */
    synchronized int evict(Set<String> keys) {
        if (keys == null || keys.isEmpty()) return 0;
        int removed = 0;
        for (String k : keys) {
            Turn old = turns.remove(k);
            if (old != null) {
                totalChars = Math.max(0L, totalChars - old.chars);
                removed++;
            }
        }
        return removed;
    }

    /**
     * Returns a copy of {@code source} with {@code extra_fields} removed ONLY on assistant tool-call
     * messages that match {@code restoredKeys} injected by this gateway. Client-supplied signatures
     * are never touched. Returns {@code null} if nothing was removed.
     */
    static JSONObject stripInjectedExtraFields(String scope, JSONObject source, Map<String, String> restoredFields) {
        if (scope == null || scope.isEmpty() || source == null || restoredFields == null || restoredFields.isEmpty()) return null;
        JSONObject copy;
        try { copy = new JSONObject(source.toString()); } catch (Exception invalid) { return null; }
        JSONArray messages = copy.optJSONArray("messages");
        if (messages == null) return null;
        int stripped = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || !"assistant".equals(message.optString("role")) || !message.has("extra_fields")) continue;
            Set<String> calls = new TreeSet<>();
            try { collect(calls, message.optJSONArray("tool_calls")); } catch (IllegalArgumentException invalid) { continue; }
            if (calls.isEmpty()) continue;
            String expected = restoredFields.get(key(scope, calls));
            if (expected != null && expected.equals(canonicalJson(message.opt("extra_fields")))) {
                message.remove("extra_fields");
                stripped++;
            }
        }
        return stripped > 0 ? copy : null;
    }

    private synchronized void remember(String scope, Set<String> ids, JSONObject fields, String reasoning) {
        long now = System.nanoTime();
        pruneExpiredLocked(now);
        String fieldsJson = fields.toString();
        String safeReasoning = reasoning == null ? "" : reasoning;
        long turnChars = (long) fieldsJson.length() + safeReasoning.length();
        if (turnChars > maxTotalChars) return;
        String k = key(scope, ids);
        Turn prev = turns.remove(k);
        if (prev != null) totalChars = Math.max(0L, totalChars - prev.chars);
        Turn next = new Turn(fieldsJson, safeReasoning);
        turns.put(k, next);
        totalChars += next.chars;
        evictToBudgetLocked(maxTotalChars);
    }

    final class Tap {
        private final String scope;
        private final RequestContext request;
        private final Set<String> calls = new TreeSet<>();
        private final StringBuilder reasoning = new StringBuilder();
        private final JSONObject fields = new JSONObject();
        private boolean complete, ended;

        Tap(String scope, RequestContext request) { this.scope = scope; this.request = request; }

        private void merge(JSONObject incoming) {
            for (Iterator<String> it = incoming.keys(); it.hasNext(); ) {
                String key = it.next();
                JSONObject next = incoming.optJSONObject(key), prior = fields.optJSONObject(key);
                if (next == null || prior == null) { fields.put(key, incoming.opt(key)); continue; }
                for (Iterator<String> sub = next.keys(); sub.hasNext(); ) {
                    String child = sub.next();
                    prior.put(child, next.opt(child));
                }
            }
        }

        void event(String data) {
            if (ended || request.isCancelled()) return;
            if ("[DONE]".equals(data)) {
                ended = true;
                JSONObject detail = fields.optJSONObject("reasoning_detail");
                if (complete && !calls.isEmpty() && detail != null && detail.opt("content_signature") instanceof String
                        && !detail.optString("content_signature").isEmpty()
                        && (!detail.has("text") || detail.opt("text") instanceof String)
                        && (!fields.has("_meta") || fields.optJSONObject("_meta") != null)) {
                    remember(scope, calls, fields, reasoning.length() > 0 ? reasoning.toString() : detail.optString("text", ""));
                }
                return;
            }
            if (data.length() > MAX_TURN_CHARS * 4) { ended = true; return; }
            try {
                JSONObject frame = new JSONObject(data);
                if (!frame.isNull("error")) { ended = true; return; }
                JSONArray choices = frame.optJSONArray("choices");
                for (int i = 0; choices != null && i < choices.length(); i++) {
                    JSONObject choice = choices.optJSONObject(i);
                    if (choice == null || choice.optInt("index", 0) != 0) continue;
                    if (!choice.isNull("finish_reason")) complete = "tool_calls".equals(choice.optString("finish_reason"));
                    JSONObject value = choice.optJSONObject("delta");
                    if (value == null) value = choice.optJSONObject("message");
                    if (value == null) continue;
                    collect(calls, value.optJSONArray("tool_calls"));
                    String text = value.optString("reasoning_content", value.optString("reasoning", ""));
                    if (text.length() > MAX_TURN_CHARS - reasoning.length()) { ended = true; return; }
                    reasoning.append(text);
                    JSONObject extra = value.optJSONObject("extra_fields");
                    if (extra != null) {
                        merge(extra);
                        if (fields.toString().length() > MAX_TURN_CHARS) { ended = true; return; }
                    }
                }
            } catch (RuntimeException invalid) { ended = true; }
        }
    }
}
