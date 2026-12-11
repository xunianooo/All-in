package com.gaeul.allin;

import com.gaeul.allin.json.*;
import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline & loopback HTTP regression suite for the 7 Raccoon (0.1.23) and Trae CN (0.2.65)
 * mobile-gateway upgrades.
 */
public final class RaccoonAndTraeParityOfflineTest {
    private static int checks;
    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static final long NOW = RaccoonAccountService.billTime("2026-11-14T10:00:00+08:00");

    private static void testRaccoonBillsV2AndFallback() throws Exception {
        check(RaccoonAccountService.billsV2Path("").equals("/api/web/points/v2/bills?type=income&paging.limit=100"), "v2 first page path");
        check(RaccoonAccountService.billsV2Path("abc/123+4=").startsWith("/api/web/points/v2/bills?type=income&paging.limit=100&cursor="), "v2 cursor path");
        check(RaccoonAccountService.billsPathAllowed(RaccoonAccountService.billsV2Path("abc/123+4=")), "encoded v2 cursor allowed");
        for (String bad : new String[]{"bad&evil=1", "bad?x=1", "bad#frag", "bad space", ""}) {
            if (!bad.isEmpty()) {
                boolean rejected = false;
                try { RaccoonAccountService.billsV2Path(bad); } catch (IllegalArgumentException expected) { rejected = true; }
                check(rejected, "invalid cursor rejected: " + bad);
            }
        }
        check(!RaccoonAccountService.billsPathAllowed("/api/web/points/v2/bills?type=income&paging.limit=100&cursor=ok&x=1"), "query injection blocked");
        check(!RaccoonAccountService.billsPathAllowed("/api/web/points/v2/bills?type=income&paging.limit=500"), "limit tampering blocked");

        // v2 primary with paging.next_cursor works and confirms today's grant
        List<String> paths = new ArrayList<>();
        RaccoonAccountService v2Nested = new RaccoonAccountService((m, p, d) -> {
            paths.add(p);
            if (!p.contains("cursor=")) {
                return new JSONObject().put("code", 0).put("data", new JSONObject()
                        .put("items", new JSONArray().put(new JSONObject().put("bill_id", "b1").put("created_at", "2026-11-13T09:00:00+08:00").put("biz_type", "daily_grant").put("points", 300)))
                        .put("paging", new JSONObject().put("next_cursor", "cur_2")));
            }
            return new JSONObject().put("code", 0).put("data", new JSONObject()
                    .put("items", new JSONArray().put(new JSONObject().put("bill_id", "b2").put("created_at", "2026-11-14T09:00:00+08:00").put("biz_type", "daily_grant").put("points", 300))));
        });
        JSONObject st = v2Nested.checkinStatus(NOW);
        check(st.getBoolean("verified") && st.getLong("credit") == 300 && paths.size() == 2 && paths.get(0).startsWith("/api/web/points/v2/bills?"), "v2 paging.next_cursor works: " + paths);

        String longCursor = String.join("", Collections.nCopies(256, "/"));
        check(RaccoonAccountService.billsPathAllowed(RaccoonAccountService.billsV2Path(longCursor)),
                "longest valid cursor survives encoding and path validation");
        paths.clear();
        RaccoonAccountService emptyFirstPage = new RaccoonAccountService((m, p, d) -> {
            paths.add(p);
            JSONObject page = new JSONObject().put("items", new JSONArray());
            if (paths.size() == 1) {
                page.put("next_cursor", longCursor);
            } else {
                page.getJSONArray("items").put(new JSONObject().put("bill_id", "later")
                        .put("created_at", "2026-11-14T09:00:00+08:00").put("biz_type", "daily_grant").put("points", 100));
            }
            return new JSONObject().put("code", 0).put("data", page);
        });
        st = emptyFirstPage.checkIn(NOW);
        check(st.optBoolean("verified") && st.optLong("credit") == 100 && paths.size() == 2
                        && paths.get(1).equals(RaccoonAccountService.billsV2Path(longCursor)),
                "empty page with a continuation is queried before deciding whether to claim");

        // v2 non-expired failure falls back to v1
        paths.clear();
        RaccoonAccountService fallbackV1 = new RaccoonAccountService((m, p, d) -> {
            paths.add(p);
            if (p.contains("/v2/bills")) throw new RaccoonAccountService.Failure("v2 404", false);
            return new JSONObject().put("code", 0).put("data", new JSONObject()
                    .put("items", new JSONArray().put(new JSONObject().put("bill_id", "b3").put("created_at", "2026-11-14T08:00:00+08:00").put("biz_type", "daily_grant").put("points", 300))));
        });
        st = fallbackV1.checkinStatus(NOW);
        check(st.getBoolean("verified") && paths.size() == 2 && paths.get(0).contains("/v2/bills") && paths.get(1).contains("/v1/bills"), "v2 failure falls back to v1: " + paths);

        // v2 expired 401/200001 stops immediately without falling back to v1
        paths.clear();
        RaccoonAccountService expiredV2 = new RaccoonAccountService((m, p, d) -> {
            paths.add(p);
            throw new RaccoonAccountService.Failure("expired", true);
        });
        boolean threwExpired = false;
        try { expiredV2.checkinStatus(NOW); } catch (RaccoonAccountService.Failure e) { threwExpired = e.expired; }
        check(threwExpired && paths.size() == 1, "expired v2 never falls back to v1");

        // v2 HTTP 403 followed by v1 network timeout must NOT bleed stale 403 into CheckinEvidence -> auth_required
        CheckinEvidence.begin();
        CheckinEvidence.prepare();
        try {
            RaccoonAccountService stale403 = new RaccoonAccountService((m, p, d) -> {
                if (p.contains("/v2/bills")) {
                    CheckinEvidence.reply(403, "");
                    throw new RaccoonAccountService.Failure("v2 403", false);
                }
                throw new SocketTimeoutException("v1 read timed out");
            });
            try {
                stale403.checkinStatus(NOW);
                throw new AssertionError("expected failure");
            } catch (IOException err) {
                JSONObject ev = CheckinEvidence.failure(err);
                check("failed".equals(ev.optString("outcome")) && ev.optInt("httpStatus") == 0,
                        "v2 403 + v1 timeout must classify as failed (httpStatus=0), not auth_required: " + ev);
            }
        } finally {
            CheckinEvidence.clear();
        }
    }

