package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline verification of ZCode 0.1.77 mobile-gateway upgrades:
 * 1. ZCode 4.0 PAT (Project Access Token) exchange, memory caching, pre-expiry renewal, network fallback, and 401/403 eviction
 * 2. APP_VERSION 4.0.0 alignment + empty 200 {"code":0,"msg":""} version-refusal envelope detection
 * 3. ZCode 3.18+ user displayName/username/id & @phone.local cleanup + Gateway PAT pooling & redaction
 */
public final class ZCodePatAndVersionOfflineTest {
    private static int checks;
    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject patAccount(String bizToken) throws Exception {
        return new JSONObject()
                .put("id", "zc_pat_1")
                .put("name", "13800138000")
                .put("site", "bigmodel")
                .put("token", "")
                .put("pat", true)
                .put("patOrigin", "https://bigmodel.cn")
                .put("patOrg", "org-1")
                .put("patProject", "proj-1")
                .put("patApiKeyId", "key-id-9")
                .put("bizToken", bizToken)
                .put("enabled", true);
    }

    private static void testVersionAndEnvelope() {
        check("4.0.0".equals(ZCodeAuth.APP_VERSION), "ZCodeAuth.APP_VERSION bumped to 4.0.0");
        check("4.0.0".equals(ZCodeGift.APP_VERSION), "ZCodeGift.APP_VERSION stays synced to 4.0.0");
        check(ZCodeAuth.CODING_PLAN_SCENE == 1, "CODING_PLAN_SCENE is 1");

        check(ZCodeGift.isRefusedVersionEnvelope("{\"code\":0,\"msg\":\"\",\"logid\":\"abc\"}"),
                "empty 200 code=0 msg=\"\" envelope detected");
        check(ZCodeGift.isRefusedVersionEnvelope("{\"code\":0}"),
                "minimal empty code=0 envelope detected");
        check(!ZCodeGift.isRefusedVersionEnvelope("{\"code\":0,\"msg\":\"ok\"}"),
                "non-empty msg is not empty refusal envelope");
        check(!ZCodeGift.isRefusedVersionEnvelope("{\"code\":0,\"msg\":\"\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}"),
                "response with content is not refusal envelope");
        check(!ZCodeGift.isRefusedVersionEnvelope("{\"code\":0,\"msg\":\"\",\"choices\":[]}"),
                "response with choices is not refusal envelope");
        check(!ZCodeGift.isRefusedVersionEnvelope("{\"code\":0,\"msg\":\"\",\"data\":{}}"),
                "response with data is not refusal envelope");
        check(!ZCodeGift.isRefusedVersionEnvelope("{\"code\":1113,\"msg\":\"\"}"),
                "non-zero code is not empty 0 refusal envelope");
        check(!ZCodeGift.isRefusedVersionEnvelope("event: message_start\ndata: {}\n\n"),
                "SSE stream is not refusal envelope");
    }

    private static void testUserIdentityFormatting() throws Exception {
        check("13800138000".equals(ZCodeAuth.formatAccountName(new JSONObject().put("email", "13800138000@phone.local"))),
                "strips @phone.local suffix");
        check("Alice Display".equals(ZCodeAuth.formatAccountName(new JSONObject().put("displayName", "Alice Display").put("username", "alice_u"))),
                "falls back to ZCode 3.18 displayName");
        check("alice_u".equals(ZCodeAuth.formatAccountName(new JSONObject().put("username", "alice_u").put("id", "u-99"))),
                "falls back to ZCode 3.18 username");
        check("u-99".equals(ZCodeAuth.extractUserId(new JSONObject().put("id", "u-99"))),
                "extracts id when user_id absent");
        check("u-1".equals(ZCodeAuth.extractUserId(new JSONObject().put("user_id", "u-1").put("id", "u-99"))),
                "prefers user_id over id");
    }

