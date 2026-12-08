package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析上游返回的「上下文窗口 + 输出上限超限」拒绝信息，计算窗口剩余可用输出 token 数
 * （对齐 magpie {@code maxoutput.go#replyLeft}），在满足安全阈值时单次下调输出上限并重放。
 */
final class ContextLimitRetry {
    /** 剩余可用输出空间低于该值时不再重试，直接把原始溢出错误还给客户端触发压缩。 */
    static final int MIN_REPLY_LEFT = 8192;

    private static final Pattern WINDOW_AND_PROMPT = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested \\d+ tokens\\s*\\(\\s*(\\d+)\\s+in\\s+the\\s+messages");
    private static final Pattern WINDOW_AND_MIN_INPUT = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested \\d+ output tokens and your prompt contains at least (\\d+) input tokens");
    private static final Pattern OPENROUTER_WINDOW = Pattern.compile(
            "(?i)maximum context length is (\\d+) tokens\\.\\s*(?:however,\\s*)?you requested (?:about\\s+)?\\d+ tokens\\s*\\(([^()]+?),\\s*\\d+\\s+in\\s+the\\s+output\\s*\\)");
    private static final Pattern OPENROUTER_PART = Pattern.compile(
            "(?i)(\\d+)\\s+of\\s+[a-z0-9_-]+\\s+input");
    private static final Pattern ANTHROPIC_INPUT_PLUS_MAX = Pattern.compile(
            "(?i)input length and [`'\"]?max_tokens[`'\"]? exceed context limit:\\s*(\\d+)\\s*\\+\\s*\\d+\\s*>\\s*(\\d+)");

    /** 强语境纯输出上限超限正则（仅抓明确上界，绝不抓任意裸数字或下界）。 */
    private static final Pattern OUTPUT_PARAM_MENTION = Pattern.compile(
            "(?i)(?:max_tokens|max_completion_tokens|max_output_tokens|output\\s+tokens|最大输出)");
    private static final Pattern LOWER_BOUND_EXCLUSION = Pattern.compile(
            "(?i)(?:must\\s+be\\s+(?:greater\\s+than|at\\s+least|>=)|thinking\\.budget_tokens|minimum\\s+(?:is|of|:)?\\s*\\d+)");
    private static final Pattern OTHER_PARAM_MENTION = Pattern.compile(
            "(?i)\\b(?:temperature|top_p|top_k|frequency_penalty|presence_penalty|messages|stop|n|prompt(?:_tokens|\\s+tokens)?|input(?:_tokens|\\s+tokens)|timeout|seed|batch_size)\\b");
    private static final Pattern[] STATED_OUTPUT_CAP_PATTERNS = new Pattern[]{
            Pattern.compile("(?i)(?:less\\s+than\\s+or\\s+equal\\s+to|at\\s+most|<=)\\s*(\\d{3,7})\\b"),
            Pattern.compile("(?i)(?:valid\\s+range|range)\\s+(?:of\\s+[`'\"]?(?:max_tokens|max_completion_tokens|max_output_tokens)[`'\"]?\\s+)?(?:is\\s*)?[\\[(]\\s*\\d+\\s*,\\s*(\\d{3,7})\\s*[\\])]"),
            Pattern.compile("(?i)maximum(?:\\s+allowed)?(?:\\s+output)?(?:\\s+tokens)?(?:\\s+limit)?\\s*(?:is|of|:)?\\s*(\\d{3,7})\\b"),
            Pattern.compile("(?i)exceeds?(?:\\s+the)?(?:\\s+model(?:'s)?)?\\s+max(?:imum)?(?:\\s+output)?(?:\\s+tokens|\\s+limit)?\\s*(?:of|:)?\\s*(\\d{3,7})\\b"),
            Pattern.compile("(?i)>\\s*(\\d{3,7})\\s*,\\s*which\\s+is\\s+the\\s+maximum"),
            Pattern.compile("(?:不能超过|不得超过|不超过|最大(?:输出)?(?:值)?(?:为|是|:|：)?)\\s*(\\d{3,7})\\b")
    };

    private static final int MIN_STATED_OUTPUT_CAP = 256;
    private static final int MAX_CAP_CACHE_ENTRIES = 256;
    private static final long CAP_CACHE_TTL_MS = 4L * 60L * 60L * 1000L;

    static final class OutputCapMemory {
        private static final class CapEntry {
            final int cap;
            final long expiresAtMs;
            CapEntry(int cap, long expiresAtMs) {
                this.cap = cap;
                this.expiresAtMs = expiresAtMs;
            }
        }
        private final java.util.LinkedHashMap<String, CapEntry> entries = new java.util.LinkedHashMap<String, CapEntry>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<String, CapEntry> eldest) {
                return size() > MAX_CAP_CACHE_ENTRIES;
            }
        };
        synchronized int get(String scopeKey, long nowMs) {
            if (scopeKey == null || scopeKey.isEmpty()) return 0;
            CapEntry e = entries.get(scopeKey);
            if (e == null) return 0;
            if (e.expiresAtMs <= nowMs) {
                entries.remove(scopeKey);
                return 0;
            }
            return e.cap;
        }
        synchronized void learn(String scopeKey, int cap, long nowMs) {
            if (scopeKey == null || scopeKey.isEmpty() || cap < MIN_STATED_OUTPUT_CAP) return;
            CapEntry prev = entries.get(scopeKey);
            int nextCap = (prev != null && prev.expiresAtMs > nowMs) ? Math.min(prev.cap, cap) : cap;
            entries.put(scopeKey, new CapEntry(nextCap, nowMs + CAP_CACHE_TTL_MS));
        }
        synchronized void clearProvider(String providerId) {
            if (providerId == null || providerId.trim().isEmpty()) return;
            String prefix = providerId.trim().toLowerCase(Locale.ROOT) + "|";
            java.util.Iterator<java.util.Map.Entry<String, CapEntry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getKey().startsWith(prefix)) it.remove();
            }
        }
        synchronized void clearAll() {
            entries.clear();
        }
    }

    static final class CapPlan {
        final JSONObject payload;
        final int learnedStatedCap;

        CapPlan(JSONObject payload, int learnedStatedCap) {
            this.payload = payload;
            this.learnedStatedCap = learnedStatedCap;
        }
    }

    static String outputCapScopeKey(String providerId, String baseUrl, String credentialIdentity, String upstreamModel) {
        String p = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        String m = upstreamModel == null ? "" : upstreamModel.trim().toLowerCase(Locale.ROOT);
        if (p.isEmpty() || m.isEmpty()) return "";
        String urlHash = shortHash(baseUrl == null ? "" : baseUrl.trim());
        String credHash = shortHash(credentialIdentity == null ? "" : credentialIdentity.trim());
        return p + "|" + urlHash + "|" + credHash + "|" + m;
    }

    private static String shortHash(String s) {
        if (s == null || s.isEmpty()) return "0";
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.US, "%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private ContextLimitRetry() { }

    /**
     * 解析纯输出上限超限（400/422）中厂商明确声明的单次输出上限；
     * 若未命中明确上界语境、命中下界提示、或未严格小于 asked，返回 0。
     */
    static int statedOutputCap(String rawBody, int asked) {
        if (rawBody == null || rawBody.isEmpty()) return 0;
        String rawText = extractErrorText(rawBody);
        if (rawText.trim().isEmpty()) return 0;
        // 避免与上下文窗口溢出混淆（后者交由 replyLeft 处理）
        String low = rawText.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        if (low.contains("context length") || low.contains("context limit") || low.contains("context window")) {
            return 0;
        }
        String[] clauses = rawText.split("(?:[;；。\\n]+|\\.(?=\\s|$))");
        for (String rawClause : clauses) {
            String clause = rawClause.replaceAll("\\s+", " ").trim();
            if (clause.isEmpty()) continue;
            if (LOWER_BOUND_EXCLUSION.matcher(clause).find()) continue;
            java.util.List<int[]> mentions = new java.util.ArrayList<int[]>();
            Matcher mm = OUTPUT_PARAM_MENTION.matcher(clause);
            while (mm.find()) {
                mentions.add(new int[]{ mm.start(), mm.end() });
            }
            if (mentions.isEmpty()) continue;
            for (Pattern p : STATED_OUTPUT_CAP_PATTERNS) {
                Matcher m = p.matcher(clause);
                while (m.find()) {
                    int mStart = m.start();
                    int mEnd = m.end();
                    int bestGap = Integer.MAX_VALUE;
                    String bestBetween = null;
                    for (int[] mention : mentions) {
                        int aStart = mention[0];
                        int aEnd = mention[1];
                        int gap;
                        String between;
                        if (Math.max(mStart, aStart) < Math.min(mEnd, aEnd)) {
                            gap = 0;
                            between = "";
                        } else if (aEnd <= mStart) {
                            gap = mStart - aEnd;
                            between = clause.substring(aEnd, mStart);
                        } else {
                            gap = aStart - mEnd;
                            between = clause.substring(mEnd, aStart);
                        }
                        if (gap < bestGap) {
                            bestGap = gap;
                            bestBetween = between;
                        }
                    }
                    if (bestGap <= 80 && bestBetween != null && !OTHER_PARAM_MENTION.matcher(bestBetween).find()) {
                        int cap = parseSafeInt(m.group(1));
                        if (cap >= MIN_STATED_OUTPUT_CAP && (asked <= 0 || cap < asked)) {
                            return cap;
                        }
                    }
                }
            }
        }
        // 第二遍：安全跨相邻句兜底（如 "Invalid max_tokens. The maximum allowed is 8192."）；
        // 仅当前句明确指向输出参数且不含其他参数，且紧邻下一句不含其他参数与下界排除词时才允许匹配。
        java.util.List<String> normalizedClauses = new java.util.ArrayList<String>(clauses.length);
        for (String rawClause : clauses) {
            String clause = rawClause.replaceAll("\\s+", " ").trim();
            if (!clause.isEmpty()) normalizedClauses.add(clause);
        }
        for (int i = 0; i + 1 < normalizedClauses.size(); i++) {
            String first = normalizedClauses.get(i);
            String second = normalizedClauses.get(i + 1);
            if (LOWER_BOUND_EXCLUSION.matcher(first).find() || LOWER_BOUND_EXCLUSION.matcher(second).find()) continue;
            if (!OUTPUT_PARAM_MENTION.matcher(first).find()) continue;
            if (OTHER_PARAM_MENTION.matcher(first).find() || OTHER_PARAM_MENTION.matcher(second).find()) continue;
            for (Pattern p : STATED_OUTPUT_CAP_PATTERNS) {
                Matcher m = p.matcher(second);
                while (m.find()) {
                    int cap = parseSafeInt(m.group(1));
                    if (cap >= MIN_STATED_OUTPUT_CAP && (asked <= 0 || cap < asked)) {
                        return cap;
                    }
                }
            }
        }
        return 0;
    }

    /** 发送前按记忆的单次输出上限预先收紧；若无需收紧返回原对象。 */
    static JSONObject applyRememberedChatCap(JSONObject payload, int rememberedCap, ContextGuard.Config guardCfg) {
        if (payload == null || rememberedCap < MIN_STATED_OUTPUT_CAP) return payload;
        JSONObject capped = applyExplicitChatCap(payload, rememberedCap, guardCfg, false);
        return capped != null ? capped : payload;
    }

    static JSONObject applyRememberedResponsesCap(JSONObject request, int rememberedCap, ContextGuard.Config guardCfg) {
        if (request == null || rememberedCap < MIN_STATED_OUTPUT_CAP) return request;
        JSONObject capped = applyExplicitResponsesCap(request, rememberedCap, guardCfg);
        return capped != null ? capped : request;
    }

    static JSONObject applyRememberedAnthropicCap(JSONObject anth, int rememberedCap, ContextGuard.Config guardCfg) {
        if (anth == null || rememberedCap < MIN_STATED_OUTPUT_CAP) return anth;
        JSONObject capped = applyExplicitAnthropicCap(anth, rememberedCap, guardCfg, false);
        return capped != null ? capped : anth;
    }

    /** 从错误响应体或纯文本中解析剩余可用输出 token；未命中或提示词已占满窗口返回 0。 */
    static int replyLeft(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) return 0;
        String text = extractErrorText(rawBody).replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) return 0;

        Matcher m = WINDOW_AND_PROMPT.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(1)), parseSafeInt(m.group(2)));
        }
        m = WINDOW_AND_MIN_INPUT.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(1)), parseSafeInt(m.group(2)));
        }
        m = OPENROUTER_WINDOW.matcher(text);
        if (m.find()) {
            int window = parseSafeInt(m.group(1));
            int prompt = 0;
            for (String component : m.group(2).split(",", -1)) {
                Matcher part = OPENROUTER_PART.matcher(component.trim());
                if (!part.matches()) return 0;
                int v = parseSafeInt(part.group(1));
                if (v < 0) return 0;
                prompt = saturatingAdd(prompt, v);
            }
            return diffPositive(window, prompt);
        }
        m = ANTHROPIC_INPUT_PLUS_MAX.matcher(text);
        if (m.find()) {
            return diffPositive(parseSafeInt(m.group(2)), parseSafeInt(m.group(1)));
        }
        return 0;
    }

    /** 对 OpenAI Chat 请求下调输出上限；支持上下文溢出与纯输出上限超限；不符合条件或未收紧时返回 null。 */
    static CapPlan planChatCap(JSONObject payload, int status, String rawBody, ContextGuard.Config guardCfg,
                               OutputCapMemory memory, String scopeKey) {
        if (payload == null || (status != 400 && status != 422)) return null;
        int curTok = positiveInt(payload.opt("max_tokens"));
        int curComp = positiveInt(payload.opt("max_completion_tokens"));
        int curMax = curTok > 0 && curComp > 0 ? Math.min(curTok, curComp) : Math.max(curTok, curComp);
        int targetCap = effectiveTargetCap(replyLeft(rawBody), guardCfg);
        int learnedStated = 0;
        if (targetCap <= 0) {
            int stated = statedOutputCap(rawBody, curMax);
            if (stated > 0) {
                targetCap = effectiveStatedCap(stated, guardCfg);
                if (targetCap > 0) learnedStated = stated;
            }
        }
        if (targetCap <= 0) return null;
        JSONObject next = applyExplicitChatCap(payload, targetCap, guardCfg, learnedStated == 0);
        return next == null ? null : new CapPlan(next, learnedStated);
    }

    static JSONObject capChatPayload(JSONObject payload, String errBody, ContextGuard.Config guardCfg) {
        return capChatPayload(payload, errBody, guardCfg, null, null);
    }

    static JSONObject capChatPayload(JSONObject payload, String errBody, ContextGuard.Config guardCfg,
                                     OutputCapMemory memory, String scopeKey) {
        CapPlan plan = planChatCap(payload, 400, errBody, guardCfg, memory, scopeKey);
        if (plan == null) return null;
        if (plan.learnedStatedCap > 0 && memory != null && scopeKey != null && !scopeKey.isEmpty()) {
            memory.learn(scopeKey, plan.learnedStatedCap, System.currentTimeMillis());
        }
        return plan.payload;
    }

    private static JSONObject applyExplicitChatCap(JSONObject payload, int targetCap, ContextGuard.Config guardCfg, boolean allowDropThinking) {
        int curTok = positiveInt(payload.opt("max_tokens"));
        int curComp = positiveInt(payload.opt("max_completion_tokens"));
        int curMax = curTok > 0 && curComp > 0 ? Math.min(curTok, curComp) : Math.max(curTok, curComp);
        if (curMax > 0 && targetCap >= curMax) return null;
        if (!allowDropThinking && hasEnabledThinking(payload) && targetCap <= 1024) return null;
        try {
            JSONObject next = new JSONObject(payload.toString());
            if (curComp > 0) next.put("max_completion_tokens", targetCap);
            if (curTok > 0) next.put("max_tokens", targetCap);
            if (curComp <= 0 && curTok <= 0) next.put("max_tokens", targetCap);
            clampThinkingBudgetIfNeeded(next, targetCap);
            if (guardCfg != null && guardCfg.enabled) {
                ContextGuard.Result checked = ContextGuard.fit(next, guardCfg);
                if (checked.error != null || checked.budgetExceeded) return null;
            }
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 对 Responses 请求下调 max_output_tokens；不符合条件或未收紧时返回 null。 */
    static CapPlan planResponsesCap(JSONObject request, int status, String rawBody, ContextGuard.Config guardCfg,
                                    OutputCapMemory memory, String scopeKey) {
        if (request == null || (status != 400 && status != 422)) return null;
        int curMax = positiveInt(request.opt("max_output_tokens"));
        int targetCap = effectiveTargetCap(replyLeft(rawBody), guardCfg);
        int learnedStated = 0;
        if (targetCap <= 0) {
            int stated = statedOutputCap(rawBody, curMax);
            if (stated > 0) {
                targetCap = effectiveStatedCap(stated, guardCfg);
                if (targetCap > 0) learnedStated = stated;
            }
        }
        if (targetCap <= 0) return null;
        JSONObject next = applyExplicitResponsesCap(request, targetCap, guardCfg);
        return next == null ? null : new CapPlan(next, learnedStated);
    }

    static JSONObject capResponsesPayload(JSONObject request, String errBody, ContextGuard.Config guardCfg) {
        return capResponsesPayload(request, errBody, guardCfg, null, null);
    }

    static JSONObject capResponsesPayload(JSONObject request, String errBody, ContextGuard.Config guardCfg,
                                          OutputCapMemory memory, String scopeKey) {
        CapPlan plan = planResponsesCap(request, 400, errBody, guardCfg, memory, scopeKey);
        if (plan == null) return null;
        if (plan.learnedStatedCap > 0 && memory != null && scopeKey != null && !scopeKey.isEmpty()) {
            memory.learn(scopeKey, plan.learnedStatedCap, System.currentTimeMillis());
        }
        return plan.payload;
    }

    private static JSONObject applyExplicitResponsesCap(JSONObject request, int targetCap, ContextGuard.Config guardCfg) {
        int curMax = positiveInt(request.opt("max_output_tokens"));
        if (curMax > 0 && targetCap >= curMax) return null;
        try {
            JSONObject next = new JSONObject(request.toString());
            next.put("max_output_tokens", targetCap);
            if (guardCfg != null && guardCfg.enabled && guardCfg.maxBodyBytes > 0) {
                ContextGuard.Result checked = ContextGuard.fit(next, guardCfg);
                if (checked.error != null || checked.budgetExceeded) return null;
            }
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 对 Anthropic Messages 请求下调 max_tokens（并同步收紧越界的 thinking.budget_tokens，不静默删除 thinking）。 */
    static CapPlan planAnthropicCap(JSONObject anth, int status, String rawBody, ContextGuard.Config guardCfg,
                                    OutputCapMemory memory, String scopeKey) {
        if (anth == null || (status != 400 && status != 422)) return null;
        int curMax = positiveInt(anth.opt("max_tokens"));
        int targetCap = effectiveTargetCap(replyLeft(rawBody), guardCfg);
        int learnedStated = 0;
        if (targetCap <= 0) {
            int stated = statedOutputCap(rawBody, curMax);
            if (stated > 0) {
                targetCap = effectiveStatedCap(stated, guardCfg);
                if (targetCap > 0) learnedStated = stated;
            }
        }
        if (targetCap <= 0) return null;
        JSONObject next = applyExplicitAnthropicCap(anth, targetCap, guardCfg, learnedStated == 0);
        return next == null ? null : new CapPlan(next, learnedStated);
    }

    static JSONObject capAnthropicPayload(JSONObject anth, String errBody, ContextGuard.Config guardCfg) {
        return capAnthropicPayload(anth, errBody, guardCfg, null, null);
    }

    static JSONObject capAnthropicPayload(JSONObject anth, String errBody, ContextGuard.Config guardCfg,
                                          OutputCapMemory memory, String scopeKey) {
        CapPlan plan = planAnthropicCap(anth, 400, errBody, guardCfg, memory, scopeKey);
        if (plan == null) return null;
        if (plan.learnedStatedCap > 0 && memory != null && scopeKey != null && !scopeKey.isEmpty()) {
            memory.learn(scopeKey, plan.learnedStatedCap, System.currentTimeMillis());
        }
        return plan.payload;
    }

    private static JSONObject applyExplicitAnthropicCap(JSONObject anth, int targetCap, ContextGuard.Config guardCfg, boolean allowDropThinking) {
        int curMax = positiveInt(anth.opt("max_tokens"));
        if (curMax > 0 && targetCap >= curMax) return null;
        if (!allowDropThinking && hasEnabledThinking(anth) && targetCap <= 1024) return null;
        try {
            JSONObject next = new JSONObject(anth.toString());
            next.put("max_tokens", targetCap);
            clampThinkingBudgetIfNeeded(next, targetCap);
            AnthropicReasoningPolicy.validateOutputCompatibility(next);
            return next;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static int effectiveTargetCap(int left, ContextGuard.Config guardCfg) {
        if (left < MIN_REPLY_LEFT) return 0;
        if (guardCfg != null && guardCfg.enabled && guardCfg.maxOutputTokens > 0) {
            return Math.min(left, guardCfg.maxOutputTokens);
        }
        return left;
    }

    private static int effectiveStatedCap(int stated, ContextGuard.Config guardCfg) {
        if (stated < MIN_STATED_OUTPUT_CAP) return 0;
        if (guardCfg != null && guardCfg.enabled && guardCfg.maxOutputTokens > 0) {
            return Math.min(stated, guardCfg.maxOutputTokens);
        }
        return stated;
    }

    private static boolean hasEnabledThinking(JSONObject payload) {
        Object rawThinking = payload.opt("thinking");
        return rawThinking instanceof JSONObject && "enabled".equals(((JSONObject) rawThinking).optString("type", ""));
    }

    private static void clampThinkingBudgetIfNeeded(JSONObject payload, int targetCap) {
        Object rawThinking = payload.opt("thinking");
        if (!(rawThinking instanceof JSONObject)) return;
        JSONObject thinking = (JSONObject) rawThinking;
        if (!"enabled".equals(thinking.optString("type", ""))) return;
        Object rawBudget = thinking.opt("budget_tokens");
        if (!(rawBudget instanceof Number)) return;
        double budget = ((Number) rawBudget).doubleValue();
        if (!Double.isFinite(budget) || budget < targetCap) return;
        if (targetCap > 1024) {
            thinking.put("budget_tokens", targetCap - 1);
        } else {
            payload.remove("thinking");
        }
    }

    static String extractErrorText(String rawBody) {
        if (rawBody == null) return "";
        String trimmed = rawBody.trim();
        if (trimmed.startsWith("<") || trimmed.startsWith("[")) return "";
        if (trimmed.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(trimmed);
                Object error = json.opt("error");
                if (error instanceof String) return (String) error;
                JSONObject err = json.optJSONObject("error");
                if (err != null && err.opt("message") instanceof String) {
                    return err.optString("message", "");
                }
                if (json.opt("message") instanceof String) {
                    return json.optString("message", "");
                }
                if (json.opt("msg") instanceof String) {
                    return json.optString("msg", "");
                }
            } catch (Exception ignored) {
                // A malformed error envelope is insufficient evidence for a replay.
            }
            return "";
        }
        return trimmed;
    }

    private static int diffPositive(int window, int prompt) {
        if (window <= 0 || prompt < 0 || window <= prompt) return 0;
        return window - prompt;
    }

    private static int parseSafeInt(String digits) {
        if (digits == null || digits.isEmpty()) return -1;
        try {
            long val = Long.parseLong(digits);
            if (val <= 0 || val > Integer.MAX_VALUE) return val == 0 ? 0 : -1;
            return (int) val;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static int saturatingAdd(int a, int b) {
        long sum = (long) a + (long) b;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    private static int positiveInt(Object val) {
        if (!(val instanceof Number)) return 0;
        double d = ((Number) val).doubleValue();
        return Double.isFinite(d) && d > 0 && d <= Integer.MAX_VALUE ? (int) d : 0;
    }
}