    private static void testRaccoonThinkingLabels() {
        JSONObject catalog = new JSONObject().put("sn-qwen4-max", new JSONObject().put("params", new JSONObject()
                .put("raccoon_thinking", new JSONObject()
                        .put("can_disable", false)
                        .put("display_levels", new JSONArray()
                                .put(new JSONObject().put("value", "level_1").put("label", "Minimal"))
                                .put(new JSONObject().put("value", "level_3").put("label", "Balanced"))
                                .put(new JSONObject().put("value", "level_5").put("label", "Deep"))
                                .put(new JSONObject().put("value", "level_2").put("label", "OFF"))))));
        JSONObject p = new JSONObject().put("reasoning_effort", "balanced");
        RaccoonThinking.apply(p, catalog, "sn-qwen4-max");
        check("level_3".equals(p.optString("raccoon_thinking_level")) && !p.has("reasoning_effort"), "label matching resolves level_3");
        // Keep existing safe behavior: none/off always drops raccoon_thinking_level to native default
        p.put("reasoning_effort", "off");
        RaccoonThinking.apply(p, catalog, "sn-qwen4-max");
        check(!p.has("raccoon_thinking_level") && !p.has("reasoning_effort"), "off drops private thinking field");
    }

    private static final class CapturedConn extends HttpURLConnection {
        final int status;
        final byte[] body;
        final Map<String, String> reqHeaders = new LinkedHashMap<>();
        final Map<String, String> respHeaders = new LinkedHashMap<>();

        CapturedConn(String url, int status, String body) throws Exception {
            super(new URL(url));
            this.status = status;
            this.body = body.getBytes(StandardCharsets.UTF_8);
            respHeaders.put("Content-Type", "application/json");
        }
        @Override public void setRequestProperty(String key, String value) { reqHeaders.put(key, value); }
        @Override public String getRequestProperty(String key) { return reqHeaders.get(key); }
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public int getResponseCode() { return status; }
        @Override public String getHeaderField(String name) {
            for (Map.Entry<String, String> e : respHeaders.entrySet()) if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
            return null;
        }
        @Override public InputStream getInputStream() throws IOException {
            if (status >= 400) throw new IOException("HTTP " + status);
            return new ByteArrayInputStream(body);
        }
        @Override public InputStream getErrorStream() { return status >= 400 ? new ByteArrayInputStream(body) : null; }
    }