    private static void testPatFetchAndCache() throws Exception {
        ZCodeAuth.clearPatCacheForTests();
        long baseNow = 1_800_000_000_000L;

        // 1) Static key account bypasses PAT completely.
        AtomicInteger calls = new AtomicInteger();
        JSONObject staticAcc = new JSONObject().put("id", "zc_s").put("token", "id.secret");
        String staticKey = ZCodeAuth.resolveAccountKey(staticAcc, baseNow, (u, a, b) -> {
            calls.incrementAndGet();
            return new JSONObject();
        });
        check("id.secret".equals(staticKey) && calls.get() == 0, "static key account makes zero PAT calls");

        // 2) PAT account fetches once, sends Bearer <bare> + clientType/clientVersion 4.0.0, and caches until exp - 120s.
        JSONObject acc = patAccount("Bearer raw-biz-tok");
        final String[] seenUrl = {""};
        final String[] seenAuth = {""};
        final JSONObject[] seenBody = {null};
        ZCodeAuth.PatTransport okTransport = (url, auth, body) -> {
            int n = calls.incrementAndGet();
            seenUrl[0] = url;
            seenAuth[0] = auth;
            seenBody[0] = body;
            return new JSONObject()
                    .put("accessToken", "pat-v" + n)
                    .put("expiresIn", 600)
                    .put("expiresAt", (baseNow / 1000L) + 900L);
        };
        String k1 = ZCodeAuth.resolveAccountKey(acc, baseNow, okTransport);
        check("pat-v1".equals(k1) && calls.get() == 1, "first PAT exchange succeeds");
        check(seenUrl[0].endsWith("/organization/org-1/projects/proj-1/api_keys/key-id-9/access_tokens"),
                "PAT URL matches ZCode 4.0 endpoint: " + seenUrl[0]);
        check("Bearer raw-biz-tok".equals(seenAuth[0]), "PAT auth normalizes single Bearer prefix: " + seenAuth[0]);
        check("zcode".equals(seenBody[0].optString("clientType")) && "4.0.0".equals(seenBody[0].optString("clientVersion")),
                "PAT body carries clientType=zcode and clientVersion=4.0.0");

        // Cache hit before renewAt (exp = baseNow + 600s, renewAt = baseNow + 480s).
        String kCached = ZCodeAuth.resolveAccountKey(acc, baseNow + 400_000L, okTransport);
        check("pat-v1".equals(kCached) && calls.get() == 1, "PAT served from cache before renew lead");

        // Network failure during renewal window (baseNow + 500s < exp baseNow + 600s) reuses unexpired pat-v1!
        AtomicInteger netFails = new AtomicInteger();
        String kFallback = ZCodeAuth.resolveAccountKey(acc, baseNow + 500_000L, (u, a, b) -> {
            netFails.incrementAndGet();
            throw new IOException("temporary mobile network drop");
        });
        check("pat-v1".equals(kFallback) && netFails.get() == 1, "unexpired PAT reused on transient network failure");

        // Within 5s backoff, does not hammer network.
        String kBackoff = ZCodeAuth.resolveAccountKey(acc, baseNow + 502_000L, (u, a, b) -> {
            netFails.incrementAndGet();
            throw new IOException("should not be called during backoff");
        });
        check("pat-v1".equals(kBackoff) && netFails.get() == 1, "5s backoff prevents retry storm");

        // After backoff, renewal succeeds and returns pat-v2.
        String k2 = ZCodeAuth.resolveAccountKey(acc, baseNow + 506_000L, okTransport);
        check("pat-v2".equals(k2) && calls.get() == 2, "PAT renews cleanly after backoff");

        // HTTP 401 from PAT endpoint evicts cache and propagates ServiceException.
        boolean got401 = false;
        try {
            ZCodeAuth.resolveAccountKey(acc, baseNow + 1_200_000L, (u, a, b) -> {
                throw new ZCodeAuth.ServiceException(401, 401, 0);
            });
        } catch (ZCodeAuth.ServiceException se) {
            got401 = se.status == 401;
        }
        check(got401, "HTTP 401 on PAT renewal surfaces ServiceException");

        // enable=false is rejected cleanly.
        boolean disabledRejected = false;
        try {
            ZCodeAuth.fetchProjectToken("https://bigmodel.cn", "org-1", "proj-1", "key-id-9", "raw-biz-tok",
                    baseNow, (u, a, b) -> new JSONObject().put("enable", false).put("accessToken", "x").put("expiresIn", 600));
        } catch (ZCodeAuth.ServiceException expected) { disabledRejected = true; }
        check(disabledRejected, "enable=false PAT rejected");

        // evictProjectToken forces immediate refresh instead of serving revoked cached PAT.
        String kWarm = ZCodeAuth.resolveAccountKey(acc, baseNow + 100_000L, okTransport);
        check("pat-v3".equals(kWarm) && calls.get() == 3, "warmed pat-v3 after prior 401 eviction");
        String kBeforeEvict = ZCodeAuth.resolveAccountKey(acc, baseNow + 110_000L, okTransport);
        check("pat-v3".equals(kBeforeEvict) && calls.get() == 3, "cached pat-v3 served before explicit eviction");
        ZCodeAuth.evictProjectToken(acc);
        String kAfterEvict = ZCodeAuth.resolveAccountKey(acc, baseNow + 111_000L, okTransport);
        check("pat-v4".equals(kAfterEvict) && calls.get() == 4, "evictProjectToken forces fresh PAT fetch");

        // Untrusted patOrigin and missing location components are rejected fail-closed.
        JSONObject evilOriginAcc = patAccount("raw-biz-tok").put("patOrigin", "https://evil.example");
        check(!ZCodeAuth.hasPatLocation(evilOriginAcc), "hasPatLocation rejects untrusted patOrigin");
        boolean evilOriginBlocked = false;
        try {
            ZCodeAuth.fetchProjectToken("https://evil.example", "org-1", "proj-1", "key-id-9", "raw-biz-tok", baseNow, okTransport);
        } catch (IllegalArgumentException expected) { evilOriginBlocked = true; }
        check(evilOriginBlocked, "fetchProjectToken blocks untrusted patOrigin");
        boolean missingOrgBlocked = false;
        try {
            ZCodeAuth.fetchProjectToken("https://bigmodel.cn", "", "proj-1", "key-id-9", "raw-biz-tok", baseNow, okTransport);
        } catch (IllegalArgumentException expected) { missingOrgBlocked = true; }
        check(missingOrgBlocked, "fetchProjectToken rejects empty org even when origin is present");
    }

