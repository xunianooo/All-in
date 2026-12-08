package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 第一批（安全 + 5 家供应商硬核 P0）与第二批（网关容错/路由/账本/持久停用）综合离线回归测试。
 */
public final class UpstreamBatch12HardeningOfflineTest {
    private static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    public static void main(String[] args) throws Exception {
        testDoubaoSecretScrubbing();
        testTraeFunctionsIncludesBuilder();
        testLoomy200ClientHeaders();
        testAntigravityCloakAndReword();
        testCatPawMixedProseAndNativeToolUse();
        testCommercialKeyPoolModelAndAgyQuota();
        testCustomProviderAcceptPrecedence();
        testSamplingParamCompat();
        testContextLimitRetryStatedOutputCap();
        testCustomMessagesCacheAccounting();
        testAccountRoutingShortWindowCap();
        testAntigravityTosDisabledAndRestStore();
        System.out.println("UpstreamBatch12HardeningOfflineTest PASS: " + checks + " checks");
    }

    private static void testDoubaoSecretScrubbing() {
        JSONObject account = new JSONObject()
                .put("cookie", "sessionid=secret_sess_987654321; msToken=secret_ms_token_abc123; other=ok")
                .put("token", "doubao_tok_secret_value");
        String raw = "upstream echoed cookie=secret_sess_987654321 Bearer eyJSecretToken12345 sk-liveSecret9999 "
                + "https://www.doubao.com/samantha/chat/completion?msToken=secret_ms_token_abc123&a=1";
        String clean = DoubaoWorkAuth.scrubSecrets(raw, account);
        check(!clean.contains("secret_sess_987654321"), "sessionid value must be redacted");
        check(!clean.contains("secret_ms_token_abc123"), "msToken value must be redacted");
        check(!clean.contains("eyJSecretToken12345"), "Bearer token must be redacted");
        check(!clean.contains("sk-liveSecret9999"), "sk- key must be redacted");
        check(clean.contains("https://www.doubao.com/samantha/chat/completion?[REDACTED]"), "URL query redacted");

        DoubaoWorkAuth.Failure f = DoubaoWorkAuth.mapUpstreamError(
                new JSONObject().put("message", "err cookie=secret_sess_987654321"), 500, account);
        check(!f.getMessage().contains("secret_sess_987654321"), "mapUpstreamError redacts account secret");
    }

    private static void testTraeFunctionsIncludesBuilder() throws Exception {
        Field f = GatewayServer.class.getDeclaredField("TRAE_FUNCTIONS");
        f.setAccessible(true);
        String[] functions = (String[]) f.get(null);
        List<String> list = Arrays.asList(functions);
        check(list.size() == 7, "TRAE_FUNCTIONS must have all 7 entries");
        check(list.contains("builder_v3") && list.contains("builder"), "TRAE_FUNCTIONS includes builder_v3 and builder");
    }