    private static NanoHTTPD.IHTTPSession chatRequest(String body, String key, String sessionId) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return (NanoHTTPD.IHTTPSession) java.lang.reflect.Proxy.newProxyInstance(
                RaccoonAndTraeParityOfflineTest.class.getClassLoader(),
                new Class[]{NanoHTTPD.IHTTPSession.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getRemoteIpAddress": return "127.0.0.1";
                        case "getUri": return "/v1/chat/completions";
                        case "getMethod": return NanoHTTPD.Method.POST;
                        case "getHeaders": {
                            Map<String, String> h = new HashMap<>();
                            h.put("host", "127.0.0.1:3425");
                            h.put("content-length", Integer.toString(bytes.length));
                            h.put("authorization", "Bearer " + key);
                            if (sessionId != null) h.put("x-session-id", sessionId);
                            return h;
                        }
                        case "getParameters": return Collections.emptyMap();
                        case "getInputStream": return new ByteArrayInputStream(bytes);
                        default: return null;
                    }
                });
    }

    private static void testRaccoonDesktopHeadersAndChatHeadersAnd200109() throws Exception {
        Path dir = Files.createTempDirectory("raccoon-parity-http");
        UsageLedger.init(dir.toFile());
        GatewayManagementCredential.init(dir.toFile());
        JSONObject accA = new JSONObject().put("id", "raccoon_a").put("uid", "uid_a").put("enabled", true)
                .put("type", "oauth").put("source", "browser").put("access", "tok-a").put("token", "tok-a")
                .put("refresh", "ref-a").put("expires", System.currentTimeMillis() + 3600_000L);
        JSONObject accB = new JSONObject().put("id", "raccoon_b").put("uid", "uid_b").put("enabled", true)
                .put("type", "oauth").put("source", "browser").put("access", "tok-b").put("token", "tok-b")
                .put("refresh", "ref-b").put("expires", System.currentTimeMillis() + 3600_000L);
        JSONObject provider = new JSONObject().put("id", "raccoon").put("name", "Raccoon").put("protocol", "openai")
                .put("enabled", true).put("baseUrl", "https://xiaohuanxiong.com/api/web/llm/v2")
                .put("keys", new JSONArray().put("tok-a").put("tok-b"))
                .put("models", new JSONArray().put("m1").put("m2"))
                .put("accounts", new JSONArray().put(accA).put(accB));
        JSONObject cfg = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray().put(provider));
        GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
        RoutingAuditOfflineTest.file(gw, dir.resolve("config.json").toFile());
        ResponsesGatewayOfflineTest.set(gw, "groupTurns", new ConcurrentHashMap<String, Integer>());

        // 1) Desktop headers on setting_info check-in
        List<CapturedConn> captured = new ArrayList<>();
        gw.setVendorConnectionsForTests(url -> {
            try {
                CapturedConn c;
                if (url.contains("/v2/bills")) {
                    c = new CapturedConn(url, 200, "{\"code\":0,\"data\":{\"items\":[]}}");
                } else if (url.contains("/setting_info")) {
                    c = new CapturedConn(url, 200, "{\"code\":0,\"data\":{\"available_points\":100}}");
                } else {
                    c = new CapturedConn(url, 200, "{\"id\":\"c1\",\"model\":\"internal\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
                }
                captured.add(c);
                return c;
            } catch (Exception e) { throw new IOException(e); }
        });
        // Trigger check-in for raccoon_a via management endpoint
        NanoHTTPD.Response ckResp = gw.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/api/account-ops/raccoon/checkin", "POST",
                new JSONObject().put("accountId", "raccoon_a").toString(), null));
        ResponsesGatewayOfflineTest.read(ckResp.getData());
        CapturedConn settingConn = null;
        for (CapturedConn c : captured) if (c.getURL().toString().contains("/setting_info")) settingConn = c;
        check(settingConn != null, "setting_info was called during checkin");
        check("desktop-windows".equals(settingConn.reqHeaders.get("X-Client-Platform")), "desktop platform header sent");
        check("v1.0.0".equals(settingConn.reqHeaders.get("X-Client-Version")), "desktop version header sent");
        check("zh".equals(settingConn.reqHeaders.get("X-Raccoon-Language")), "language header sent on setting_info");

        // 2) Chat headers: X-RACCOON-Call-Kind / Session-ID / Turn-ID + 200109 account-level 3h cooldown
        List<CapturedConn> chatConns = new ArrayList<>();
        AtomicInteger callSeq = new AtomicInteger();
        gw.setVendorConnectionsForTests(url -> {
            try {
                int seq = callSeq.incrementAndGet();
                CapturedConn c;
                if (seq == 3) {
                    // Simulate Raccoon 200109 restriction on whichever account gets request #3
                    c = new CapturedConn(url, 429, "{\"code\":200109,\"message\":\"检测到异常调用或非官方客户端访问，账号已临时限制使用\"}");
                } else {
                    c = new CapturedConn(url, 200, "{\"id\":\"c1\",\"model\":\"upstream-internal\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}");
                }
                chatConns.add(c);
                return c;
            } catch (Exception e) { throw new IOException(e); }
        });

        JSONObject turn1 = new JSONObject().put("model", "raccoon/m1").put("stream", false)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello world")));
        NanoHTTPD.Response r1 = gw.serve(chatRequest(turn1.toString(), "fixture-auth", null));
        check(r1.getStatus().getRequestStatus() == 200, "turn1 succeeded");
        ResponsesGatewayOfflineTest.read(r1.getData());
        CapturedConn c1 = chatConns.get(0);
        String sid1 = c1.reqHeaders.get("X-RACCOON-Session-ID");
        check("session_turn".equals(c1.reqHeaders.get("X-RACCOON-Call-Kind")), "X-RACCOON-Call-Kind set");
        check(sid1 != null && sid1.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"), "derived session is UUIDv4: " + sid1);
        check((sid1 + "-turn-1").equals(c1.reqHeaders.get("X-RACCOON-Turn-ID")), "turn1 id matches");

        // Explicit host session + 2 user turns
        JSONObject turn2 = new JSONObject().put("model", "raccoon/m1").put("stream", false)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "hello world"))
                        .put(new JSONObject().put("role", "assistant").put("content", "hi"))
                        .put(new JSONObject().put("role", "user").put("content", "next")));
        NanoHTTPD.Response r2 = gw.serve(chatRequest(turn2.toString(), "fixture-auth", "host-conv-99"));
        check(r2.getStatus().getRequestStatus() == 200, "turn2 succeeded");
        ResponsesGatewayOfflineTest.read(r2.getData());
        CapturedConn c2 = chatConns.get(1);
        check("host-conv-99".equals(c2.reqHeaders.get("X-RACCOON-Session-ID")), "explicit host session honored");
        check("host-conv-99-turn-2".equals(c2.reqHeaders.get("X-RACCOON-Turn-ID")), "turn2 count incremented");

        // Request #3 hits 200109 on one account
        NanoHTTPD.Response r3 = gw.serve(chatRequest(turn1.toString(), "fixture-auth", null));
        String body3 = ResponsesGatewayOfflineTest.read(r3.getData());
        check(r3.getStatus().getRequestStatus() == 429, "200109 returns 429");
        check("10800".equals(r3.getHeader("Retry-After")), "200109 sets Retry-After 10800: " + r3.getHeader("Retry-After"));
        JSONObject err3 = new JSONObject(body3).getJSONObject("error");
        check("raccoon_restricted".equals(err3.optString("type")) && err3.optInt("code") == 200109 && err3.optLong("resets_at") > System.currentTimeMillis() / 1000L + 10000L, "200109 structured error payload: " + body3);
        String restrictedAuth = chatConns.get(2).reqHeaders.get("Authorization");

        // Request #4 asks for a DIFFERENT model (m2) -> must NOT touch restricted account, must route to the other healthy account!
        JSONObject otherModel = new JSONObject().put("model", "raccoon/m2").put("stream", false)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "switch model")));
        NanoHTTPD.Response r4 = gw.serve(chatRequest(otherModel.toString(), "fixture-auth", null));
        ResponsesGatewayOfflineTest.read(r4.getData());
        check(r4.getStatus().getRequestStatus() == 200, "request on other model succeeded via healthy sibling account");
        String auth4 = chatConns.get(3).reqHeaders.get("Authorization");
        check(auth4 != null && !auth4.equals(restrictedAuth), "200109 cooled entire account across models: restricted=" + restrictedAuth + " routed=" + auth4);

        // Verify single-account local 429 cooldown across models
        JSONObject singleProvider = new JSONObject().put("id", "raccoon").put("name", "Raccoon").put("protocol", "openai")
                .put("enabled", true).put("baseUrl", "https://xiaohuanxiong.com/api/web/llm/v2")
                .put("keys", new JSONArray().put("tok-solo"))
                .put("models", new JSONArray().put("m1").put("m2"))
                .put("accounts", new JSONArray().put(new JSONObject().put("id", "rac_solo").put("uid", "uid_solo").put("enabled", true)
                        .put("type", "oauth").put("source", "browser").put("access", "tok-solo").put("token", "tok-solo")
                        .put("refresh", "ref-solo").put("expires", System.currentTimeMillis() + 3600_000L)));
        JSONObject soloCfg = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray().put(singleProvider));
        GatewayServer soloGw = RoutingSetupOfflineTest.server(soloCfg);
        RoutingAuditOfflineTest.file(soloGw, Files.createTempDirectory("raccoon-solo").resolve("config.json").toFile());
        ResponsesGatewayOfflineTest.set(soloGw, "groupTurns", new ConcurrentHashMap<String, Integer>());
        AtomicInteger soloHits = new AtomicInteger();
        soloGw.setVendorConnectionsForTests(url -> {
            soloHits.incrementAndGet();
            try { return new CapturedConn(url, 429, "{\"error\":{\"message\":\"restricted [200109]\"}}"); }
            catch (Exception e) { throw new IOException(e); }
        });
        NanoHTTPD.Response s1 = soloGw.serve(chatRequest(turn1.toString(), "fixture-auth", null));
        ResponsesGatewayOfflineTest.read(s1.getData());
        check(s1.getStatus().getRequestStatus() == 429 && soloHits.get() == 1, "solo 200109 recorded");
        NanoHTTPD.Response s2 = soloGw.serve(chatRequest(otherModel.toString(), "fixture-auth", null));
        ResponsesGatewayOfflineTest.read(s2.getData());
        check(s2.getStatus().getRequestStatus() == 429 && soloHits.get() == 1, "different model locally rejected without network call");
        long retryAfter = Long.parseLong(s2.getHeader("Retry-After"));
        check(retryAfter >= 10700 && retryAfter <= 10800, "local 429 carries ~3h Retry-After: " + retryAfter);
    }

    private static void testTraeReasoningLengthFix() throws Exception {
        // 1) GLM-5.3 case: max_tokens=16, completion_tokens=55, reasoning_tokens=52 -> visible=3 < 16 -> "stop"
        TraeProtocol.Decoder d1 = new TraeProtocol.Decoder(null, "glm-5.3", 16);
        d1.accept("output", "{\"reasoning_content\":\"thinking\",\"response\":\"OK\"}");
        d1.accept("token_usage", "{\"prompt_tokens\":10,\"completion_tokens\":55,\"reasoning_tokens\":52}");
        d1.accept("done", "{\"finish_reason\":\"stop\"}");
        check("stop".equals(d1.finishReason), "reasoning tokens must not falsely trigger length: " + d1.finishReason);

        // 2) Exact completion_tokens == limit -> "length"
        TraeProtocol.Decoder d2 = new TraeProtocol.Decoder(null, "glm-5.3", 16);
        d2.accept("output", "{\"response\":\"cut\"}");
        d2.accept("token_usage", "{\"prompt_tokens\":10,\"completion_tokens\":16,\"reasoning_tokens\":10}");
        d2.accept("done", "{\"finish_reason\":\"stop\"}");
        check("length".equals(d2.finishReason), "exact limit triggers length: " + d2.finishReason);

        // 3) Visible tokens (completion - reasoning) >= limit -> "length"
        TraeProtocol.Decoder d3 = new TraeProtocol.Decoder(null, "glm-5.3", 16);
        d3.accept("output", "{\"response\":\"cut\"}");
        d3.accept("token_usage", "{\"prompt_tokens\":10,\"completion_tokens\":66,\"reasoning_tokens\":50}");
        d3.accept("done", "{\"finish_reason\":\"stop\"}");
        check("length".equals(d3.finishReason), "visible tokens reaching limit triggers length: " + d3.finishReason);

        // 4) Non-reasoning model completion_tokens >= limit -> "length"
        TraeProtocol.Decoder d4 = new TraeProtocol.Decoder(null, "plain", 16);
        d4.accept("output", "{\"response\":\"cut\"}");
        d4.accept("token_usage", "{\"prompt_tokens\":10,\"completion_tokens\":18}");
        d4.accept("done", "{\"finish_reason\":\"stop\"}");
        check("length".equals(d4.finishReason), "non-reasoning over limit triggers length: " + d4.finishReason);
    }

    private static void testTraeBuilderFunctionsAndEmptyCatalogProtection() throws Exception {
        JSONObject batch = new JSONObject("{\"function_configs\":["
                + "{\"function\":\"solo_agent\",\"config_info_list\":[{\"config_name\":\"shared\",\"model_detail_list\":[{\"model_name\":\"shared__dev\"}]}]},"
                + "{\"function\":\"builder_v3\",\"config_info_list\":[{\"config_name\":\"shared\",\"model_detail_list\":[{\"model_name\":\"shared__dev\"}]},{\"config_name\":\"kuka\",\"model_detail_list\":[{\"model_name\":\"kuka__dev\",\"max_tokens\":4096}]}]},"
                + "{\"function\":\"builder\",\"config_info_list\":[{\"config_name\":\"builder_only\",\"model_detail_list\":[{\"model_name\":\"builder_only__dev\"}]}]}"
                + "]}");
        JSONObject parsed = TraeModels.parse(batch);
        JSONObject meta = parsed.getJSONObject("modelMeta");
        check("solo_agent".equals(meta.getJSONObject("shared").getString("function")), "SOLO keeps priority over builder_v3");
        check("builder_v3".equals(meta.getJSONObject("kuka").getString("function")), "builder_v3 model discovered");
        check("builder".equals(meta.getJSONObject("builder_only").getString("function")), "builder model discovered");

        // Sync: batch returns empty lists -> falls back to get_detail_param; if all empty -> throws empty_catalog
        List<String> requests = Collections.synchronizedList(new ArrayList<>());
        final boolean[] returnModelOnSingle = {true};
        final boolean[] returnHiddenBatchModel = {false};
        NanoHTTPD mock = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) {
                try {
                    String uri = session.getUri();
                    Map<String, String> files = new HashMap<>();
                    session.parseBody(files);
                    String body = files.getOrDefault("postData", "");
                    if ("/api/ide/v1/batch_get_detail_param".equals(uri)) {
                        requests.add("batch:" + session.getHeaders().get("x-app-version"));
                        check(body.contains("\"builder_v3\"") && body.contains("\"builder\""), "batch asks for builder_v3 and builder");
                        String entries = returnHiddenBatchModel[0]
                                ? "[{\"config_name\":\"hidden\",\"is_invisible_to_user\":true}]" : "[]";
                        return newFixedLengthResponse(Response.Status.OK, "application/json",
                                "{\"function_configs\":[{\"function\":\"chat_v3\",\"config_info_list\":" + entries + "}]}");
                    }
                    if ("/api/ide/v1/get_detail_param".equals(uri)) {
                        requests.add("single:" + session.getHeaders().get("x-app-version") + ":" + new JSONObject(body).getString("function"));
                        if (returnModelOnSingle[0] && body.contains("\"builder_v3\"")) {
                            return newFixedLengthResponse(Response.Status.OK, "application/json",
                                    "{\"config_info_list\":[{\"config_name\":\"kuka\",\"model_detail_list\":[{\"model_name\":\"kuka__dev\"}]}]}");
                        }
                        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"config_info_list\":[]}");
                    }
                    return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}");
                } catch (Exception e) {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", "{}");
                }
            }
        };
        mock.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        TraeAuth.setFixtureBase("http://127.0.0.1:" + mock.getListeningPort());
        try {
            JSONObject account = TraeDevice.create().put("token", "tok").put("uid", "u1");
            JSONObject synced = TraeModels.sync(account, NetworkPolicy.capture(), null);
            List<String> soloFallback = Arrays.asList("batch:0.1.69", "single:0.1.69:chat_v3", "single:0.1.69:solo_work_lite",
                    "single:0.1.69:solo_agent", "single:0.1.69:solo_agent_lite", "single:0.1.69:solo_coder", "single:0.1.69:builder_v3", "single:0.1.69:builder");
            List<String> fallbackWithIde = new ArrayList<>(soloFallback);
            fallbackWithIde.add("batch:3.4.30");
            check(requests.equals(fallbackWithIde),
                    "empty SOLO batch tries all 7 single calls before one IDE batch: " + requests);
            check(synced.getJSONArray("models").length() == 1 && "kuka".equals(synced.getJSONArray("models").getString(0)), "fallback discovered builder_v3 model");

            requests.clear();
            returnHiddenBatchModel[0] = true;
            synced = TraeModels.sync(account, NetworkPolicy.capture(), null);
            check(requests.equals(fallbackWithIde),
                    "SOLO batch with only hidden models still falls back before one IDE batch: " + requests);
            check("kuka".equals(synced.getJSONArray("models").getString(0)), "fallback still exposes the visible SOLO model");

            // All empty must fail closed with empty_catalog instead of wiping models
            requests.clear();
            returnModelOnSingle[0] = false;
            boolean threwEmpty = false;
            try { TraeModels.sync(account, NetworkPolicy.capture(), null); }
            catch (TraeAuth.Failure f) { threwEmpty = "empty_catalog".equals(f.code); }
            check(threwEmpty, "empty catalog throws empty_catalog");
            check(requests.equals(soloFallback), "empty SOLO catalog stops before the optional IDE batch: " + requests);
        } finally {
            TraeAuth.setFixtureBase(null);
            mock.stop();
        }
    }

    private static void testTrae1005PlanRefusal() throws Exception {
        // Unit check on SSE upstream error
        try {
            new TraeProtocol.Decoder(null, "kimi-k3.1-pro").accept("error", "{\"code\":1005,\"message\":\"plan limited\",\"extra\":{\"plan\":5}}");
            throw new AssertionError("expected UpstreamError");
        } catch (TraeProtocol.UpstreamError e) {
            check(e.status == 403 && "1005".equals(e.code) && "5".equals(e.plan) && e.safeMessage.contains("Lite"), "SSE 1005 plan -> 403 Lite: " + e.status + " " + e.safeMessage);
        }

        // Loopback gateway check: 1005 with extra.plan on candidate 1 + trailing 4001 on candidates 2..5 -> 403, no cooldown
        final String[] mode = {"sse_plan_then_4001"};
        AtomicInteger callNum = new AtomicInteger();
        NanoHTTPD mock = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) {
                int n = callNum.incrementAndGet();
                if ("ok".equals(mode[0])) {
                    return newFixedLengthResponse(Response.Status.OK, "text/event-stream",
                            "event: output\ndata: {\"content\":\"ok\"}\n\nevent: done\ndata: {}\n\n");
                }
                if ("sse_plan_then_4001".equals(mode[0])) {
                    if (n == 1) {
                        return newFixedLengthResponse(Response.Status.OK, "text/event-stream",
                                "data: {\"code\":1005,\"extra\":\"{\\\"plan\\\":\\\"02\\\"}\"}\n\n");
                    }
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                            "{\"error\":{\"code\":4001,\"message\":\"wrong fn\"}}");
                }
                if ("http_plan_then_4001".equals(mode[0])) {
                    if (n == 1) {
                        return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                                "{\"error\":{\"code\":1005,\"message\":\"plan needed\",\"extra\":{}},\"extra\":{\"plan\":5}}");
                    }
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                            "{\"error\":{\"code\":4001,\"message\":\"wrong fn\"}}");
                }
                return newFixedLengthResponse(Response.Status.OK, "text/event-stream",
                        "event: output\ndata: {\"content\":\"ok\"}\n\nevent: done\ndata: {}\n\n");
            }
        };
        mock.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        Path dir = Files.createTempDirectory("trae-plan-1005");
        UsageLedger.init(dir.toFile());
        JSONObject meta = new JSONObject().put("function", "chat_v3").put("modelName", "fixture__dev").put("maxOutput", 4096);
        JSONObject modelMeta = new JSONObject().put("fixture", meta);
        JSONObject account = TraeDevice.create().put("id", "trae-plan-acc").put("generation", "g1")
                .put("token", "tok").put("refresh", "ref").put("expires", System.currentTimeMillis() + 86400_000L)
                .put("uid", "uid1").put("name", "u").put("enabled", true)
                .put("models", new JSONArray().put("fixture")).put("modelMeta", modelMeta);
        JSONObject trae = new JSONObject().put("id", "trae-cn").put("status", "ported").put("protocol", "trae")
                .put("enabled", true).put("baseUrl", "https://trae-api-cn.mchost.guru")
                .put("keys", new JSONArray().put("tok")).put("models", new JSONArray().put("fixture"))
                .put("modelMeta", modelMeta).put("accounts", new JSONArray().put(account));
        JSONObject cfg = new JSONObject().put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("setup", new JSONObject().put("done", true)).put("privacy", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray().put(trae));
        GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
        RoutingAuditOfflineTest.file(gw, dir.resolve("config.json").toFile());
        ResponsesGatewayOfflineTest.set(gw, "groupTurns", new ConcurrentHashMap<String, Integer>());
        gw.setTraeOriginForTests("http://127.0.0.1:" + mock.getListeningPort());
        try {
            String chatBody = new JSONObject().put("model", "trae-cn/fixture").put("stream", false)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString();

            // SSE 1005 with plan=2 (Pro+) outlives trailing 4001 -> 403, no cooldown
            callNum.set(0); mode[0] = "sse_plan_then_4001";
            NanoHTTPD.Response r1 = gw.serve(chatRequest(chatBody, "fixture-auth", null));
            String b1 = ResponsesGatewayOfflineTest.read(r1.getData());
            check(r1.getStatus().getRequestStatus() == 403 && b1.contains("Pro+") && b1.contains("1005"), "SSE 1005 plan beats trailing 4001 as 403: " + r1.getStatus().getRequestStatus() + " " + b1);

            // Immediate follow-up request succeeds (account was NOT put in 60s rate cooldown!)
            callNum.set(0); mode[0] = "ok";
            NanoHTTPD.Response ok1 = gw.serve(chatRequest(chatBody, "fixture-auth", null));
            ResponsesGatewayOfflineTest.read(ok1.getData());
            check(ok1.getStatus().getRequestStatus() == 200 && callNum.get() == 1, "1005 plan refusal leaves no account cooldown");

            // HTTP 400 1005 with plan=5 (Lite) outlives trailing 4001 -> 403, no cooldown
            callNum.set(0); mode[0] = "http_plan_then_4001";
            NanoHTTPD.Response r2 = gw.serve(chatRequest(chatBody, "fixture-auth", null));
            String b2 = ResponsesGatewayOfflineTest.read(r2.getData());
            check(r2.getStatus().getRequestStatus() == 403 && b2.contains("Lite") && b2.contains("1005"), "HTTP 1005 plan beats trailing 4001 as 403: " + r2.getStatus().getRequestStatus() + " " + b2);

            callNum.set(0); mode[0] = "ok";
            NanoHTTPD.Response ok2 = gw.serve(chatRequest(chatBody, "fixture-auth", null));
            ResponsesGatewayOfflineTest.read(ok2.getData());
            check(ok2.getStatus().getRequestStatus() == 200 && callNum.get() == 1, "HTTP 1005 plan refusal leaves no account cooldown");
        } finally {
            gw.retireForRestore();
            mock.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        testRaccoonBillsV2AndFallback();
        testRaccoonThinkingLabels();
        testRaccoonDesktopHeadersAndChatHeadersAnd200109();
        testTraeReasoningLengthFix();
        testTraeBuilderFunctionsAndEmptyCatalogProtection();
        testTrae1005PlanRefusal();
        System.out.println("RaccoonAndTraeParityOfflineTest PASS: " + checks + " checks");
    }
}