    private static void testPatRenewalBoundaries() throws Exception {
        ZCodeAuth.clearPatCacheForTests();
        JSONObject account = patAccount("boundary-fixture");
        long now = 1_800_000_000_000L;
        ZCodeAuth.PatTransport ok = (url, auth, body) -> new JSONObject().put("accessToken", "old").put("expiresIn", 600);
        ZCodeAuth.resolveAccountKey(account, now, ok);
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(now + 599_000);
        boolean failed = false;
        try {
            ZCodeAuth.resolveAccountKey(account, clock::get, (url, auth, body) -> {
                clock.set(now + 600_000);
                throw new IOException("timeout");
            });
        } catch (IOException expected) { failed = true; }
        check(failed, "slow renewal cannot return a PAT that expired during the call");

        ZCodeAuth.resolveAccountKey(account, now, ok);
        failed = false;
        try {
            ZCodeAuth.resolveAccountKey(account, now + 480_000, (url, auth, body) -> {
                ZCodeAuth.evictProjectToken(account, "old");
                throw new IOException("timeout");
            });
        } catch (IOException expected) { failed = true; }
        check(failed, "failed renewal cannot reinsert an evicted PAT");
        ZCodeAuth.PatTransport replacement = (url, auth, body) -> new JSONObject().put("accessToken", "fresh").put("expiresIn", 600);
        check("fresh".equals(ZCodeAuth.resolveAccountKey(account, now + 481_000, replacement)), "renewal fetches after eviction");
        ZCodeAuth.evictProjectToken(account, "old");
        check("fresh".equals(ZCodeAuth.resolveAccountKey(account, now + 482_000, ok)), "late rejection leaves a newer cached PAT intact");
        ZCodeAuth.clearPatCacheForTests();
    }