    private static void testLoomy200ClientHeaders() {
        JSONObject accWithUid = new JSONObject().put("id", "loomy_1").put("uid", "user-42").put("name", "138****8000").put("token", "tok_secret");
        String d1 = LoomyAuth.deviceId(accWithUid);
        String d2 = LoomyAuth.deviceId(new JSONObject().put("uid", "user-42"));
        check(d1 != null && d1.equals(d2), "deviceId is deterministic for uid");
        check(d1.matches("^desktop-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"), "deviceId v4 shape: " + d1);
        check(!d1.contains("138") && !d1.contains("tok_secret"), "deviceId leaks neither phone nor token");

        String fallbackId = LoomyAuth.deviceId(new JSONObject().put("id", "loomy_legacy_9"));
        check(fallbackId != null && fallbackId.startsWith("desktop-"), "legacy account falls back to account.id");
        check(LoomyAuth.deviceId(new JSONObject()) == null, "empty account omits deviceId");

        Map<String, String> chatH = LoomyAuth.clientHeaders(accWithUid, false);
        check("loomy-desktop/2.0.0".equals(chatH.get("X-Loomy-Client")), "chat client header");
        check("pi/1.4.0".equals(chatH.get("X-Loomy-Kernel")), "chat kernel header");
        check(!chatH.containsKey("X-Loomy-Request-Purpose"), "chat omits image purpose");
        check(chatH.get("traceparent").matches("^00-[0-9a-f]{32}-[0-9a-f]{16}-01$"), "chat traceparent format");
        check(chatH.get("TurnId") != null && chatH.get("TurnId").length() == 36, "chat TurnId UUID");
        check(d1.equals(chatH.get("X-Loomy-Device-ID")), "chat device id");

        Map<String, String> drawH = LoomyAuth.clientHeaders(accWithUid, true);
        check("loomy-desktop/2.0.0".equals(drawH.get("X-Loomy-Client")), "draw client header");
        check(!drawH.containsKey("X-Loomy-Kernel"), "draw omits kernel header");
        check("image_generate".equals(drawH.get("X-Loomy-Request-Purpose")), "draw sets image_generate purpose");
    }

