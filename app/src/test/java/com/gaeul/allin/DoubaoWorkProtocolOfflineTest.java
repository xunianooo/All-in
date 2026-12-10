package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Offline unit tests for Doubao Work models, protocol, image signing, auth/quota, stream decoder, and registry wiring. */
public final class DoubaoWorkProtocolOfflineTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        testModelsAndRates();
        testProtocolAndTools();
        testImageSniffAndSigning();
        testCookieAuthErrorsAndAllowance();
        testStreamDecoderModes();
        testCleanupQueueBound();
        testRegistryIntegration();
        System.out.println("DoubaoWorkProtocolOfflineTest PASS");
    }

    private static void testModelsAndRates() throws Exception {
        check("auto".equals(DoubaoWorkModels.slugify("自动", "9")), "mode 9 -> auto");
        check("deepseek-v4-1-flash".equals(DoubaoWorkModels.slugify("DeepSeek", "person-deepseek-v4-1-flash-261017")), "stable id with date strip");
        check("kimi-k3-1-pro".equals(DoubaoWorkModels.slugify("Kimi", "person-kimi-k3-1-pro-261111")), "kimi stable id");
        check("glm-5-3-flash".equals(DoubaoWorkModels.slugify("GLM", "person-glm-5-3-flash-261111")), "glm stable id");

        DoubaoWorkModels.RateInfo r1 = DoubaoWorkModels.readRate(new JSONArray().put(new JSONObject().put("text", "限时优惠 0.01x")));
        check(r1.rate != null && Math.abs(r1.rate - 0.01) < 1e-6 && !r1.free, "0.01x parsed");
        DoubaoWorkModels.RateInfo r2 = DoubaoWorkModels.readRate(new JSONArray().put(new JSONObject().put("text", "０．８０倍")));
        check(r2.rate != null && Math.abs(r2.rate - 0.8) < 1e-6, "fullwidth 0.80倍 parsed");
        DoubaoWorkModels.RateInfo r3 = DoubaoWorkModels.readRate(new JSONArray().put(new JSONObject().put("text", "小额免费")));
        check(r3.rate == null && r3.free, "小额免费 parsed as free");

        // parseModels filters office mode & skips need_upgrade
        JSONObject apiPayload = new JSONObject().put("data", new JSONObject().put("menuConfV2",
                new JSONObject().put("mode_list", new JSONObject().put("item_list", new JSONArray()
                        .put(new JSONObject().put("default_conversation_mode", "normal").put("mode_id", "1")
                                .put("model_list", new JSONObject().put("item_list", new JSONArray()
                                        .put(new JSONObject().put("model_item_key", "skip-normal").put("name", "Skip")))))
                        .put(new JSONObject().put("default_conversation_mode", "office").put("mode_id", "3").put("agent_mode", 1)
                                .put("model_list", new JSONObject().put("item_list", new JSONArray()
                                        .put(new JSONObject().put("model_item_key", "person-deepseek-v4-1-flash-261017")
                                                .put("name", "DeepSeek V4.1 Flash").put("item_id", 10001)
                                                .put("conversation_mode_list", new JSONArray().put("office"))
                                                .put("reasoning_effort_config", new JSONObject().put("default_level", 5)
                                                        .put("option_list", new JSONArray()
                                                                .put(new JSONObject().put("level", 3))
                                                                .put(new JSONObject().put("level", 5))))
                                                .put("model_extra_params", new JSONObject().put("total_window_size", "300000"))
                                                .put("tag_list", new JSONArray().put(new JSONObject().put("text", "限时优惠 0.01x"))))
                                        .put(new JSONObject().put("model_item_key", "vip-only").put("name", "VIP")
                                                .put("subscribe_config", new JSONObject().put("need_upgrade", true))))))))));

        Map<String, DoubaoWorkModels.Entry> parsed = DoubaoWorkModels.parseModels(apiPayload);
        check(parsed != null && parsed.size() == 1 && parsed.containsKey("deepseek-v4-1-flash"), "office parse");
        check(!parsed.containsKey("vip-only"), "need_upgrade filtered");

        // SSR extraction
        String ssrHtml = "<html><script>window.__DATA__={\"foo\":1,\"modeSelectData\":{\"menuConfV2\":"
                + apiPayload.getJSONObject("data").getJSONObject("menuConfV2").toString()
                + "},\"bar\":2};</script></html>";
        Map<String, DoubaoWorkModels.Entry> ssrParsed = DoubaoWorkModels.parseSsrModels(ssrHtml);
        check(ssrParsed != null && ssrParsed.containsKey("deepseek-v4-1-flash"), "SSR parse");

        Map<String, DoubaoWorkModels.Entry> merged = DoubaoWorkModels.mergeCatalogs(parsed, DoubaoWorkModels.fallbackModels());
        check(merged.size() == 9, "merged 9 baseline models");
        DoubaoWorkModels.Selected sel = DoubaoWorkModels.selectModel(merged, "deepseek-v4-1-flash", "low");
        check(sel.level == 3 && "low".equals(sel.effort), "effort selection low=3");
        DoubaoWorkModels.Selected selFallback = DoubaoWorkModels.selectModel(merged, "deepseek-v4-1-flash", "unsupported");
        check(selFallback.level == 5 && "high".equals(selFallback.effort), "effort fallback to default");
    }

    private static void testProtocolAndTools() throws Exception {
        // 1. Plain single-turn chat sends raw text without JSON wrapper
        JSONObject simpleReq = new JSONObject()
                .put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "你好世界")));
        DoubaoWorkProtocol.Prepared p1 = DoubaoWorkProtocol.prepareRequest(simpleReq, "deepseek-v4-1-flash");
        check("你好世界".equals(p1.prompt), "simple chat sends raw prompt without wrapper");
        check(!p1.toolsEnabled && !p1.structured, "no tools/structured");

        // 2. Multi-turn plain chat uses 用户：/助手：
        JSONObject multiReq = new JSONObject()
                .put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "1+1"))
                        .put(new JSONObject().put("role", "assistant").put("content", "2"))
                        .put(new JSONObject().put("role", "user").put("content", "再加1")));
        DoubaoWorkProtocol.Prepared p2 = DoubaoWorkProtocol.prepareRequest(multiReq, "deepseek-v4-1-flash");
        check(p2.prompt.contains("用户：1+1") && p2.prompt.contains("助手：2") && p2.prompt.contains("用户：再加1"), "multi-turn plain text");

        // 3. Tool calling request wraps JSON + TOOL_INSTRUCTION + numeric effort
        JSONArray tools = new JSONArray().put(new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", "get_weather")
                        .put("parameters", new JSONObject().put("type", "object"))));
        JSONObject toolReq = new JSONObject()
                .put("model", "deepseek-v4-1-flash")
                .put("reasoning_effort", 3)
                .put("tools", tools)
                .put("tool_choice", "auto")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "北京天气")));
        DoubaoWorkProtocol.Prepared p3 = DoubaoWorkProtocol.prepareRequest(toolReq, "deepseek-v4-1-flash");
        check(p3.toolsEnabled && "low".equals(p3.reasoningEffort), "tools enabled + numeric effort 3->low");
        check(p3.prompt.contains("工具传输协议") && p3.prompt.contains("get_weather"), "preamble + tools included");

        // 4. looksLikeToolJson & decided
        check(DoubaoWorkProtocol.decided("{") && DoubaoWorkProtocol.looksLikeToolJson("{\"tool_calls\":[]}"), "brace is tool json");
        check(!DoubaoWorkProtocol.decided("`") && !DoubaoWorkProtocol.decided("``") && DoubaoWorkProtocol.decided("```"), "fence waits for 3 backticks");
        check(DoubaoWorkProtocol.decided("好的") && !DoubaoWorkProtocol.looksLikeToolJson("好的，这是答案"), "prose is text");
        check(!DoubaoWorkProtocol.looksLikeToolJson("举例：{a:1}"), "example colon not tool json");

        // 5. decodeReply: fenced JSON, truncated salvage, issue #27 malformed tool-call drop vs required rejection
        JSONObject mOk = DoubaoWorkProtocol.decodeReply("```json\n{\"content\":\"查询中\",\"tool_calls\":[{\"name\":\"get_weather\",\"arguments\":{\"city\":\"北京\"}}]}\n```", p3);
        check("查询中".equals(mOk.optString("content")) && mOk.getJSONArray("tool_calls").length() == 1, "fenced tool reply decoded");
        JSONObject mSalvage = DoubaoWorkProtocol.decodeReply("{\"content\":\"正在查\",\"tool_calls\":[{\"name\":\"get_weather\",\"arguments\":{\"city\":\"上海\"}},{\"name\":\"get_weather\",\"arguments\":{\"city\":\"半截", p3);
        check(mSalvage.getJSONArray("tool_calls").length() == 1 && "正在查".equals(mSalvage.optString("content")), "truncated tool JSON salvaged");

        // 0.5.4 #27: tool_choice=auto 时丢弃缺 name / null / 未声明的坏调用，保留好调用或回退正文
        JSONObject mMixed = DoubaoWorkProtocol.decodeReply(
                "{\"content\":\"继续\",\"tool_calls\":[{\"name\":null,\"arguments\":{}},{\"name\":\"evil_tool\",\"arguments\":{}},{\"name\":\"get_weather\",\"arguments\":{\"city\":\"深圳\"}}]}", p3);
        check(mMixed.getJSONArray("tool_calls").length() == 1
                        && "get_weather".equals(mMixed.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("name")),
                "bad tool calls dropped while keeping valid call under auto");
        JSONObject mAllBadAuto = DoubaoWorkProtocol.decodeReply(
                "{\"content\":\"回退正文\",\"tool_calls\":[{\"name\":\"evil_tool\",\"arguments\":{}},{\"arguments\":{}}]}", p3);
        check(!mAllBadAuto.has("tool_calls") && "回退正文".equals(mAllBadAuto.optString("content")),
                "all-bad tool calls fall back to content under auto");

        JSONObject reqToolInput = new JSONObject(toolReq.toString()).put("tool_choice", "required");
        DoubaoWorkProtocol.Prepared p3Req = DoubaoWorkProtocol.prepareRequest(reqToolInput, "deepseek-v4-1-flash");
        boolean rejectedRequiredBad = false;
        try {
            DoubaoWorkProtocol.decodeReply("{\"content\":\"\",\"tool_calls\":[{\"name\":\"evil_tool\",\"arguments\":{}}]}", p3Req);
        } catch (DoubaoWorkAuth.Failure f) {
            rejectedRequiredBad = f.status == 502 && "invalid_tool_response".equals(f.code);
        }
        check(rejectedRequiredBad, "all-bad tool calls STILL rejected with 502 when tool_choice=required");

        // 5b. 0.5.6 纯图片消息（无文字）自动补默认指令，有文字时不覆盖
        Map<String, DoubaoWorkModels.Entry> fbCatalog = DoubaoWorkModels.fallbackModels();
        DoubaoWorkModels.Selected selModel = DoubaoWorkModels.selectModel(fbCatalog, "deepseek-v4-1-flash", "");
        JSONObject imgOnlyReq = new JSONObject()
                .put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/png;base64,AA=="))))));
        DoubaoWorkProtocol.Prepared pImgOnly = DoubaoWorkProtocol.prepareRequest(imgOnlyReq, "deepseek-v4-1-flash");
        JSONObject upImgOnly = DoubaoWorkProtocol.upstreamBody("7338286299411103781", pImgOnly, selModel, new JSONArray());
        String imgOnlyText = upImgOnly.getJSONArray("messages").getJSONObject(0).getJSONArray("content_block")
                .getJSONObject(0).getJSONObject("content").getJSONObject("text_block").getString("text");
        check(DoubaoWorkProtocol.DEFAULT_IMAGE_PROMPT.equals(imgOnlyText), "image-only message gets default prompt even if attachments empty");

        JSONObject imgTextReq = new JSONObject()
                .put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", "解释这张图"))
                        .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/png;base64,AA=="))))));
        DoubaoWorkProtocol.Prepared pImgText = DoubaoWorkProtocol.prepareRequest(imgTextReq, "deepseek-v4-1-flash");
        JSONObject upImgText = DoubaoWorkProtocol.upstreamBody("7338286299411103781", pImgText, selModel, new JSONArray());
        String imgCustomText = upImgText.getJSONArray("messages").getJSONObject(0).getJSONArray("content_block")
                .getJSONObject(0).getJSONObject("content").getJSONObject("text_block").getString("text");
        check("解释这张图".equals(imgCustomText), "image message with text preserves user text");

        // 5c. 会话复用：Turn 1 -> Turn 2 -> Turn 3 连续命中 + 并行 tool 结果完整保留 + LRU 淘汰 + cached_tokens 估算
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.BlockingQueue<String> deleted = new java.util.concurrent.LinkedBlockingQueue<>();
        DoubaoWorkContext ctx = new DoubaoWorkContext(2, DoubaoWorkContext.TTL_MS, clock::get);
        JSONObject t1Req = new JSONObject().put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "第一问")));
        DoubaoWorkProtocol.Prepared pt1 = DoubaoWorkProtocol.prepareRequest(t1Req, "deepseek-v4-1-flash");
        DoubaoWorkContext.Turn turn1 = ctx.begin("u1", "auth1", "client/chat", pt1, selModel, deleted::add);
        check(turn1.reuse == null, "turn 1 misses reuse");
        turn1.finish("500001", true, new JSONObject().put("role", "assistant").put("content", "第一答"));

        JSONObject t2Req = new JSONObject().put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "第一问"))
                        .put(new JSONObject().put("role", "assistant").put("content", "第一答"))
                        .put(new JSONObject().put("role", "user").put("content", "第二问")));
        DoubaoWorkProtocol.Prepared pt2 = DoubaoWorkProtocol.prepareRequest(t2Req, "deepseek-v4-1-flash");
        check(ctx.begin("u1", "auth1", "other/chat", pt2, selModel, deleted::add).reuse == null, "client isolated");
        check(ctx.begin("u1", "auth2", "client/chat", pt2, selModel, deleted::add).reuse == null, "credential isolated");
        check(ctx.begin("u2", "auth1", "client/chat", pt2, selModel, deleted::add).reuse == null, "account isolated");
        check(ctx.begin("u1", "auth1", "", pt2, selModel, deleted::add).reuse == null, "no trusted client scope");
        DoubaoWorkContext.Turn turn2 = ctx.begin("u1", "auth1", "client/chat", pt2, selModel, deleted::add);
        DoubaoWorkContext.Reuse r2 = turn2.reuse;
        check(r2 != null && "500001".equals(r2.conversationId) && r2.messageIndex == 2 && r2.deltaStartIndex == 2,
                "turn 2 hits turn 1 conversation");
        java.util.concurrent.CompletableFuture<Boolean> concurrent = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> ctx.begin("u1", "auth1", "client/chat", pt2, selModel, deleted::add).reuse == null);
        check(concurrent.get(3, java.util.concurrent.TimeUnit.SECONDS), "a concurrent turn cannot acquire the in-flight id");
        JSONObject up2 = DoubaoWorkProtocol.upstreamBody("7338286299411103781", pt2, selModel, new JSONArray(), r2);
        check(!up2.getJSONObject("option").getBoolean("need_create_conversation")
                        && "500001".equals(up2.getJSONObject("client_meta").getString("conversation_id"))
                        && up2.getJSONObject("client_meta").getInt("last_message_index") == 2,
                "reused upstreamBody sets conversation_id / need_create_conversation=false / last_message_index");
        String deltaText2 = up2.getJSONArray("messages").getJSONObject(0).getJSONArray("content_block")
                .getJSONObject(0).getJSONObject("content").getJSONObject("text_block").getString("text");
        check("第二问".equals(deltaText2), "reused turn 2 sends only delta text: " + deltaText2);
        turn2.finish("500001", true, new JSONObject().put("role", "assistant").put("content", "第二答"));
        check(ctx.begin("u1", "auth1", "client/chat", pt2, selModel, deleted::add).reuse == null, "prior prefix starts a fresh branch");

        JSONObject t3Req = new JSONObject().put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "第一问"))
                        .put(new JSONObject().put("role", "assistant").put("content", "第一答"))
                        .put(new JSONObject().put("role", "user").put("content", "第二问"))
                        .put(new JSONObject().put("role", "assistant").put("content", "第二答"))
                        .put(new JSONObject().put("role", "user").put("content", "第三问")));
        DoubaoWorkProtocol.Prepared pt3 = DoubaoWorkProtocol.prepareRequest(t3Req, "deepseek-v4-1-flash");
        DoubaoWorkContext.Turn turn3 = ctx.begin("u1", "auth1", "client/chat", pt3, selModel, deleted::add);
        DoubaoWorkContext.Reuse r3 = turn3.reuse;
        check(r3 != null && "500001".equals(r3.conversationId) && r3.messageIndex == 4 && r3.deltaStartIndex == 4,
                "turn 3 consecutively hits turn 2 conversation");

        turn3.finish(null, false, null);
        turn3.finish(null, false, null);
        check("500001".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "failed turn without ACK deletes the claimed id");

        // 两条并行工具结果都保留，并按完整工具调用历史匹配。
        JSONObject parallelToolTurn2 = new JSONObject(toolReq.toString())
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "北京天气"))
                        .put(new JSONObject().put("role", "assistant").put("content", "调用两个工具")
                                .put("tool_calls", new JSONArray()
                                        .put(new JSONObject().put("id", "c1").put("type", "function").put("function", new JSONObject().put("name", "get_weather").put("arguments", "{\"city\":\"北京\"}")))
                                        .put(new JSONObject().put("id", "c2").put("type", "function").put("function", new JSONObject().put("name", "get_weather").put("arguments", "{\"city\":\"上海\"}")))))
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "晴20度"))
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "c2").put("content", "雨18度")));
        DoubaoWorkProtocol.Prepared pParallel = DoubaoWorkProtocol.prepareRequest(parallelToolTurn2, "deepseek-v4-1-flash");
        JSONObject assistant = pParallel.conversation.get(1);
        ctx.begin("u1", "auth1", "client/chat", p3, selModel, deleted::add).finish("500002", true, assistant);
        JSONObject changedToolTurn = new JSONObject(parallelToolTurn2.toString());
        changedToolTurn.getJSONArray("messages").getJSONObject(1).getJSONArray("tool_calls").getJSONObject(0)
                .getJSONObject("function").put("arguments", "{}");
        DoubaoWorkProtocol.Prepared changedTools = DoubaoWorkProtocol.prepareRequest(changedToolTurn, pParallel.model);
        check(ctx.begin("u1", "auth1", "client/chat", changedTools, selModel, deleted::add).reuse == null,
                "same number of tool calls with changed arguments is a different history");
        DoubaoWorkContext.Turn parallel = ctx.begin("u1", "auth1", "client/chat", pParallel, selModel, deleted::add);
        DoubaoWorkContext.Reuse rParallel = parallel.reuse;
        check(rParallel != null && "500002".equals(rParallel.conversationId) && rParallel.deltaStartIndex == 2,
                "parallel tool turn hits conversation reuse");
        String deltaParallel = DoubaoWorkProtocol.buildDelta(pParallel, rParallel.deltaStartIndex);
        check(deltaParallel.contains("晴20度") && deltaParallel.contains("雨18度") && deltaParallel.contains("get_weather"),
                "parallel tool delta preserves BOTH tool results and tools schema");

        parallel.finish(null, false, null);
        check("500002".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "in-flight tool context deleted on failure");

        JSONObject answer = new JSONObject().put("role", "assistant").put("content", "第一答");
        ctx.begin("u1", "auth1", "client/chat", pt1, selModel, deleted::add).finish("500003", true, answer);
        ctx.begin("u1", "auth1", "client/chat", pt1, selModel, deleted::add).finish("500004", true, answer);
        check("500003".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "same-key replacement cleans the old conversation");
        ctx.begin("u1", "auth1", "client/other", pt1, selModel, deleted::add).finish("500005", true, answer);
        ctx.begin("u1", "auth1", "client/third", pt1, selModel, deleted::add).finish("500006", true, answer);
        check("500004".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "per-account LRU cleans the oldest conversation");
        clock.set(DoubaoWorkContext.TTL_MS);
        check(ctx.begin("u1", "auth1", "client/other", pt2, selModel, deleted::add).reuse == null, "2h idle TTL expires at the boundary");
        check("500005".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS))
                && "500006".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "expired sessions are queued for cleanup");
        DoubaoWorkContext.Turn retiring = ctx.begin("u1", "auth1", "client/chat", pt1, selModel, deleted::add);
        ctx.clearAccount("u1");
        retiring.finish("500007", true, answer);
        check("500007".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS)), "account clear fences an in-flight completion");

        DoubaoWorkContext defaultLimit = new DoubaoWorkContext();
        for (int i = 0; i < 33; i++) {
            defaultLimit.begin("u1", "auth1", "client/chat-" + i, pt1, selModel, deleted::add)
                    .finish(Integer.toString(600000 + i), true, answer);
        }
        check("600000".equals(deleted.poll(3, java.util.concurrent.TimeUnit.SECONDS))
                && defaultLimit.begin("u1", "auth1", "client/chat-0", pt2, selModel, deleted::add).reuse == null,
                "33rd idle session evicts the oldest from the default cache");
        for (int i = 1; i < 33; i++) {
            DoubaoWorkContext.Reuse retained = defaultLimit.begin("u1", "auth1", "client/chat-" + i,
                    pt2, selModel, deleted::add).reuse;
            check(retained != null && Integer.toString(600000 + i).equals(retained.conversationId),
                    "default cache retains the 32 newest idle sessions");
        }

        // 6. Compaction triggers above SAFE_CHARS
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 15000; i++) big.append("abcdefghij1234567890");
        JSONObject bigReq = new JSONObject().put("model", "deepseek-v4-1-flash")
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "sys"))
                        .put(new JSONObject().put("role", "user").put("content", big.toString())));
        DoubaoWorkProtocol.Prepared compacted = DoubaoWorkProtocol.prepareRequest(bigReq, "deepseek-v4-1-flash");
        check(compacted.promptTruncated && compacted.prompt.length() <= DoubaoWorkProtocol.MAX_CHARS, "oversized request compacted safely");

        // 7. Usage with real context_window_usage vs estimated + cached_tokens on reused delta
        JSONObject reported = new JSONObject().put("system_prompt", 4800).put("messages", 1200).put("tools", 300);
        JSONObject usage = DoubaoWorkProtocol.buildUsage(p1, "你好hello", reported);
        check(usage.getInt("prompt_tokens") == 6300 && usage.getInt("completion_tokens") > 0, "real context_window_usage applied");
        check(usage.getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 0, "fresh request cached_tokens=0");
        JSONObject cachedUsage = DoubaoWorkProtocol.buildUsage(p2, "3", reported, 3);
        check(cachedUsage.getJSONObject("prompt_tokens_details").getInt("cached_tokens") > 0,
                "reused delta estimates positive cached_tokens");
    }

    private static void testImageSniffAndSigning() throws Exception {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        DoubaoWorkImage.ImageInfo info = DoubaoWorkImage.sniff(png);
        check(info != null && "image/png".equals(info.mime) && "png".equals(info.format), "PNG sniff");
        String dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
        byte[] loaded = DoubaoWorkImage.readImageBytes(dataUrl, null);
        check(loaded.length == png.length, "data URL loaded");
        check("imagex.bytedanceapi.com".equals(DoubaoWorkImage.trustedUploadHost("imagex.bytedanceapi.com", false)), "ImageX host approved");
        for (String region : new String[]{"hl", "lf", "lq", "x-hl", "x-lf", "x-lq"}) {
            String host = "tos-d-" + region + ".bytedancevod.com";
            check(host.equals(DoubaoWorkImage.trustedUploadHost(host, true)), "official TOS rotation accepted");
        }
        for (String host : new String[]{"unrelated.example", "localhost", "127.0.0.1", "imagex.bytedanceapi.com:443",
                "tos-d-lf.bytedancevod.com.example", "tos-d-lf.bytedancevod.com@unrelated.example", "other.bytedancevod.com"}) {
            try { DoubaoWorkImage.trustedUploadHost(host, true); throw new AssertionError("unexpected upload host acceptance"); }
            catch (DoubaoWorkAuth.Failure expected) { check("image_upload_failed".equals(expected.code), "untrusted upload host rejected"); }
        }
        for (String address : new String[]{"127.0.0.1", "192.168.10.1", "169.254.1.1", "100.64.1.1", "::1", "fc00::1"}) {
            try {
                DoubaoWorkImageSource.requirePublicAnswers(java.util.Arrays.asList(java.net.InetAddress.getByName("8.8.8.8"), java.net.InetAddress.getByName(address)));
                throw new AssertionError("unexpected non-public DNS acceptance");
            } catch (java.net.UnknownHostException expected) { check(true, "mixed DNS answer rejected"); }
        }
        okhttp3.HttpUrl origin = okhttp3.HttpUrl.get("https://example.org/image.png");
        check(DoubaoWorkImageSource.validateUrl(origin).isHttps(), "ordinary public HTTPS URL accepted");
        check("/new.png".equals(DoubaoWorkImageSource.resolveRedirect(origin, "/new.png").encodedPath()), "ordinary relative HTTPS redirect accepted");
        for (String location : new String[]{"http://example.org/image.png", "https://127.0.0.1/image.png", "https://user@example.org/image.png"}) {
            try { DoubaoWorkImageSource.resolveRedirect(origin, location); throw new AssertionError("unexpected redirect acceptance"); }
            catch (DoubaoWorkAuth.Failure expected) { check("unsafe_image_url".equals(expected.code), "unsafe redirect rejected"); }
        }
        try {
            DoubaoWorkImage.readImageBytes("http://127.0.0.1/image.png", null);
            throw new AssertionError("unexpected local image acceptance");
        } catch (DoubaoWorkAuth.Failure expected) { check("unsafe_image_url".equals(expected.code), "local source rejected before download"); }

        Map<String, String> q = new LinkedHashMap<>();
        q.put("Action", "ApplyImageUpload");
        q.put("Version", "2018-08-01");
        q.put("ServiceId", "svc");
        Map<String, String> h = DoubaoWorkImage.signS3V4("AKTEST", "SKTEST", "STOKEN",
                "GET", "imagex.bytedanceapi.com", "/", q, new byte[0], 1700000000000L);
        check(h.get("Authorization").startsWith("AWS4-HMAC-SHA256 Credential=AKTEST/"), "AWS4 header formatted");
        check("STOKEN".equals(h.get("x-amz-security-token")), "security token attached");
        check(DoubaoWorkImage.crc32Hex(png).length() == 8, "CRC32 8 hex chars");
    }

    private static void testCookieAuthErrorsAndAllowance() throws Exception {
        String norm = DoubaoWorkAuth.normalizeCookieHeader("Cookie: sessionid=abc123; ttwid=xyz; device_id=987654321");
        check(norm.contains("sessionid=abc123") && norm.contains("ttwid=xyz"), "cookie normalized");
        JSONObject info = DoubaoWorkAuth.clientInfoFromCookie(norm);
        check("987654321".equals(info.optString("deviceId")) && "xyz".equals(info.optString("ttwid")), "client info extracted");

        boolean missingRejected = false;
        try { DoubaoWorkAuth.normalizeCookieHeader("ttwid=only_this"); }
        catch (DoubaoWorkAuth.Failure f) { missingRejected = f.status == 400 && "invalid_cookie".equals(f.code); }
        check(missingRejected, "cookie without sessionid rejected");

        DoubaoWorkAuth.Failure f401 = DoubaoWorkAuth.mapUpstreamError(new JSONObject().put("code", 710012001L).put("msg", "expired"), 200);
        check(f401.status == 401 && f401.signInExpired, "710012001 -> 401");
        DoubaoWorkAuth.Failure fCap = DoubaoWorkAuth.mapUpstreamError(new JSONObject().put("code", 710022004L).put("msg", "verify"), 200);
        check(fCap.status == 403 && fCap.captchaRequired, "710022004 -> 403 captcha");
        DoubaoWorkAuth.Failure fRateCap = DoubaoWorkAuth.mapUpstreamError(new JSONObject().put("code", 710012004L)
                .put("extra", new JSONObject().put("decision", "{\"subtype\":\"captcha\"}")), 200);
        check(fRateCap.captchaRequired && "captcha_required".equals(fRateCap.code), "710012004 + decision -> captcha");
        DoubaoWorkAuth.Failure fCheckin = DoubaoWorkAuth.mapUpstreamError(new JSONObject().put("code", 710010702L).put("msg", "rejected"), 200);
        check(fCheckin.status == 403 && "checkin_rejected".equals(fCheckin.code) && fCheckin.getMessage().contains("豆包电脑版"),
                "710010702 -> 403 checkin_rejected with desktop hint");

        JSONObject summary = new JSONObject().put("window_limit_section", new JSONObject()
                .put("window_limit_groups", new JSONArray().put(new JSONObject()
                        .put("feature_group_name", "对话")
                        .put("window_limits", new JSONArray().put(new JSONObject()
                                .put("window_type", "cycle")
                                .put("used_amount", 100)
                                .put("total_amount", 1000)
                                .put("end_time", 1800000000L))))));
        JSONObject ckDetail = new JSONObject().put("tasks", new JSONArray().put(new JSONObject()
                .put("campaign_code", "daily_signin").put("task_status", 2)
                .put("daily_checkin", new JSONObject().put("checked_in_today", false).put("continuous_days", 3)
                        .put("reward", new JSONObject().put("reward_amount", 200)))));
        JSONObject allowance = DoubaoWorkAuth.normalizeAllowance(null, summary, null, ckDetail, 1700000000000L);
        check(allowance.getDouble("remaining") == 900.0 && allowance.getDouble("total") == 1000.0, "allowance credits computed");
        check(allowance.getJSONArray("windows").length() == 2, "subscription + readonly checkin windows");
    }

    private static void testStreamDecoderModes() throws Exception {
        String sse = "event: SSE_ACK\n"
                + "data: {\"ack_client_meta\":{\"conversation_id\":\"778899\"}}\n\n"
                + "event: STREAM_CHUNK\n"
                + "data: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"r1\",\"block_type\":10040,\"content\":{\"text_block\":{\"text\":\"思考中\"}}}]}}]}\n\n"
                + "event: STREAM_CHUNK\n"
                + "data: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"t1\",\"block_type\":10000,\"content\":{\"text_block\":{\"text\":\"你好\"}}}]}}]}\n\n"
                + "event: CHUNK_DELTA\n"
                + "data: {\"text\":\"，豆包\"}\n\n"
                + "event: STREAM_CHUNK\n"
                + "data: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":50,\"patch_value\":{\"ext\":{\"context_window_usage\":\"{\\\"system_prompt\\\":1000,\\\"messages\\\":200}\"}}} ]}\n\n"
                + "event: SSE_REPLY_END\n"
                + "data: {\"end_type\":3}\n\n";

        DoubaoWorkProtocol.Prepared p = DoubaoWorkProtocol.prepareRequest(
                new JSONObject().put("model", "deepseek-v4-1-flash")
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))),
                "deepseek-v4-1-flash");
        final String[] capturedCid = {""};
        try (DoubaoWorkStream stream = new DoubaoWorkStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)), p, "doubao-work/deepseek-v4-1-flash",
                null, null, (cid, cap) -> capturedCid[0] = cid)) {
            JSONObject agg = stream.aggregate();
            JSONObject msg = agg.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
            check("你好，豆包".equals(msg.getString("content")), "content aggregated");
            check("思考中".equals(msg.getString("reasoning_content")), "reasoning aggregated");
            check(agg.getJSONObject("usage").getInt("prompt_tokens") == 1200, "patch_object=50 real usage");
        }
        check("778899".equals(capturedCid[0]), "SSE_ACK conversation_id captured for cleanup");

        String scopedSse = sse.replace("\"conversation_id\":\"778899\"",
                "\"conversation_id\":\"778899\",\"local_conversation_id\":\"local_this\"");
        for (boolean consume : new boolean[]{false, true}) {
            int[] hooks = {0};
            DoubaoWorkStream stream = new DoubaoWorkStream(
                    new ByteArrayInputStream(scopedSse.getBytes(StandardCharsets.UTF_8)), p, p.model,
                    null, null, (cid, complete, captcha, assistant) -> {
                        if ("778899".equals(cid) && complete == consume && (assistant != null) == consume) hooks[0]++;
                    }, -1, "local_this", "778899");
            try (DoubaoWorkStream closable = stream) {
                if (consume) closable.aggregate();
                else closable.prime();
            }
            stream.close();
            check(hooks[0] == 1, "close publishes owned completion once and only for a drained reply");
        }
        try (DoubaoWorkStream stream = new DoubaoWorkStream(
                new ByteArrayInputStream(scopedSse.getBytes(StandardCharsets.UTF_8)), p, p.model,
                null, null, (cid, complete, captcha, assistant) -> capturedCid[0] = cid,
                -1, "local_other", null)) {
            try {
                stream.prime();
                throw new AssertionError("mismatched ACK must fail before returning output");
            } catch (DoubaoWorkAuth.Failure failure) {
                check("conversation_ownership_error".equals(failure.code), "ownership failure is explicit");
            }
        }
        check(capturedCid[0].isEmpty(), "mismatched ACK is never published for remote cleanup");
        try (DoubaoWorkStream stream = new DoubaoWorkStream(
                new ByteArrayInputStream(scopedSse.getBytes(StandardCharsets.UTF_8)), p, p.model,
                null, null, (cid, complete, captcha, assistant) -> capturedCid[0] = complete ? cid : "",
                -1, "local_next", "778899")) {
            check(stream.aggregate().toString().contains("你好，豆包"), "reuse accepts the initial local ID");
        }
        check("778899".equals(capturedCid[0]), "only the reused remote ID is published");
        for (String invalidAck : new String[]{scopedSse.replace("778899", "778888"),
                scopedSse.replace("local_this", "")}) {
            try (DoubaoWorkStream stream = new DoubaoWorkStream(
                    new ByteArrayInputStream(invalidAck.getBytes(StandardCharsets.UTF_8)), p, p.model,
                    null, null, (cid, complete, captcha, assistant) -> capturedCid[0] = cid,
                    -1, "local_this", "778899")) {
                try {
                    stream.prime();
                    throw new AssertionError("reuse ACK without a valid owned ID pair must fail");
                } catch (DoubaoWorkAuth.Failure failure) {
                    check("conversation_ownership_error".equals(failure.code), "wrong reuse ACK rejected");
                }
            }
            check(capturedCid[0].isEmpty(), "wrong reuse ACK cannot publish a remote cleanup ID");
        }
    }

    private static void testCleanupQueueBound() throws Exception {
        java.util.concurrent.CountDownLatch running = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch drained = new java.util.concurrent.CountDownLatch(32);
        java.util.concurrent.atomic.AtomicInteger overflow = new java.util.concurrent.atomic.AtomicInteger();
        DoubaoWorkContext.enqueueCleanup(() -> {
            running.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            check(running.await(3, java.util.concurrent.TimeUnit.SECONDS), "cleanup worker started");
            for (int i = 0; i < 32; i++) DoubaoWorkContext.enqueueCleanup(drained::countDown);
            for (int i = 0; i < 8; i++) DoubaoWorkContext.enqueueCleanup(overflow::incrementAndGet);
        } finally {
            release.countDown();
        }
        check(drained.await(3, java.util.concurrent.TimeUnit.SECONDS), "all 32 queued jobs executed");
        java.util.concurrent.CountDownLatch barrier = new java.util.concurrent.CountDownLatch(1);
        DoubaoWorkContext.enqueueCleanup(barrier::countDown);
        check(barrier.await(3, java.util.concurrent.TimeUnit.SECONDS) && overflow.get() == 0,
                "saturation drops excess cleanup without running it on the caller");
    }

    private static void testRegistryIntegration() throws Exception {
        check(ProviderEndpointProbe.supports("doubao-work"), "endpoint probe supports doubao-work");
        check("doubao-work".equals(AccountTransferCodec.canonicalProvider("magpie-doubao-work-auth")), "canonical alias");
        check("doubao-work".equals(AccountTransferCodec.canonicalProvider("doubao")), "doubao alias");

        JSONObject meta = ModelBillingMetadata.normalize("doubao-work", new JSONObject().put("doubaoRate", 0.01));
        check(meta.has("billing") && Math.abs(meta.getDouble("multiplier") - 0.01) < 1e-6, "ModelBillingMetadata supports doubao-work");

        JSONObject cfg = new JSONObject()
                .put("server", new JSONObject().put("port", 3425))
                .put("providers", new JSONArray().put(new JSONObject()
                        .put("id", "doubao-work").put("name", "豆包工作").put("protocol", "doubao-work")
                        .put("enabled", true)
                        .put("models", new JSONArray().put("deepseek-v4-1-flash"))
                        .put("accounts", new JSONArray().put(new JSONObject()
                                .put("id", "acc_1").put("enabled", true).put("cookie", "sessionid=abc").put("token", "sessionid=abc")))));
        BackupConfigSchema.validate(cfg);
        JSONObject access = GatewayAccessCatalog.build(cfg, System.currentTimeMillis(), null);
        check(access.getJSONArray("models").length() == 1
                && "doubao-work/deepseek-v4-1-flash".equals(access.getJSONArray("models").getJSONObject(0).getString("id")),
                "GatewayAccessCatalog exposes doubao-work model");
    }
}