    private static void testGatewayPatPoolingAndRedaction() throws Exception {
        Path dir = Files.createTempDirectory("zcode-pat-pool");
        Path cfgFile = dir.resolve("config.json");
        UsageLedger.init(dir.toFile());
        GatewayServer g = ResponsesGatewayOfflineTest.gateway(1, "openai");
        JSONObject cfg = ResponsesGatewayOfflineTest.config(g);
        cfg.put("providers", new JSONArray());
        ResponsesGatewayOfflineTest.set(g, "configFile", cfgFile.toFile());
        Files.write(cfgFile, cfg.toString().getBytes("UTF-8"));

        ZCodeAuth.SignIn si = new ZCodeAuth.SignIn();
        si.pat = true;
        si.key = "";
        si.base = ZCodeAuth.BIGMODEL_BASE;
        si.plan = "GLM Coding Pro";
        si.jwt = "jwt-session-secret";
        si.device = "dev-uuid-1";
        si.uid = "user-bigmodel-42";
        si.patOrigin = ZCodeAuth.BIGMODEL_API;
        si.patOrg = "org-cn";
        si.patProject = "proj-cn";
        si.patApiKeyId = "ak-cn-1";
        si.bizToken = "biz-secret-token-1";

        Method addAccount = GatewayServer.class.getDeclaredMethod("addZCodeAccount", String.class, ZCodeAuth.SignIn.class, String.class);
        addAccount.setAccessible(true);
        String accId = (String) addAccount.invoke(g, "bigmodel", si, "13800138000");
        check(accId != null && accId.startsWith("zc_"), "PAT account added to pool: " + accId);

        JSONObject liveCfg = ResponsesGatewayOfflineTest.config(g);
        JSONObject zc = liveCfg.getJSONArray("providers").getJSONObject(0);
        check("zcode".equals(zc.getString("id")), "zcode provider created");
        check(zc.getJSONArray("keys").length() == 0, "ephemeral PAT is NOT mirrored into static keys[]");
        JSONObject storedAcc = zc.getJSONArray("accounts").getJSONObject(0);
        check(storedAcc.getBoolean("pat") && "ak-cn-1".equals(storedAcc.getString("patApiKeyId"))
                && "biz-secret-token-1".equals(storedAcc.getString("bizToken"))
                && "user-bigmodel-42".equals(storedAcc.getString("uid")),
                "PAT location, bizToken, and uid persisted");

        // providerHasCredential & AccountPoolPolicy.routingAccounts both accept PAT accounts!
        Method hasCred = GatewayServer.class.getDeclaredMethod("providerHasCredential", JSONObject.class);
        hasCred.setAccessible(true);
        check(Boolean.TRUE.equals(hasCred.invoke(g, zc)), "providerHasCredential recognizes PAT account");
        List<JSONObject> routed = AccountPoolPolicy.routingAccounts(zc);
        check(routed.size() == 1 && accId.equals(routed.get(0).getString("id")),
                "AccountPoolPolicy.routingAccounts includes PAT account");

        // Re-login with refreshed bizToken updates in place without duplicating.
        si.bizToken = "biz-secret-token-2";
        String accId2 = (String) addAccount.invoke(g, "bigmodel", si, "13800138000");
        JSONObject zcAfter = ResponsesGatewayOfflineTest.config(g).getJSONArray("providers").getJSONObject(0);
        check(accId.equals(accId2) && zcAfter.getJSONArray("accounts").length() == 1
                && "biz-secret-token-2".equals(zcAfter.getJSONArray("accounts").getJSONObject(0).getString("bizToken")),
                "re-login refreshes bizToken in place without duplication");

        // ConfigurationView redacts bizToken so it never leaks to UI.
        JSONObject masked = ConfigurationView.redact(ResponsesGatewayOfflineTest.config(g), "fixture-salt");
        String maskedText = masked.toString();
        check(!maskedText.contains("biz-secret-token-2") && !maskedText.contains("jwt-session-secret"),
                "ConfigurationView redacts bizToken and jwt");

        // AccountTransferCodec roundtrip preserves ZCode PAT without polluting token with session jwt.
        byte[] exported = AccountTransferCodec.export(ResponsesGatewayOfflineTest.config(g),
                java.util.Collections.singleton(0), 1_800_000_000_000L);
        AccountTransferCodec.Document parsed = AccountTransferCodec.parse(exported, "");
        check(parsed.entries.size() == 1 && parsed.entries.get(0).valid(),
                "ZCode PAT export parses cleanly: " + (parsed.entries.isEmpty() ? "empty" : parsed.entries.get(0).problem));
        JSONObject importedVal = parsed.entries.get(0).value;
        check(importedVal.optBoolean("pat", false)
                && "".equals(importedVal.optString("token", "non-empty"))
                && "biz-secret-token-2".equals(importedVal.optString("bizToken", ""))
                && "jwt-session-secret".equals(importedVal.optString("jwt", "")),
                "ZCode PAT roundtrip keeps token empty and preserves bizToken/jwt");

        // AccountTransferCodec rejects untrusted patOrigin and control chars in bizToken.
        JSONObject badOriginDoc = new JSONObject(new String(exported, "UTF-8"));
        badOriginDoc.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                .put("patOrigin", "https://evil.example");
        AccountTransferCodec.Document badOriginParsed = AccountTransferCodec.parse(badOriginDoc.toString().getBytes("UTF-8"), "");
        check(badOriginParsed.entries.size() == 1 && !badOriginParsed.entries.get(0).valid(),
                "AccountTransferCodec rejects untrusted patOrigin");
        JSONObject badBizDoc = new JSONObject(new String(exported, "UTF-8"));
        badBizDoc.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                .put("bizToken", "tok\r\nX-Injected: 1");
        AccountTransferCodec.Document badBizParsed = AccountTransferCodec.parse(badBizDoc.toString().getBytes("UTF-8"), "");
        check(badBizParsed.entries.size() == 1 && !badBizParsed.entries.get(0).valid(),
                "AccountTransferCodec rejects control chars in bizToken");

        // Re-login switching duplicate PAT account back to a static key clears PAT fields and sets token.
        ZCodeAuth.SignIn staticSi = new ZCodeAuth.SignIn();
        staticSi.pat = false;
        staticSi.key = "id.static-secret";
        staticSi.base = ZCodeAuth.BIGMODEL_BASE;
        staticSi.plan = "GLM Coding Pro";
        staticSi.jwt = "jwt-session-secret";
        staticSi.device = "dev-uuid-1";
        staticSi.uid = "user-bigmodel-42";
        String accId3 = (String) addAccount.invoke(g, "bigmodel", staticSi, "13800138000");
        JSONObject switched = ResponsesGatewayOfflineTest.config(g).getJSONArray("providers").getJSONObject(0)
                .getJSONArray("accounts").getJSONObject(0);
        check(accId.equals(accId3) && !ZCodeAuth.hasPatLocation(switched) && !switched.has("pat")
                && "id.static-secret".equals(switched.optString("token", "")),
                "re-login with static key clears old PAT fields and updates token");

        // P3 (#2): Static key -> PAT migration must prune old static key from zc.keys[] while keeping manual keys,
        // so AccountPoolPolicy.routingAccounts never revives the obsolete static key as a legacy-key slot.
        ResponsesGatewayOfflineTest.config(g).getJSONArray("providers").getJSONObject(0)
                .getJSONArray("keys").put("manual-independent.key");
        String accId4 = (String) addAccount.invoke(g, "bigmodel", si, "13800138000");
        JSONObject migratedZc = ResponsesGatewayOfflineTest.config(g).getJSONArray("providers").getJSONObject(0);
        String migratedKeys = migratedZc.getJSONArray("keys").toString();
        check(accId.equals(accId4)
                && !migratedKeys.contains("id.static-secret")
                && migratedKeys.contains("manual-independent.key"),
                "static->PAT migration removes obsolete mirrored key and preserves manual key: " + migratedKeys);
        List<JSONObject> migratedRouted = AccountPoolPolicy.routingAccounts(migratedZc);
        boolean revivedOldKey = false;
        for (JSONObject slot : migratedRouted) {
            if ("id.static-secret".equals(slot.optString("token", ""))) revivedOldKey = true;
        }
        check(!revivedOldKey && migratedRouted.size() == 2,
                "routingAccounts does not revive obsolete static key as legacy-key slot: " + migratedRouted.size());
    }

