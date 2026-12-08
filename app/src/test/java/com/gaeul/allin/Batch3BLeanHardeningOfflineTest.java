package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Comprehensive offline & loopback synthetic-upstream regression suite for Batch 3 Plan B
 * (mobile-lean hardening across WorkBuddy, ZCode, Trae CN, and Qoder CN).
 */
public final class Batch3BLeanHardeningOfflineTest {
    private static int checks;

    private static void ok(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAILED [" + checks + "]: " + msg);
    }

    private static void testWB1SurrogatePattern() throws Exception {
        JSONObject req = new JSONObject()
                .put("model", "deepseek-v4.1-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")))
                .put("tools", new JSONArray().put(new JSONObject()
                        .put("type", "function")
                        .put("function", new JSONObject()
                                .put("name", "search_code")
                                .put("parameters", new JSONObject()
                                        .put("type", "object")
                                        .put("properties", new JSONObject()
                                                .put("text", new JSONObject().put("type", "string").put("pattern", "^[^\\uD800-\\uDFFF]*$"))
                                                .put("slug", new JSONObject().put("type", "string").put("pattern", "^[a-z0-9-]+$"))
                                                .put("nul", new JSONObject().put("type", "string").put("pattern", "a\\0b")))))));
        WorkBuddyChatPolicy.Prepared prepared = WorkBuddyChatPolicy.prepare(req, null);
        JSONObject props = prepared.body().getJSONArray("tools").getJSONObject(0)
                .getJSONObject("function").getJSONObject("parameters").getJSONObject("properties");
        ok(!props.getJSONObject("text").has("pattern"), "WB-1 removes exact surrogate regex pattern");
        ok("^[a-z0-9-]+$".equals(props.getJSONObject("slug").optString("pattern")), "WB-1 preserves normal regex pattern");
        ok("a\\u0000b".equals(props.getJSONObject("nul").optString("pattern")), "WB-1 retains NUL escape behavior");
    }

    private static void testWB2AfterToolsUnit() throws Exception {
        ok(WorkBuddyRefusalPolicy.isAfterToolsRefusal(400, "{\"code\":11153,\"message\":\"bad\"}"), "WB-2 matches numeric 11153");
        ok(WorkBuddyRefusalPolicy.isAfterToolsRefusal(400, "{\"code\":\"11153\"}"), "WB-2 matches string 11153");
        ok(WorkBuddyRefusalPolicy.isAfterToolsRefusal(400, "the conversation must end with a user message"), "WB-2 matches phrase");
        ok(!WorkBuddyRefusalPolicy.isAfterToolsRefusal(500, "{\"code\":11153}"), "WB-2 rejects non-400");
        ok(!WorkBuddyRefusalPolicy.isAfterToolsRefusal(400, "{\"code\":111530}"), "WB-2 rejects prefix collision 111530");

        JSONObject body = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "user").put("content", "q1"))
                .put(new JSONObject().put("role", "assistant").put("content", ""))
                .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "res"))
                .put(new JSONObject().put("role", "user").put("content", "keep exact user text"))
                .put(new JSONObject().put("role", "user").put("content", "second user text")));
        JSONObject fixed = WorkBuddyRefusalPolicy.replyAfterTools(body);
        ok(fixed != null, "WB-2 inserts assistant between tool and trailing users");
        JSONArray msgs = fixed.getJSONArray("messages");
        ok(msgs.length() == 6, "WB-2 adds exactly one message");
        ok("tool".equals(msgs.getJSONObject(2).getString("role")), "WB-2 keeps tool at index 2");
        ok("assistant".equals(msgs.getJSONObject(3).getString("role")) && "".equals(msgs.getJSONObject(3).getString("content")),
                "WB-2 inserts empty assistant at index 3");
        ok("keep exact user text".equals(msgs.getJSONObject(4).getString("content")), "WB-2 never mutates user text");

        JSONObject noTool = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "assistant").put("content", "hi"))
                .put(new JSONObject().put("role", "user").put("content", "next")));
        ok(WorkBuddyRefusalPolicy.replyAfterTools(noTool) == null, "WB-2 skips chat without tool before user");

        WorkBuddyRefusalPolicy.AfterToolsMemory mem = new WorkBuddyRefusalPolicy.AfterToolsMemory();
        for (int i = 0; i < 80; i++) mem.remember("workbuddy-ai", "m-" + i);
        ok(mem.size() <= 64, "WB-2 AfterToolsMemory is strictly bounded to 64");
        ok(mem.remembered("workbuddy-ai", "m-79"), "WB-2 recent model remembered");
        ok(!mem.remembered("workbuddy-ai", "m-0"), "WB-2 oldest model evicted");
    }

    private static void testWB3ChatSignatureEvictionUnit() throws Exception {
        WorkBuddyChatSignatures store = new WorkBuddyChatSignatures(1024 * 1024);
        RequestContext ctx = new RequestContext("wb3-test", null, 30000);
        try {
            WorkBuddyChatSignatures.Tap tap = store.new Tap("scope-wb3", ctx);
            tap.event("{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"call_1\"}],\"reasoning_content\":\"think1\",\"extra_fields\":{\"reasoning_detail\":{\"content_signature\":\"sig_gw_1\"}}}}]}");
            tap.event("{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"delta\":{}}]}");
            tap.event("[DONE]");
            ok(store.size() == 1, "WB-3 cached signed tool turn");

            JSONObject body = new JSONObject().put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "assistant")
                            .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_1"))))
                    .put(new JSONObject().put("role", "assistant")
                            .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_client")))
                            .put("extra_fields", new JSONObject().put("reasoning_detail", new JSONObject().put("content_signature", "sig_client")))));
            java.util.Map<String, String> restored = store.restore("scope-wb3", body);
            ok(restored.size() == 1, "WB-3 restore reports only gateway-injected key");
            ok(body.getJSONArray("messages").getJSONObject(0).has("extra_fields"), "WB-3 injected extra_fields on call_1");

            // Same tool_call id on another assistant turn with distinct client signature must not be stripped
            body.getJSONArray("messages").put(new JSONObject().put("role", "assistant")
                    .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_1")))
                    .put("extra_fields", new JSONObject().put("reasoning_detail", new JSONObject().put("content_signature", "sig_client_same_id"))));

            JSONObject stripped = WorkBuddyChatSignatures.stripInjectedExtraFields("scope-wb3", body, restored);
            ok(stripped != null, "WB-3 stripInjectedExtraFields produced candidate");
            ok(!stripped.getJSONArray("messages").getJSONObject(0).has("extra_fields"), "WB-3 removed gateway-injected extra_fields");
            ok(stripped.getJSONArray("messages").getJSONObject(1).has("extra_fields"), "WB-3 preserved client-supplied extra_fields");
            ok("sig_client_same_id".equals(stripped.getJSONArray("messages").getJSONObject(2).getJSONObject("extra_fields").getJSONObject("reasoning_detail").getString("content_signature")),
                    "WB-3 preserved client-supplied extra_fields even with matching tool_call id");
            ok(WorkBuddyChatSignatures.stripInjectedExtraFields("scope-wb3", stripped, restored) == null,
                    "WB-3 returns null when nothing left to strip");

            ok(store.evict(restored.keySet()) == 1 && store.size() == 0 && store.totalChars() == 0L,
                    "WB-3 evict removes dirty cache entry and accounts totalChars");
        } finally {
            ctx.close();
        }
    }

    private static void testWB4CatalogAlikeAndPromotions() throws Exception {
        JSONObject data = new JSONObject()
                .put("agents", new JSONArray().put(new JSONObject()
                        .put("name", "cli")
                        .put("models", new JSONArray().put("deepseek-v4.1-flash-sg").put("deepseek-v4.1-flash"))))
                .put("models", new JSONArray()
                        .put(new JSONObject().put("id", "deepseek-v4.1-flash-sg").put("name", "Deepseek-V4.1-Flash"))
                        .put(new JSONObject().put("id", "deepseek-v4.1-flash").put("name", "Deepseek-V4.1-Flash")));
        JSONObject meta = new JSONObject();
        UpstreamCatalog.workbuddy(data, meta);
        ok("Deepseek-V4.1-Flash".equals(meta.getJSONObject("deepseek-v4.1-flash").getString("name")),
                "WB-4 common prefix base model keeps bare name even when -sg appears first");
        ok("Deepseek-V4.1-Flash (SG)".equals(meta.getJSONObject("deepseek-v4.1-flash-sg").getString("name")),
                "WB-4 variant receives (SG) suffix");

        long now = 1796535852000L; // 2026-12-06
        JSONArray promos = new JSONArray()
                .put(new JSONObject()
                        .put("kind", "discount")
                        .put("enabled", true)
                        .put("modelIds", new JSONArray().put("hy4-preview"))
                        .put("schedule", new JSONObject()
                                .put("validFrom", now - 86400_000L)
                                .put("validUntil", now + 86400_000L)
                                .put("daily", new JSONArray().put(new JSONObject().put("start", "23:00").put("end", "08:00"))))
                        .put("discount", new JSONObject().put("discountedCredits", "0.00x")))
                .put(new JSONObject()
                        .put("kind", "discount")
                        .put("enabled", true)
                        .put("modelIds", new JSONArray().put("step-5-preview"))
                        .put("schedule", new JSONObject()
                                .put("validFrom", now - 86400_000L)
                                .put("validUntil", now + 86400_000L))
                        .put("discount", new JSONObject().put("discountedCredits", "0.00x")));

        JSONObject nightInfo = new JSONObject().put("credits", "x0.00");
        UpstreamCatalog.applyWorkBuddyPricing("workbuddy", "hy4-preview", nightInfo, promos, now);
        ok(!nightInfo.optBoolean("free", true) && !nightInfo.has("multiplier"),
                "WB-4 time-windowed daily night free never marks all-day free");

        JSONObject allDayFree = new JSONObject().put("credits", "x1.50");
        UpstreamCatalog.applyWorkBuddyPricing("workbuddy", "step-5-preview", allDayFree, promos, now);
        ok(allDayFree.optBoolean("free", false) && allDayFree.optDouble("multiplier", -1) == 0d
                && Math.abs(allDayFree.optDouble("rateWas", -1) - 1.5d) < 0.001,
                "WB-4 whole-day free promo sets free=true, multiplier=0, rateWas=1.5");

        JSONObject glmAi = new JSONObject().put("credits", "x0.50");
        UpstreamCatalog.applyWorkBuddyPricing("workbuddy-ai", "glm-5.3", glmAi, promos, now);
        ok(glmAi.has("supportsImages") && !glmAi.optBoolean("supportsImages", true),
                "WB-4 workbuddy-ai ^glm- marks supportsImages=false metadata");

        JSONObject glmCn = new JSONObject().put("credits", "x0.50");
        UpstreamCatalog.applyWorkBuddyPricing("workbuddy", "glm-5.3", glmCn, promos, now);
        ok(!glmCn.has("supportsImages"), "WB-4 domestic workbuddy glm- does not set workbuddy-ai supportsImages override");

        // A-006: verify ModelBillingMetadata.normalize preserves WorkBuddy daily & whole-day discount across catalog normalization and second snapshot pass
        JSONObject normNight = ModelBillingMetadata.normalize("workbuddy", nightInfo);
        ok(normNight != null && normNight.has("free") && !normNight.getBoolean("free") && !normNight.has("billing"),
                "WB-4 ModelBillingMetadata preserves daily promo non-all-day-free semantics: " + normNight);
        JSONObject normNight2 = ModelBillingMetadata.normalize("workbuddy", normNight);
        ok(normNight2 != null && !normNight2.optBoolean("free", true) && !normNight2.has("billing"),
                "WB-4 daily promo survives second normalize pass");

        JSONObject normAllDay = ModelBillingMetadata.normalize("workbuddy", allDayFree);
        ok(normAllDay != null && normAllDay.optBoolean("free", false) && normAllDay.optDouble("multiplier", -1) == 0d
                        && normAllDay.has("billing") && normAllDay.getJSONObject("billing").optDouble("value", -1) == 0d
                        && Math.abs(normAllDay.getJSONObject("billing").optDouble("original", -1) - 1.5d) < 0.001,
                "WB-4 ModelBillingMetadata preserves whole-day promo discount and original rate: " + normAllDay);
        JSONObject normAllDay2 = ModelBillingMetadata.normalize("workbuddy", normAllDay);
        ok(normAllDay2 != null && normAllDay2.optBoolean("free", false)
                        && normAllDay2.getJSONObject("billing").optDouble("value", -1) == 0d
                        && Math.abs(normAllDay2.getJSONObject("billing").optDouble("original", -1) - 1.5d) < 0.001,
                "WB-4 whole-day promo survives second normalize pass");
    }

    private static void testZC1EmbeddedQuotaAndCooldown() throws Exception {
        ok("1005".equals(ZCodeGift.embeddedQuotaCode("{\"code\":1005,\"msg\":\"quota\"}")), "ZC-1 detects top-level 1005");
        ok("1113".equals(ZCodeGift.embeddedQuotaCode("{\"error\":{\"code\":\"1113\",\"message\":\"no balance\"}}")), "ZC-1 detects nested 1113");
        ok(ZCodeGift.embeddedQuotaCode("{\"code\":1005,\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}") == null,
                "ZC-1 ignores response with content");
        ok(ZCodeGift.embeddedQuotaCode("{\"code\":1005,\"usage\":{\"input_tokens\":1}}") == null,
                "ZC-1 ignores response with usage");
        ok(ZCodeGift.embeddedQuotaCode("{\"code\":200}") == null, "ZC-1 ignores non-quota code");

        final AtomicInteger calls = new AtomicInteger();
        NanoHTTPD fixture = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) {
                int n = calls.incrementAndGet();
                Map<String, String> files = new HashMap<>();
                try { session.parseBody(files); } catch (Exception ignored) {}
                String post = files.getOrDefault("postData", "");
                if (post.contains("glm-exhausted")) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"code\":1005,\"msg\":\"daily limit\"}");
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                        "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"ok-" + n + "\"}],\"stop_reason\":\"end_turn\"}");
            }
        };
        fixture.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        ZCodeGift.resetCooldownForTests();
        ZCodeGift.resetBusyForTests();
        ZCodeGift.setFixtureBase("http://127.0.0.1:" + fixture.getListeningPort());
        try {
            JSONObject body = new JSONObject().put("model", "glm-exhausted").put("max_tokens", 32)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
            ZCodeGift.Stream first = ZCodeGift.openStream("jwt-zc1", "dev-zc1", "zai", "glm-exhausted", body, "s1", 5000, false);
            ok(first.status == 429 && "1005".equals(first.businessCode) && "60".equals(first.retryAfter),
                    "ZC-1 converts HTTP 200 JSON 1005 into HTTP 429 with 60s Retry-After; got " + first.status);
            ok(calls.get() == 1, "ZC-1 first call hit upstream once");

            ZCodeGift.Stream second = ZCodeGift.openStream("jwt-zc1", "dev-zc1", "zai", "glm-exhausted", body, "s1", 5000, false);
            ok(second.status == 429 && second.held && "local_cooldown".equals(second.source),
                    "ZC-1 second call for same (account,model) blocked locally with 429");
            ok(calls.get() == 1, "ZC-1 cooled model never re-hits upstream");

            JSONObject otherBody = new JSONObject().put("model", "glm-healthy").put("max_tokens", 32)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
            ZCodeGift.Stream other = ZCodeGift.openStream("jwt-zc1", "dev-zc1", "zai", "glm-healthy", otherBody, "s1", 5000, false);
            try {
                ok(other.status == 200, "ZC-1 cooldown is model-scoped and does not block other models; got " + other.status);
                ok(calls.get() == 2, "ZC-1 other model reached upstream");
            } finally {
                if (other.is != null) other.is.close();
            }
        } finally {
            ZCodeGift.setFixtureBase(null);
            ZCodeGift.resetCooldownForTests();
            fixture.stop();
        }
    }

    private static void testQD1ContentFilter406() throws Exception {
        JSONObject f1 = QoderFailurePolicy.failure(406, "Session blocked, please clear context");
        ok(f1.getInt("status") == 400 && "request".equals(f1.getString("error_kind"))
                && "content_filter".equals(f1.optString("error_type")),
                "QD-1 HTTP 406 maps to status=400, error_kind=request, error_type=content_filter");

        JSONObject f2 = QoderFailurePolicy.failure(403, "{\"code\":406,\"message\":\"blocked\"}");
        ok(f2.getInt("status") == 400 && "request".equals(f2.getString("error_kind"))
                && "content_filter".equals(f2.optString("error_type")),
                "QD-1 Qoder code 406 maps to content_filter");

        JSONObject f3 = QoderFailurePolicy.failure(403, "{\"code\":416,\"message\":\"bad param\"}");
        ok(f3.getInt("status") == 400 && "".equals(f3.optString("error_type", "")),
                "QD-1 non-406 request codes stay plain request error");
    }

    private static void testQD2DedicatedPackagesAndSafeAllowance() throws Exception {
        long expMs = System.currentTimeMillis() + 86400_000L * 10L;
        JSONObject envelope = new JSONObject()
                .put("displayMode", "qoder")
                .put("qoderUsage", new JSONObject()
                        .put("userQuota", new JSONObject().put("total", 100).put("used", 100))
                        .put("dedicatedResourcePackages", new JSONArray()
                                .put(new JSONObject()
                                        .put("name", "act-20261206-1")
                                        .put("total", 500)
                                        .put("used", 120)
                                        .put("expiresAt", expMs)
                                        .put("displayLabels", new JSONArray().put(new JSONObject()
                                                .put("dimension", "title")
                                                .put("valueI18n", new JSONObject().put("zh_CN", "专项资源包 (SOTA)")))))
                                .put(new JSONObject()
                                        .put("name", "act-20261206-2")
                                        .put("total", 200)
                                        .put("remaining", 80)
                                        .put("displayLabels", new JSONArray().put(new JSONObject()
                                                .put("dimension", "title")
                                                .put("valueI18n", new JSONObject().put("zh_CN", "专项资源包 (SOTA)")))))));
        ok("100 / 100 credits".equals(QoderCredits.spent(envelope)),
                "QD-2 dedicatedResourcePackages never alters QoderCredits.spent()");

        JSONObject allowance = ProviderAllowance.fromQoder(envelope, System.currentTimeMillis());
        ok(allowance != null && allowance.getDouble("remaining") == 0d,
                "QD-2 dedicatedResourcePackages never inflates account remaining");
        JSONArray windows = allowance.getJSONArray("windows");
        ok(windows.length() == 3, "QD-2 appends dedicated packages as aside windows");
        JSONObject dw1 = windows.getJSONObject(1);
        JSONObject dw2 = windows.getJSONObject(2);
        ok("专项资源包 (SOTA)".equals(dw1.getString("name")) && dw1.optBoolean("aside", false)
                && dw1.getDouble("remaining") == 380d && dw1.getLong("runsOutAt") == expMs && dw1.getDouble("runsOut") == 380d,
                "QD-2 preserves Chinese title, aside=true, and runsOutAt/runsOut");
        ok("专项资源包 (SOTA) 2".equals(dw2.getString("name")) && dw2.optBoolean("aside", false),
                "QD-2 disambiguates duplicate dedicated package titles");

        Method safeAllowance = GatewayServer.class.getDeclaredMethod("safeAllowance", String.class, JSONObject.class);
        safeAllowance.setAccessible(true);
        JSONObject sanitized = (JSONObject) safeAllowance.invoke(null, "qoder_cn", allowance);
        ok(sanitized != null && sanitized.getJSONArray("windows").length() == 3,
                "QD-2 safeAllowance allows safe Chinese qoder_cn window names");

        JSONObject hostile = new JSONObject(allowance.toString());
        hostile.getJSONArray("windows").put(new JSONObject().put("name", "<script>alert(1)</script>").put("unit", "credits").put("remaining", 10).put("total", 10));
        hostile.getJSONArray("windows").put(new JSONObject().put("name", "my_secret_pool").put("unit", "credits").put("remaining", 10).put("total", 10));
        JSONObject sanitizedHostile = (JSONObject) safeAllowance.invoke(null, "qoder_cn", hostile);
        ok(sanitizedHostile.getJSONArray("windows").length() == 3,
                "QD-2 safeAllowance rejects HTML/secret qoder_cn window names");

        JSONObject nonQoder = new JSONObject()
                .put("kind", "allowance").put("scope", "account").put("unit", "credits")
                .put("windows", new JSONArray().put(new JSONObject().put("name", "中文包").put("unit", "credits").put("remaining", 10).put("total", 10)));
        JSONObject sanitizedNonQoder = (JSONObject) safeAllowance.invoke(null, "workbuddy", nonQoder);
        ok(sanitizedNonQoder == null || sanitizedNonQoder.getJSONArray("windows").length() == 0,
                "QD-2 non-qoder providers keep strict ASCII window name regex");

        JSONObject traeRaw = new JSONObject()
                .put("kind", "allowance").put("scope", "account").put("unit", "credits")
                .put("windows", new JSONArray().put(new JSONObject()
                        .put("name", "Credits").put("unit", "credits").put("used", 25.0)
                        .put("amount", 100.0).put("limit", 400.0).put("remaining", 300.0)
                        .put("resetsAt", "2026-12-31T00:00:00.000Z")
                        .put("runsOutAt", expMs).put("runsOut", 150.0)));
        JSONObject sanitizedTrae = (JSONObject) safeAllowance.invoke(null, "trae-cn", traeRaw);
        JSONObject tw = sanitizedTrae.getJSONArray("windows").getJSONObject(0);
        ok(tw.getLong("runsOutAt") == expMs && Math.abs(tw.getDouble("runsOut") - 150.0) < 0.001,
                "TR-2 safeAllowance preserves trae-cn runsOutAt/runsOut");
    }

    private static void testQD3aMultiCampaignOverlap() throws Exception {
        final long now = 1796535852000L;
        final JSONObject account = new JSONObject().put("deviceToken", "tok-qd3a");
        final JSONObject[] payloadRef = new JSONObject[1];
        GatewayServer.VendorConnectionFactory transport = url -> new HttpURLConnection(new URL(url)) {
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() {}
            @Override public int getResponseCode() { return 200; }
            @Override public InputStream getInputStream() {
                return new java.io.ByteArrayInputStream(payloadRef[0].toString().getBytes(StandardCharsets.UTF_8));
            }
        };

        JSONObject claimed = new JSONObject().put("actionType", "CLAIM_BENEFIT").put("campaignId", "old-act")
                .put("startAt", now - 60_000L).put("endAt", now + 60_000L).put("claimStatus", "CLAIMED");
        JSONObject claimable = new JSONObject().put("actionType", "CLAIM_BENEFIT").put("campaignId", "new-act")
                .put("startAt", now - 30_000L).put("endAt", now + 90_000L).put("claimStatus", "CLAIMABLE");
        JSONObject claimable2 = new JSONObject().put("actionType", "CLAIM_BENEFIT").put("campaignId", "new-act-2")
                .put("startAt", now - 30_000L).put("endAt", now + 90_000L).put("claimStatus", "CLAIMABLE");
        JSONObject claimed2 = new JSONObject().put("actionType", "CLAIM_BENEFIT").put("campaignId", "old-act-2")
                .put("startAt", now - 60_000L).put("endAt", now + 60_000L).put("claimStatus", "CLAIMED");

        payloadRef[0] = new JSONObject().put("campaigns", new JSONArray().put(claimed).put(claimable));
        JSONObject r1 = QoderCheckin.status(account, now, transport);
        ok("claimable".equals(r1.optString("outcome")) && "new-act".equals(r1.optString("campaignId")) && r1.optBoolean("claimPossible"),
                "QD-3a prefers unique CLAIMABLE when overlapping with CLAIMED");

        payloadRef[0] = new JSONObject().put("campaigns", new JSONArray().put(claimed).put(claimed2));
        JSONObject r2 = QoderCheckin.status(account, now, transport);
        ok("done".equals(r2.optString("outcome")) && !r2.optBoolean("claimPossible"),
                "QD-3a overlapping CLAIMED-only returns done without error");

        payloadRef[0] = new JSONObject().put("campaigns", new JSONArray().put(claimable).put(claimable2));
        JSONObject r3 = QoderCheckin.status(account, now, transport);
        ok("failed".equals(r3.optString("outcome")) && !r3.optBoolean("claimPossible"),
                "QD-3a two simultaneous CLAIMABLE campaigns still fail safely");
    }

    private static void testWB2AfterToolsGatewayE2E() throws Exception {
        JSONObject cfg = WorkBuddyCompatibilityGatewayHttpTest.config();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            JSONArray msgs = r.body.getJSONArray("messages");
            boolean hasAssistantBetween = false;
            for (int i = 1; i + 1 < msgs.length(); i++) {
                if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                        && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                        && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                    hasAssistantBetween = true;
                    break;
                }
            }
            if (!hasAssistantBetween) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"message\":\"the conversation must end with a user message\"}");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(cfg, u, false)) {
            JSONObject req = new JSONObject()
                    .put("model", "workbuddy/m")
                    .put("stream", false)
                    .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "user").put("content", "start"))
                            .put(new JSONObject().put("role", "assistant").put("content", "")
                                    .put("tool_calls", new JSONArray().put(new JSONObject()
                                            .put("id", "call_11153").put("type", "function")
                                            .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                            .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_11153").put("content", "pong"))
                            .put(new JSONObject().put("role", "user").put("content", "continue after tool")));
            DeepSeekHarnessGatewayHttpTest.Result first = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", req);
            ok(first.status == 200 && u.requests.size() == 2,
                    "WB-2 E2E retries once on explicit 400/11153 and succeeds; status=" + first.status + " sends=" + u.requests.size());
            DeepSeekHarnessGatewayHttpTest.Result second = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", req);
            ok(second.status == 200 && u.requests.size() == 3,
                    "WB-2 E2E remembers (provider,model) and succeeds in 1 send next time; status=" + second.status + " sends=" + u.requests.size());
        }
    }

    private static void testWB3ChatSignature11159GatewayE2E() throws Exception {
        JSONObject cfg = WorkBuddyCompatibilityGatewayHttpTest.config();
        String toolSse = "data: {\"id\":\"chatcmpl-sig\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"plan\",\"extra_fields\":{\"reasoning_detail\":{\"content_signature\":\"sig_dirty_11159\",\"text\":\"plan\"}},\"tool_calls\":[{\"index\":0,\"id\":\"call_sig_1\",\"type\":\"function\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-sig\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        final AtomicInteger sawInjected = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            if (n == 1) return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", toolSse);
            JSONArray msgs = r.body.getJSONArray("messages");
            boolean hasExtra = false;
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m != null && "assistant".equals(m.optString("role")) && m.has("extra_fields")) hasExtra = true;
            }
            if (hasExtra) {
                sawInjected.incrementAndGet();
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"internal_code\":11159,\"message\":\"thinking_signature_invalid\"}");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(cfg, u, false)) {
            JSONArray tools = new JSONArray().put(new JSONObject().put("type", "function")
                    .put("function", new JSONObject().put("name", "ping")
                            .put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject()))));
            JSONObject turn1 = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                    .put("tools", tools)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "call ping")));
            DeepSeekHarnessGatewayHttpTest.Result r1 = postWithSession(g.getListeningPort(), turn1, "sess-wb3-e2e");
            ok(r1.status == 200, "WB-3 E2E turn 1 caches signature; status=" + r1.status);

            JSONObject turn2 = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                    .put("tools", tools)
                    .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "user").put("content", "call ping"))
                            .put(new JSONObject().put("role", "assistant").put("content", "")
                                    .put("tool_calls", new JSONArray().put(new JSONObject()
                                            .put("id", "call_sig_1").put("type", "function")
                                            .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                            .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_sig_1").put("content", "ok")));
            DeepSeekHarnessGatewayHttpTest.Result r2 = postWithSession(g.getListeningPort(), turn2, "sess-wb3-e2e");
            ok(r2.status == 200 && sawInjected.get() == 1 && u.requests.size() == 3,
                    "WB-3 E2E injects cached extra_fields, then evicts & strips on 400/11159 and retries once; status="
                            + r2.status + " sawInjected=" + sawInjected.get() + " sends=" + u.requests.size());

            DeepSeekHarnessGatewayHttpTest.Result r3 = postWithSession(g.getListeningPort(), turn2, "sess-wb3-e2e");
            ok(r3.status == 200 && sawInjected.get() == 1 && u.requests.size() == 4,
                    "WB-3 E2E evicted dirty signature does not re-inject on next turn; sawInjected=" + sawInjected.get());
        }
    }

    private static DeepSeekHarnessGatewayHttpTest.Result postWithSession(int port, JSONObject body, String sessionId) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + "fixture-auth");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("X-Session-ID", sessionId);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (java.io.OutputStream out = conn.getOutputStream()) { out.write(bytes); }
        DeepSeekHarnessGatewayHttpTest.Result r = new DeepSeekHarnessGatewayHttpTest.Result();
        r.status = conn.getResponseCode();
        InputStream in = r.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (in != null) try (InputStream src = in) {
            byte[] buf = new byte[4096];
            for (int n; (n = src.read(buf)) != -1; ) bo.write(buf, 0, n);
        }
        r.body = bo.toString("UTF-8");
        conn.disconnect();
        return r;
    }

    private static void testQD1ContentFilter406GatewayE2E() throws Exception {
        final AtomicInteger hits = new AtomicInteger();
        NanoHTTPD qoderUpstream = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) {
                hits.incrementAndGet();
                return newFixedLengthResponse(Response.Status.NOT_ACCEPTABLE, "application/json",
                        "{\"message\":\"Session blocked, Please clear context try again\"}");
            }
        };
        qoderUpstream.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        JSONObject account = new JSONObject().put("id", "qd1-acc").put("token", "qd1-tok")
                .put("deviceToken", "qd1-dev").put("deviceChat", true)
                .put("uid", "qd1-uid").put("machineId", "qd1-machine")
                .put("expiresAt", System.currentTimeMillis() + 86400_000L);
        JSONObject qoder = new JSONObject().put("id", "qoder_cn").put("enabled", true).put("protocol", "qoder")
                .put("models", new JSONArray().put("fixture-model")).put("accounts", new JSONArray().put(account))
                .put("modelMeta", new JSONObject().put("fixture-model", new JSONObject()
                        .put("key", "fixture-model").put("source", "fixture")));
        JSONObject cfg = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("failover", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray().put(qoder));
        GatewayServer inner = RoutingSetupOfflineTest.server(cfg);
        java.nio.file.Path isolated = java.nio.file.Files.createTempDirectory("qd1-e2e-");
        UsageLedger.init(isolated.toFile());
        RoutingAuditOfflineTest.file(inner, isolated.resolve("config.json").toFile());
        java.lang.reflect.Field gf = GatewayServer.class.getDeclaredField("groupTurns");
        gf.setAccessible(true);
        gf.set(inner, new java.util.concurrent.ConcurrentHashMap<String, Integer>());
        inner.setQoderConnectionsForTests(url -> (HttpURLConnection) new URL("http://127.0.0.1:" + qoderUpstream.getListeningPort() + "/chat").openConnection(java.net.Proxy.NO_PROXY));
        NanoHTTPD gw = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) { return inner.serve(session); }
        };
        gw.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        try {
            JSONObject req = new JSONObject().put("model", "qoder_cn/fixture-model").put("stream", false)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
            DeepSeekHarnessGatewayHttpTest.Result res = postWithSession(gw.getListeningPort(), req, "sess-qd1");
            ok(res.status == 400 && hits.get() == 1,
                    "QD-1 E2E maps Qoder HTTP 406 to HTTP 400 without replay; status=" + res.status + " hits=" + hits.get() + " body=" + res.body);
            JSONObject err = new JSONObject(res.body).getJSONObject("error");
            ok("content_filter".equals(err.optString("type")) && err.optInt("code", -1) == 406,
                    "QD-1 E2E exposes type=content_filter and code=406; got " + err);
        } finally {
            inner.setQoderConnectionsForTests(null);
            gw.stop();
            qoderUpstream.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        testWB1SurrogatePattern();
        testWB2AfterToolsUnit();
        testWB2AfterToolsGatewayE2E();
        testWB3ChatSignatureEvictionUnit();
        testWB3ChatSignature11159GatewayE2E();
        testWB4CatalogAlikeAndPromotions();
        testZC1EmbeddedQuotaAndCooldown();
        testQD1ContentFilter406();
        testQD1ContentFilter406GatewayE2E();
        testQD2DedicatedPackagesAndSafeAllowance();
        testQD3aMultiCampaignOverlap();
        System.out.println("Batch3BLeanHardeningOfflineTest PASS: " + checks + " checks");
    }
}