    private static void testAntigravityCloakAndReword() {
        String billing = "x-anthropic-billing-header: cc_version=2.1; cc_entrypoint=cli\nKeep this line.";
        check("Keep this line.".equals(AntigravityAuth.cloak(billing)), "billing header line removed completely");

        String obscured = "You\u200b are\n  Open\u2060Code, and you are Claude Code, Anthropic's official CLI for Claude.";
        String cloaked = AntigravityAuth.cloak(obscured);
        check(!cloaked.contains("\u200b") && !cloaked.contains("\u2060"), "invisible chars stripped from matched rules");
        check(cloaked.contains("You're\n  OpenCode"), "OpenCode reworded keeping whitespace: " + cloaked);
        check(cloaked.contains("you're Claude Code, Anthropic's official CLI for Claude"), "Claude Code CLI reworded");

        String rfc = "RFC 2119 keywords: MUST, REQUIRED,\nSHOULD, RECOMMENDED, MAY, OPTIONAL.";
        check(AntigravityAuth.cloak(rfc).contains("RFC 2119 key words:"), "RFC 2119 multiline reworded");

        String sdk = "Built on Anthropic's Claude Agent SDK";
        check("Built on the Claude Agent SDK by Anthropic".equals(AntigravityAuth.cloak(sdk)), "SDK line reworded");

        String pi = "A coding assistant running inside pi";
        check("A coding assistant running within pi".equals(AntigravityAuth.cloak(pi)), "pi line reworded");

        String dsh = "You are an AI agent powered by DeepSeek Harness. The browser provides no implicit DOM, route, or screenshot context.";
        String dshOut = AntigravityAuth.cloak(dsh);
        check(dshOut.contains("You're an AI agent powered by DeepSeek Harness")
                && dshOut.contains("The browser gives no implicit DOM, route, or screenshot context."), "DSH rules reworded");

        String userSafe = "How do I install OpenCode and Claude Code?";
        check(userSafe.equals(AntigravityAuth.cloakUser(userSafe)), "user turn normal question untouched");
        String userCodex = "You are Codex, a coding agent based on GPT-5.";
        check("You are Codex, a coding agent built on GPT-5.".equals(AntigravityAuth.cloakUser(userCodex)), "user turn Codex GPT-5 reworded");

        String atPara = "Tokens prefixed with @ are paths the user explicitly referenced. Relative paths resolve from the workspace root; absolute paths identify files or directories on the host. A trailing slash marks a directory: list it when its contents matter. Anything else is a file: use the read tool when its contents are needed, and do not claim to have inspected it before reading. @\"...\" quotes a path containing spaces.";
        check(AntigravityAuth.outgoingSystem(atPara).contains("When the user writes @ followed by a path"), "DSH @ paragraph reworded");

        JSONObject env = AntigravityClient.buildEnvelope(new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "x-anthropic-billing-header: abc"))
                        .put(new JSONObject().put("role", "user").put("content", "You are Codex, an agent based on GPT-5."))),
                "claude-sonnet-4-6", "proj-1");
        JSONObject req = env.getJSONObject("request");
        check(!req.has("systemInstruction"), "emptied billing-only systemInstruction omitted");
        String userSent = req.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text");
        check("You are Codex, an agent built on GPT-5.".equals(userSent), "buildEnvelope rewords user Codex GPT-5 line");
    }

    private static void testCatPawMixedProseAndNativeToolUse() throws Exception {
        JSONArray tools = new JSONArray().put(new JSONObject()
                .put("type", "function")
                .put("function", new JSONObject()
                        .put("name", "Read")
                        .put("parameters", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject().put("path", new JSONObject().put("type", "string")))
                                .put("required", new JSONArray().put("path")))));

        // 1. 历史 tool_calls 展平改为标准 JSON
        JSONArray hist = new JSONArray()
                .put(new JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                        .put("tool_calls", new JSONArray().put(new JSONObject()
                                .put("id", "c1").put("type", "function")
                                .put("function", new JSONObject().put("name", "Read").put("arguments", "{\"path\":\"a.txt\"}")))))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "ok"));
        JSONArray prepped = CatPawToolBridge.prepare(hist, tools, "auto");
        String flatContent = prepped.getJSONObject(1).getString("content");
        check(flatContent.startsWith("{\"tool_calls\":[") && flatContent.contains("\"name\":\"Read\""), "history flattened as JSON");

        // 2. 正文 + 独立行 JSON 混排（保留正文并提取 tool_calls）
        String mixed = "I will read the file first.\n{\"tool_calls\":[{\"name\":\"Read\",\"arguments\":{\"path\":\"a.txt\"}}]}";
        CatPawToolBridge.SplitResult sr = CatPawToolBridge.splitReply(mixed, tools, "auto");
        check(sr.calls.length() == 1 && "Read".equals(sr.calls.getJSONObject(0).getJSONObject("function").getString("name")), "mixed prose+json call extracted");
        check("I will read the file first.".equals(sr.prose), "accompanying prose preserved: " + sr.prose);

        // 3. 普通示例代码块不被误判
        String codeExample = "Example:\n```python\nprint('hello')\n```\nDone.";
        CatPawToolBridge.SplitResult ex = CatPawToolBridge.splitReply(codeExample, tools, "auto");
        check(ex.calls.length() == 0 && codeExample.equals(ex.prose), "non-tool code block preserved as prose");

        // 4. 流式正文+工具混排
        String sseMixed = "data: " + new JSONObject().put("message", new JSONObject().put("model", "m").put("finished", false)
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", "Checking now.\n")))) + "\n\n"
                + "data: " + new JSONObject().put("message", new JSONObject().put("model", "m").put("finished", true)
                .put("content", new JSONArray().put(new JSONObject().put("type", "text")
                        .put("text", "Checking now.\n{\"tool_calls\":[{\"name\":\"Read\",\"arguments\":{\"path\":\"b.txt\"}}]}")))) + "\n\n"
                + "data: [DONE]\n\n";
        try (RequestContext ctx = new RequestContext("t", NetworkPolicy.capture(), 5000);
             CatPawStream stream = CatPawStream.open("tok", "auto",
                     new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")),
                     null, "catpaw/auto", ctx,
                     (path, body, h, r) -> new CatPawStream.Reply(200,
                             new ByteArrayInputStream((path.endsWith("/round") ? "{\"code\":0}" : path.endsWith("/event") ? "{}" : sseMixed).getBytes(StandardCharsets.UTF_8)),
                             null, r),
                     tools, "auto", null)) {
            String out = readAll(stream);
            check(out.contains("Checking now."), "streamed mixed prose emitted");
            check(out.contains("\"tool_calls\"") && out.contains("b.txt"), "streamed mixed tool call emitted");
            check(out.contains("\"finish_reason\":\"tool_calls\""), "streamed finish_reason is tool_calls");
        }

        // 5. 纯原生 tool_use（text=""）不被 125 空回答误杀，且纯空白无 tool_use 仍拦截
        String sseNative = "data: " + new JSONObject().put("message", new JSONObject().put("model", "kimi-k3.1-pro").put("finished", true)
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "tool_use").put("toolCallId", "call_nat_1").put("toolName", "Read")
                        .put("toolParams", "{\"path\":\"c.txt\"}")))) + "\n\n"
                + "data: [DONE]\n\n";
        try (RequestContext ctx = new RequestContext("t", NetworkPolicy.capture(), 5000);
             CatPawStream stream = CatPawStream.open("tok", "auto",
                     new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")),
                     null, "catpaw/auto", ctx,
                     (path, body, h, r) -> new CatPawStream.Reply(200,
                             new ByteArrayInputStream((path.endsWith("/round") ? "{\"code\":0}" : path.endsWith("/event") ? "{}" : sseNative).getBytes(StandardCharsets.UTF_8)),
                             null, r),
                     tools, "auto", null)) {
            String out = readAll(stream);
            check(out.contains("call_nat_1") && out.contains("c.txt"), "pure native tool_use succeeds without empty-answer false positive");
        }

        String sseEmpty = "data: " + new JSONObject().put("message", new JSONObject().put("model", "m").put("finished", true)
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", "   ").put("reasoningContent", "thinking only")))) + "\n\n"
                + "data: [DONE]\n\n";
        boolean blockedEmpty = false;
        try (RequestContext ctx = new RequestContext("t", NetworkPolicy.capture(), 5000);
             CatPawStream stream = CatPawStream.open("tok", "auto",
                     new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")),
                     null, "catpaw/auto", ctx,
                     (path, body, h, r) -> new CatPawStream.Reply(200,
                             new ByteArrayInputStream((path.endsWith("/round") ? "{\"code\":0}" : path.endsWith("/event") ? "{}" : sseEmpty).getBytes(StandardCharsets.UTF_8)),
                             null, r),
                     tools, "auto", null)) {
            String out = readAll(stream);
            if (out.contains("\"error\"")) blockedEmpty = true;
        } catch (IOException expected) {
            blockedEmpty = true;
        }
        check(blockedEmpty, "125 empty reasoning-only turn still rejected");
    }

    private static void testCommercialKeyPoolModelAndAgyQuota() {
        CommercialKeyPool.Decision missingCn = CommercialKeyPool.classify(400, null, "上游不认识这个模型 foo", false);
        check(missingCn.routeFallback && missingCn.scope == CommercialKeyPool.Scope.KEY_MODEL && !missingCn.retryKey,
                "CN unrecognized model cools KEY_MODEL and allows fallback");
        CommercialKeyPool.Decision missingCn2 = CommercialKeyPool.classify(404, null, "无法识别该模型 bar", false);
        check(missingCn2.routeFallback && missingCn2.scope == CommercialKeyPool.Scope.KEY_MODEL, "CN 无法识别模型 cools KEY_MODEL");

        CommercialKeyPool.Decision agyQuota = CommercialKeyPool.classify(429, null,
                "agy bridge: Antigravity quota reached: Individual quota reached", false);
        check(agyQuota.retryKey && agyQuota.scope == CommercialKeyPool.Scope.KEY_MODEL, "agy quota cools KEY_MODEL not whole KEY");
        CommercialKeyPool.Decision capQuota = CommercialKeyPool.classify(429, null,
                "You have exhausted your capacity on this model. Please try later.", false);
        check(capQuota.retryKey && capQuota.scope == CommercialKeyPool.Scope.KEY_MODEL, "Code Assist capacity cools KEY_MODEL");
    }

    private static void testCustomProviderAcceptPrecedence() throws Exception {
        JSONObject pNoAccept = CustomProvider.validate(new JSONObject()
                .put("id", "custom-test").put("name", "T").put("protocol", "anthropic")
                .put("baseUrl", "https://example.invalid/v1").put("authMode", "auto")
                .put("enabled", true).put("models", new JSONArray()).put("headers", new JSONObject())
                .put("keys", new JSONArray().put("k1")));
        HttpURLConnection c1 = (HttpURLConnection) new URL("http://127.0.0.1:9/v1/messages").openConnection();
        CustomProvider.apply(c1, pNoAccept, "k1", true, "application/json");
        check("application/json".equals(c1.getRequestProperty("Accept")), "passthrough client Accept applied when custom headers omit Accept");

        JSONObject pWithAccept = CustomProvider.validate(new JSONObject()
                .put("id", "custom-test2").put("name", "T2").put("protocol", "anthropic")
                .put("baseUrl", "https://example.invalid/v1").put("authMode", "auto")
                .put("enabled", true).put("models", new JSONArray())
                .put("keys", new JSONArray().put("k1"))
                .put("headers", new JSONObject().put("Accept", "application/vnd.custom+json")));
        HttpURLConnection c2 = (HttpURLConnection) new URL("http://127.0.0.1:9/v1/messages").openConnection();
        CustomProvider.apply(c2, pWithAccept, "k1", true, "application/json");
        check("application/vnd.custom+json".equals(c2.getRequestProperty("Accept")), "explicit custom provider Accept takes precedence over client Accept");
    }

    private static void testSamplingParamCompat() {
        SamplingParamCompat compat = new SamplingParamCompat();
        String key = SamplingParamCompat.scopeKey("github-copilot", "https://api.githubcopilot.com/chat/completions", "o3-mini");
        JSONObject body = new JSONObject().put("model", "o3-mini").put("temperature", 0.7).put("top_p", 0.9);
        long now = 1_000_000L;

        // 值越界（unsupported_value）绝不剥离
        JSONObject badVal = compat.stripOnRejection(body, 400,
                "{\"error\":{\"code\":\"unsupported_value\",\"message\":\"temperature must be between 0 and 2\"}}", key, false, now);
        check(badVal == null, "unsupported_value must not strip temperature");

        // 参数不支持则剥离并记忆
        JSONObject stripped = compat.stripOnRejection(body, 400,
                "{\"error\":{\"code\":\"unsupported_parameter\",\"message\":\"Unsupported parameter: 'temperature' is not supported with this model.\"}}",
                key, false, now);
        check(stripped != null && !stripped.has("temperature") && stripped.has("top_p"), "unsupported temperature stripped");

        JSONObject preStripped = compat.applyRemembered(new JSONObject().put("temperature", 0.5).put("top_p", 0.8), key, now + 60_000L);
        check(!preStripped.has("temperature") && preStripped.has("top_p"), "remembered strip applied before TTL");
        JSONObject expired = compat.applyRemembered(new JSONObject().put("temperature", 0.5), key, now + 7L * 3600_000L);
        check(expired.has("temperature"), "memory expires after TTL");

        // cannot both be specified 仅剥离 top_p 且不永久记住
        JSONObject both = compat.stripOnRejection(body, 400,
                "{\"error\":{\"message\":\"temperature and top_p cannot both be specified for this model\"}}", "k-both", false, now);
        check(both != null && both.has("temperature") && !both.has("top_p"), "mutual exclusion drops top_p only");
        check(compat.rememberedFlags("k-both", now) == 0, "mutual exclusion does not permanently ban fields");
    }

    private static void testContextLimitRetryStatedOutputCap() {
        check(ContextLimitRetry.statedOutputCap("{\"error\":{\"message\":\"body -> max_tokens: Input should be less than or equal to 32768\"}}", 65536) == 32768,
                "parses <= cap");
        check(ContextLimitRetry.statedOutputCap("{\"error\":{\"message\":\"the valid range of max_tokens is [1, 16384]\"}}", 32768) == 16384,
                "parses range cap");
        check(ContextLimitRetry.statedOutputCap("{\"error\":{\"message\":\"max_tokens 不能超过 8192\"}}", 16384) == 8192,
                "parses CN cap");
        // 反证：不误抓错误码或下界
        check(ContextLimitRetry.statedOutputCap("{\"error\":{\"code\":4001,\"message\":\"invalid request for max_tokens\"}}", 8192) == 0,
                "does not grab error code 4001 as cap");
        check(ContextLimitRetry.statedOutputCap("{\"error\":{\"message\":\"max_tokens must be greater than thinking.budget_tokens (4096)\"}}", 8192) == 0,
                "does not grab lower-bound budget_tokens");

        ContextLimitRetry.OutputCapMemory mem = new ContextLimitRetry.OutputCapMemory();
        JSONObject req = new JSONObject().put("model", "m").put("max_tokens", 65536);
        JSONObject capped = ContextLimitRetry.capChatPayload(req,
                "{\"error\":{\"message\":\"max_tokens must be less than or equal to 16384\"}}", null, mem, "p|u|m");
        check(capped != null && capped.getInt("max_tokens") == 16384, "chat payload capped and learned");
        check(mem.get("p|u|m", System.currentTimeMillis()) == 16384, "memory stores learned cap");

        // 带 thinking.enabled 且 cap <= 1024 时放弃静默改写
        JSONObject anthThinking = new JSONObject().put("model", "claude").put("max_tokens", 4096)
                .put("thinking", new JSONObject().put("type", "enabled").put("budget_tokens", 2048));
        JSONObject refuseSmall = ContextLimitRetry.capAnthropicPayload(anthThinking,
                "{\"error\":{\"message\":\"max_tokens must be less than or equal to 1024\"}}", null, mem, "p|u|c");
        check(refuseSmall == null, "never silently drops enabled thinking when stated cap <= 1024");
    }

    private static void testCustomMessagesCacheAccounting() {
        CustomMessagesCacheAccounting acc = new CustomMessagesCacheAccounting();
        String k = CustomMessagesCacheAccounting.key("custom-1", "claude-sonnet");
        // 中转站把 cache_read 算进 input_tokens：input=10000, cacheRead=9000, 估算=9500 -> 扣减为 1000
        long adj = acc.adjustUncachedInputForLedger(k, 10000, 9000, 9500);
        check(adj == 1000, "double-counted cache subtracted for custom-api: " + adj);

        // 中文首次半缓存长文（13000 汉字，CJK 1.5 权重估算 = 19500 > 1.1*11000）：绝不误杀
        StringBuilder cn = new StringBuilder(13000);
        for (int i = 0; i < 13000; i++) cn.append('测');
        long estCn = CustomMessagesCacheAccounting.estimateMessagesPromptTokens(new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", cn.toString()))));
        check(estCn >= 19500 && estCn <= 19510, "CJK weight 1.5 tok/char: " + estCn);
        long safeCn = acc.adjustUncachedInputForLedger(k, 11000, 9000, estCn);
        check(safeCn == 11000, "CN half-cached prompt not falsely subtracted");

        // 含图片请求返回 -1 跳过启发式
        long imgEst = CustomMessagesCacheAccounting.estimateMessagesPromptTokens(new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user")
                        .put("content", new JSONArray().put(new JSONObject().put("type", "image"))))));
        check(imgEst == -1, "image prompt skips heuristic");

        // 一旦观测到 input < cacheRead，记住 cacheApart 不再扣减
        String k2 = CustomMessagesCacheAccounting.key("custom-2", "claude-sonnet");
        check(acc.adjustUncachedInputForLedger(k2, 500, 9000, 9500) == 500, "apart response observed");
        check(acc.adjustUncachedInputForLedger(k2, 10000, 9000, 9500) == 10000, "cacheApart prevents subsequent subtraction");
    }

    private static void testAccountRoutingShortWindowCap() {
        long now = 1_700_000_000_000L;
        long weekReset = now + 5L * 24 * 3600_000L;
        long shortReset = now + 4L * 3600_000L;
        // 账号 A：周窗剩 80%，但 5h 窗仅剩 2%（快打穿）
        JSONObject aLow5h = new JSONObject().put("windows", new JSONArray()
                .put(new JSONObject().put("name", "primary_window").put("remainingPercent", 2).put("resetAt", shortReset))
                .put(new JSONObject().put("name", "secondary_window").put("remainingPercent", 80).put("resetAt", weekReset)));
        // 账号 B：周窗同样剩 80%，5h 窗剩 80%
        JSONObject bHealthy5h = new JSONObject().put("windows", new JSONArray()
                .put(new JSONObject().put("name", "primary_window").put("remainingPercent", 80).put("resetAt", shortReset))
                .put(new JSONObject().put("name", "secondary_window").put("remainingPercent", 80).put("resetAt", weekReset)));
        double pA = AccountRoutingPolicy.pressure(aLow5h, "gpt-5", now);
        double pB = AccountRoutingPolicy.pressure(bHealthy5h, "gpt-5", now);
        check(pA >= 0 && pB > pA, "5h nearly exhausted account gets lower pace pressure than healthy 5h account: pA=" + pA + " pB=" + pB);
    }

    private static void testAntigravityTosDisabledAndRestStore() throws Exception {
        String tosJson = "{\"error\":{\"code\":403,\"status\":\"PERMISSION_DENIED\",\"message\":\"Gemini Code Assist has been disabled in this account for violation of Terms of Service.\"}}";
        String geoJson = "{\"error\":{\"code\":403,\"status\":\"PERMISSION_DENIED\",\"message\":\"Service is not currently available in your location.\"}}";
        String scopeJson = "{\"error\":{\"code\":403,\"message\":\"disabled in this account for violation of Terms of Service\",\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\",\"reason\":\"ACCESS_TOKEN_SCOPE_INSUFFICIENT\"}]}}";
        check(AntigravityProtocol.isTermsOfServiceDisabled(403, tosJson), "exact 403 ToS JSON detected");
        check(!AntigravityProtocol.isTermsOfServiceDisabled(403, geoJson), "geo 403 never treated as ToS disabled");
        check(!AntigravityProtocol.isTermsOfServiceDisabled(403, scopeJson), "scope 403 never treated as ToS disabled");
        check(!AntigravityProtocol.isTermsOfServiceDisabled(403, "<html>403 Forbidden</html>"), "HTML 403 ignored");

        File dir = Files.createTempDirectory("allin-rest-store").toFile();
        File file = new File(dir, "account_rests.json");
        try {
            long now = System.currentTimeMillis();
            AccountRestStore store1 = new AccountRestStore();
            store1.bindFile(file);
            store1.markDisabled("antigravity", "ag-1", "Google", "ToS disabled", now);
            check(store1.isDisabled("antigravity", "ag-1", now + 1000L), "marked disabled in memory");
            check(file.isFile(), "account_rests.json atomically persisted");

            AccountRestStore store2 = new AccountRestStore();
            store2.bindFile(file);
            check(store2.isDisabled("antigravity", "ag-1", now + 1000L), "disabled state survives restart");
            check(!store2.isDisabled("antigravity", "ag-1", now + AccountRestStore.MAX_DISABLE_MS + 1000L), "disabled expires after 30 days");

            store2.markDisabled("antigravity", "ag-2", "Google", "ToS", now);
            check(store2.clear("antigravity", "ag-2"), "manual clear removes disabled record");
            check(!store2.isDisabled("antigravity", "ag-2", now + 1000L), "cleared account active immediately");
        } finally {
            file.delete();
            dir.delete();
        }
    }

    private static String readAll(CatPawStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }
}