    private static void testZCodePatFailureFailsOverToHealthyAccount() throws Exception {
        ZCodeAuth.clearPatCacheForTests();
        Path dir = Files.createTempDirectory("zcode-pat-failover");
        UsageLedger.init(dir.toFile());
        JSONObject badPat = new JSONObject()
                .put("id", "zc_bad_pat").put("name", "Bad PAT").put("site", "bigmodel").put("token", "")
                .put("pat", true).put("patOrigin", ZCodeAuth.BIGMODEL_API)
                .put("patOrg", "org-bad").put("patProject", "proj-bad").put("patApiKeyId", "ak-bad")
                .put("bizToken", "expired-biz").put("enabled", true);
        JSONObject goodPat = new JSONObject()
                .put("id", "zc_good_pat").put("name", "Good PAT").put("site", "bigmodel").put("token", "")
                .put("pat", true).put("patOrigin", ZCodeAuth.BIGMODEL_API)
                .put("patOrg", "org-good").put("patProject", "proj-good").put("patApiKeyId", "ak-good")
                .put("bizToken", "healthy-biz").put("enabled", true);
        JSONObject zcProv = new JSONObject()
                .put("id", "zcode").put("name", "ZCode").put("protocol", "openai").put("enabled", true)
                .put("site", "bigmodel").put("baseUrl", ZCodeAuth.BIGMODEL_BASE)
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("keys", new JSONArray())
                .put("accounts", new JSONArray().put(badPat).put(goodPat));
        JSONObject cfg = new JSONObject()
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("setup", new JSONObject().put("done", true))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("failover", new JSONObject().put("enabled", true))
                .put("providers", new JSONArray().put(zcProv));
        GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
        RoutingAuditOfflineTest.file(gw, dir.resolve("config.json").toFile());
        AtomicInteger patBadCalls = new AtomicInteger(), patGoodCalls = new AtomicInteger(), chatCalls = new AtomicInteger();
        final String[] seenBearer = {""};
        ZCodeAuth.setPatTransportForTests((url, auth, body) -> {
            if ("Bearer expired-biz".equals(auth)) {
                patBadCalls.incrementAndGet();
                throw new ZCodeAuth.ServiceException(401, 401, 0);
            }
            patGoodCalls.incrementAndGet();
            return new JSONObject().put("accessToken", "pat-healthy-token").put("expiresIn", 600);
        });
        gw.setVendorConnectionsForTests(url -> {
            chatCalls.incrementAndGet();
            return new java.net.HttpURLConnection(new java.net.URL(url)) {
                final java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
                @Override public void setRequestProperty(String k, String v) { headers.put(k, v); }
                @Override public String getRequestProperty(String k) { return headers.get(k); }
                @Override public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
                @Override public void connect() { }
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public int getResponseCode() {
                    seenBearer[0] = headers.getOrDefault("Authorization", "");
                    return 200;
                }
                @Override public String getHeaderField(String name) {
                    return "Content-Type".equalsIgnoreCase(name) ? "application/json" : null;
                }
                @Override public java.io.InputStream getInputStream() {
                    String body = "{\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok-from-good\"},\"finish_reason\":\"stop\"}]}";
                    return new java.io.ByteArrayInputStream(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            };
        });
        try {
            String reqBody = new JSONObject().put("model", "zcode/GLM-5.3").put("stream", false)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString();
            fi.iki.elonen.NanoHTTPD.Response resp = gw.serve(
                    RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST", reqBody, "fixture-auth"));
            String respBody = ResponsesGatewayOfflineTest.read(resp.getData());
            resp.close();
            check(resp.getStatus().getRequestStatus() == 200 && respBody.contains("ok-from-good"),
                    "PAT exchange 401 on account 1 fails over cleanly to healthy account 2: " + resp.getStatus() + " " + respBody);
            check(patBadCalls.get() == 1 && patGoodCalls.get() == 1 && chatCalls.get() == 1
                    && "Bearer pat-healthy-token".equals(seenBearer[0]),
                    "account 1 failed before inference and account 2 served with healthy PAT: bad=" + patBadCalls.get()
                            + " good=" + patGoodCalls.get() + " chat=" + chatCalls.get() + " auth=" + seenBearer[0]);

            // When ALL accounts fail PAT exchange, returns 401 cleanly without looping.
            ZCodeAuth.clearPatCacheForTests();
            ZCodeAuth.setPatTransportForTests((url, auth, body) -> {
                throw new ZCodeAuth.ServiceException(401, 401, 0);
            });
            fi.iki.elonen.NanoHTTPD.Response allBad = gw.serve(
                    RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST", reqBody, "fixture-auth"));
            ResponsesGatewayOfflineTest.read(allBad.getData());
            allBad.close();
            check(allBad.getStatus().getRequestStatus() == 401 && chatCalls.get() == 1,
                    "all-PAT-failed pool returns 401 with zero inference calls: " + allBad.getStatus());
        } finally {
            ZCodeAuth.setPatTransportForTests(null);
            ZCodeAuth.clearPatCacheForTests();
            gw.retireForRestore();
        }
    }

    private static void testZCodeLoginFlowAndPollStateMachine() throws Exception {
        // 1. Login / site normalization including zai_cn (Z.ai China -> BigModel site)
        check("zai".equals(ZCodeAuth.normalizeLogin("zai")) && "zai".equals(ZCodeAuth.siteForLogin("zai")),
                "zai maps to zai");
        check("zai_cn".equals(ZCodeAuth.normalizeLogin("zai_cn")) && "bigmodel".equals(ZCodeAuth.siteForLogin("zai_cn")),
                "zai_cn maps to bigmodel API site");
        check("bigmodel".equals(ZCodeAuth.normalizeLogin("bigmodel")) && "bigmodel".equals(ZCodeAuth.siteForLogin("bigmodel")),
                "bigmodel maps to bigmodel");
        check("zai".equals(ZCodeAuth.normalizeLogin("unknown")) && "zai".equals(ZCodeAuth.normalizeLogin(null)),
                "unknown/null login falls back to zai");

        // 2. Direct cli/callback authorize_url is preserved untouched (no /app/oauth/login + zcode:// WebView fetch-abort rewrite)
        String bmOrig = "https://bigmodel.cn/login?appId=zcode&redirect=https://zcode.z.ai/api/v1/oauth/cli/callback/bigmodel&state=st1";
        String zaiCnOrig = "https://zchat.z.ai/api/oauth/authorize?client_id=cid&redirect_uri=https://zcode.z.ai/api/v1/oauth/cli/callback/zai_cn&state=st2&response_type=code";
        String bmResolved = ZCodeAuth.resolveAuthorizeUrl(bmOrig);
        String zaiCnResolved = ZCodeAuth.resolveAuthorizeUrl(zaiCnOrig);
        check(bmOrig.equals(bmResolved) && !bmResolved.contains("/app/oauth/login") && !bmResolved.contains("zcode://"),
                "BigModel authorize_url preserves direct cli/callback/bigmodel");
        check(zaiCnOrig.equals(zaiCnResolved) && !zaiCnResolved.contains("/app/oauth/login"),
                "zai_cn authorize_url preserves direct cli/callback/zai_cn");
        boolean rejectedBadScheme = false;
        try { ZCodeAuth.resolveAuthorizeUrl("http://bigmodel.cn/login"); } catch (Exception expected) { rejectedBadScheme = true; }
        check(rejectedBadScheme, "non-https authorize_url rejected");

        // 3. Fatal poll error classification (HTTP 200 code 3004 invalid_flow vs 3002 rate-limit vs 502/429)
        check(ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(200, 3004, 0)),
                "HTTP 200 business code 3004 (invalid_flow) is fatal");
        check(ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(404, 404, 0)),
                "HTTP 404 is fatal");
        check(!ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(200, 3002, 5000)),
                "business code 3002 (rate limited) is NOT fatal");
        check(!ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(429, 0, 5000)),
                "HTTP 429 is NOT fatal");
        check(!ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(408, 0, 0)),
                "HTTP 408 timeout is NOT fatal");
        check(!ZCodeAuth.isFatalPollError(new ZCodeAuth.ServiceException(502, 0, 0)),
                "HTTP 502 is NOT fatal");
        check(!ZCodeAuth.isFatalPollError(new IOException("network blip")),
                "IOException is NOT fatal");

        // 4. poll() end-to-end state machine: 3004 invalid_flow immediately stops & evicts flow
        ZCodeAuth.clearFlowsForTests();
        long now = 1_800_000_000_000L;
        ZCodeAuth.Flow f3004 = new ZCodeAuth.Flow();
        f3004.flowId = "flow-3004";
        f3004.login = "bigmodel";
        f3004.site = "bigmodel";
        f3004.device = "dev-1";
        f3004.pollAuth = "Bearer p1";
        f3004.deadline = now + 60_000L;
        ZCodeAuth.putFlowForTests(f3004);
        ZCodeAuth.PollResult r3004 = ZCodeAuth.poll("flow-3004",
                flow -> { throw new ZCodeAuth.ServiceException(200, 3004, 0); },
                (site, token, jwt, dev) -> { throw new AssertionError("must not resolve signIn"); },
                () -> now);
        check("failed".equals(r3004.status) && !ZCodeAuth.hasFlowForTests("flow-3004")
                        && r3004.error != null && r3004.error.contains("失效"),
                "code 3004 invalid_flow terminates polling immediately and removes flow");

        // Rate limit 3002 keeps polling (pending + flow retained)
        ZCodeAuth.Flow f3002 = new ZCodeAuth.Flow();
        f3002.flowId = "flow-3002";
        f3002.login = "bigmodel";
        f3002.site = "bigmodel";
        f3002.device = "dev-2";
        f3002.pollAuth = "Bearer p2";
        f3002.deadline = now + 60_000L;
        ZCodeAuth.putFlowForTests(f3002);
        ZCodeAuth.PollResult r3002 = ZCodeAuth.poll("flow-3002",
                flow -> { throw new ZCodeAuth.ServiceException(200, 3002, 2000); },
                (site, token, jwt, dev) -> { throw new AssertionError("must not resolve signIn"); },
                () -> now);
        check("pending".equals(r3002.status) && ZCodeAuth.hasFlowForTests("flow-3002"),
                "code 3002 keeps flow pending");

        // zai_cn ready with linked bigmodel.access_token resolves against site="bigmodel"
        ZCodeAuth.Flow fCn = new ZCodeAuth.Flow();
        fCn.flowId = "flow-zai-cn-ok";
        fCn.login = "zai_cn";
        fCn.site = "bigmodel";
        fCn.device = "dev-cn";
        fCn.pollAuth = "Bearer p-cn";
        fCn.deadline = now + 60_000L;
        ZCodeAuth.putFlowForTests(fCn);
        final String[] resolvedSite = {""};
        final String[] resolvedTok = {""};
        ZCodeAuth.PollResult rCnOk = ZCodeAuth.poll("flow-zai-cn-ok",
                flow -> new JSONObject()
                        .put("status", "ready")
                        .put("token", "zcode-jwt-cn")
                        .put("user", new JSONObject().put("email", "13900139000@phone.local").put("id", "uid-cn-1"))
                        .put("bigmodel", new JSONObject().put("access_token", "bm-linked-tok")),
                (site, token, jwt, dev) -> {
                    resolvedSite[0] = site;
                    resolvedTok[0] = token;
                    ZCodeAuth.SignIn si = new ZCodeAuth.SignIn();
                    si.base = ZCodeAuth.BIGMODEL_BASE;
                    si.key = "id.secret";
                    si.jwt = jwt;
                    si.device = dev;
                    return si;
                },
                () -> now);
        check("ready".equals(rCnOk.status) && "bigmodel".equals(resolvedSite[0]) && "bm-linked-tok".equals(resolvedTok[0])
                        && "13900139000".equals(rCnOk.account) && "uid-cn-1".equals(rCnOk.uid)
                        && ZCodeAuth.hasFlowForTests("flow-zai-cn-ok"),
                "zai_cn resolves linked BigModel token and retains it until persistence");
        ZCodeAuth.PollResult readyAgain = ZCodeAuth.poll("flow-zai-cn-ok",
                flow -> { throw new AssertionError("retried upstream poll"); },
                (site, token, jwt, dev) -> { throw new AssertionError("retried upstream sign-in"); }, () -> now);
        check(readyAgain == rCnOk, "local save retry must reuse the ready credential");
        fCn.complete(new JSONObject().put("ok", true).put("status", "ready"));
        check(fCn.ready == null && fCn.pollAuth.isEmpty() && fCn.receipt.optBoolean("ok"),
                "a saved flow must retain only its receipt");

        // zai_cn ready WITHOUT linked bigmodel token fails cleanly with actionable message
        ZCodeAuth.Flow fCnUnlinked = new ZCodeAuth.Flow();
        fCnUnlinked.flowId = "flow-zai-cn-unlinked";
        fCnUnlinked.login = "zai_cn";
        fCnUnlinked.site = "bigmodel";
        fCnUnlinked.device = "dev-cn2";
        fCnUnlinked.pollAuth = "Bearer p-cn2";
        fCnUnlinked.deadline = now + 60_000L;
        ZCodeAuth.putFlowForTests(fCnUnlinked);
        ZCodeAuth.PollResult rCnUnlinked = ZCodeAuth.poll("flow-zai-cn-unlinked",
                flow -> new JSONObject()
                        .put("status", "ready")
                        .put("token", "zcode-jwt-only")
                        .put("user", new JSONObject().put("id", "uid-cn-2")),
                (site, token, jwt, dev) -> { throw new AssertionError("unlinked zai_cn must not call signIn"); },
                () -> now);
        check("failed".equals(rCnUnlinked.status) && !ZCodeAuth.hasFlowForTests("flow-zai-cn-unlinked")
                        && rCnUnlinked.error != null && rCnUnlinked.error.contains("BigModel"),
                "unlinked zai_cn returns actionable failure without polluting pool");
        ZCodeAuth.clearFlowsForTests();

        // 5. WebView pageHint detects region redirect to zchat.z.ai workbench & cli/callback completion
        check(ZCodeAuth.pageHint("zai", "https://zchat.z.ai/").contains("登录 Z.ai 国内"),
                "zai redirected to zchat.z.ai workbench emits CN guidance");
        check(ZCodeAuth.pageHint("zai", "https://chat.z.ai/").contains("工作台首页"),
                "zai stuck on chat.z.ai workbench emits guidance");
        check(ZCodeAuth.pageHint("zai", "https://chat.z.ai/auth?response_type=code&client_id=x").isEmpty(),
                "normal chat.z.ai/auth page emits no warning");
        check(ZCodeAuth.pageHint("zai_cn", "https://zchat.z.ai/auth?response_type=code&client_id=x").isEmpty(),
                "normal zchat.z.ai/auth page emits no warning");
        check(ZCodeAuth.pageHint("bigmodel", "https://zcode.z.ai/api/v1/oauth/cli/callback/bigmodel?authCode=a&state=b").contains("授权回调已送达"),
                "cli/callback page emits callback-received hint");

        // 6. GatewayAccessCatalog includes pure PAT ZCode pools (no static keys) while preserving giftOnly and enabled gates
        JSONObject patWithPlan = patAccount("raw-biz").put("plan", "GLM Coding Pro");
        JSONObject cfgPurePat = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode")
                .put("name", "ZCode")
                .put("protocol", "openai")
                .put("enabled", true)
                .put("keys", new JSONArray())
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("accounts", new JSONArray().put(patWithPlan))));
        JSONObject catPurePat = GatewayAccessCatalog.build(cfgPurePat, now, null);
        JSONArray itemsPurePat = catPurePat.getJSONArray("models");
        check(itemsPurePat.length() == 1 && "zcode/GLM-5.3".equals(itemsPurePat.getJSONObject(0).getString("id")),
                "pure PAT ZCode Coding Plan pool appears in GatewayAccessCatalog: " + catPurePat);

        JSONObject patDisabled = patAccount("raw-biz").put("plan", "GLM Coding Pro").put("enabled", false);
        JSONObject cfgDisabledPat = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode")
                .put("name", "ZCode")
                .put("protocol", "openai")
                .put("enabled", true)
                .put("keys", new JSONArray())
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("accounts", new JSONArray().put(patDisabled))));
        check(GatewayAccessCatalog.build(cfgDisabledPat, now, null).getJSONArray("models").length() == 0,
                "disabled pure PAT ZCode account is NOT exposed in GatewayAccessCatalog");

        JSONObject patGiftOnly = patAccount("raw-biz").put("plan", "").put("jwt", "zcode-jwt");
        JSONObject cfgGiftOnly = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode")
                .put("name", "ZCode")
                .put("protocol", "openai")
                .put("enabled", true)
                .put("keys", new JSONArray())
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("accounts", new JSONArray().put(patGiftOnly))));
        check(GatewayAccessCatalog.build(cfgGiftOnly, now, (jwt, dev) -> null).getJSONArray("models").length() == 0,
                "giftOnly ZCode PAT account with unknown gift balance still hides paid-only models");
    }

    public static void main(String[] args) throws Exception {
        testVersionAndEnvelope();
        testUserIdentityFormatting();
        testPatFetchAndCache();
        testPatRenewalBoundaries();
        testGatewayPatPoolingAndRedaction();
        testZCodePatFailureFailsOverToHealthyAccount();
        testZCodeLoginFlowAndPollStateMachine();
        System.out.println("ZCodePatAndVersionOfflineTest PASS: " + checks + " checks");
    }
}
