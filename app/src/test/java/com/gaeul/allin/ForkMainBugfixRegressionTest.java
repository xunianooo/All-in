package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Regression tests for the fork main bugfix batch (Trae v5, WorkBuddy demote, priority CAS, Qoder/Doubao checkin). */
public final class ForkMainBugfixRegressionTest {
    private static int checks;
    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new RuntimeException(cause);
        }
    }

    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    // ================= 1. Priority CAS & TraeControl.replace =================

    private static void priorityDoesNotInvalidateRefresh() throws Exception {
        JSONObject account = new JSONObject().put("id", "a").put("enabled", true).put("token", "t1").put("generation", "g1");
        JSONObject p = new JSONObject().put("id", "trae-cn").put("enabled", true).put("accounts", new JSONArray().put(account));
        JSONObject cfg = new JSONObject().put("providers", new JSONArray().put(p));
        AccountGenerations gens = new AccountGenerations();
        gens.observe(cfg);
        long rev = gens.revision("trae-cn", "id:a"), inc = gens.incarnation("trae-cn", "id:a");
        account.put("priority", 7);
        gens.observe(cfg);
        check(gens.revision("trae-cn", "id:a") == rev && gens.incarnation("trae-cn", "id:a") == inc,
                "priority change must not bump account generation/epoch");
        account.put("token", "t2");
        gens.observe(cfg);
        check(gens.revision("trae-cn", "id:a") != rev, "token change still bumps generation");
        check(AccountGenerations.sameExceptLabel(account, new JSONObject(account.toString()).put("priority", 3).put("label", "x")),
                "sameExceptLabel ignores label and priority");

        TraeControlOfflineTest.H h = new TraeControlOfflineTest.H();
        TraeControl control = new TraeControl(h);
        try {
            Field f = TraeControl.class.getDeclaredField("store");
            f.setAccessible(true);
            TraeAccounts.Store store = (TraeAccounts.Store) f.get(control);
            JSONObject expected = store.current("a");
            JSONObject next = new JSONObject(expected.toString()).put("token", "rotated-token");
            // User changes priority while refresh HTTP is in flight.
            h.account().put("priority", 5);
            store.replace("a", expected, next);
            check("rotated-token".equals(h.account().optString("token")), "refresh persists after concurrent priority edit");
            check(h.account().optInt("priority", -1) == 5, "refresh preserves live priority instead of stale copy");
        } finally {
            control.close();
        }
    }

    // ================= 2. Doubao retryBlocked + done credit note + Raccoon UI =================

    private static void doubaoRetryBlockedAndDoneNote() throws Exception {
        JSONObject a = new JSONObject().put("id", "d1").put("cookie", "cookie-secret").put("enabled", true);
        CheckinCenterRegressionTest.Host host = new CheckinCenterRegressionTest.Host(
                new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "doubao-work").put("enabled", true).put("accounts", new JSONArray().put(a)))));
        long[] clock = {1794564000000L};
        AtomicInteger calls = new AtomicInteger();
        CheckinCenter.Transport transport = new CheckinCenter.Transport() {
            @Override public JSONObject checkin(String provider, JSONObject account) {
                calls.incrementAndGet();
                return new JSONObject().put("outcome", "failed").put("safeToRetry", true)
                        .put("retryBlocked", true).put("reasonCode", "doubao_daily_checkin_failed")
                        .put("message", "official_rejected 710010702");
            }
        };
        try (CheckinCenter center = new CheckinCenter(host, transport, () -> clock[0])) {
            center.runOne("doubao-work", "d1", true);
            clock[0] += 31 * 60000L;
            center.runOne("doubao-work", "d1", true);
            check(calls.get() == 1, "doubao retryBlocked survives safeResult and blocks auto claim after 31m");
        }
        CheckinCenter dummy = new CheckinCenter(null, null);
        try {
            Method m = CheckinCenter.class.getDeclaredMethod("operationResult", String.class, String.class, String.class, JSONObject.class);
            m.setAccessible(true);
            JSONObject done = new JSONObject().put("verified", true).put("outcome", "done").put("credit", 20);
            JSONObject receipt = (JSONObject) m.invoke(dummy, "doubao-work", "d1", "fp", done);
            String note = receipt.optString("message");
            check(note.contains("20") && !note.contains("本次领取") && note.contains("今日已签到"),
                    "doubao done with credit is not worded as newly claimed: " + note);
        } finally {
            dummy.close();
        }
        Path dashPath = Files.exists(Path.of("src/main/assets/dashboard.html"))
                ? Path.of("src/main/assets/dashboard.html") : Path.of("app/src/main/assets/dashboard.html");
        String dashboard = new String(Files.readAllBytes(dashPath), StandardCharsets.UTF_8);
        check(dashboard.contains("raccoonClaimable=a.provider==='raccoon'&&a.claimPossible===true&&a.retryBlocked!==true"),
                "raccoonClaimable respects retryBlocked");
    }

    // ================= 3. Qoder cross-day fence & legacy false success =================

    private static long dayStart(long now) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("GMT+08:00"));
        c.setTimeInMillis(now);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static void qoderLegacyAndCrossDay() throws Exception {
        for (int http : new int[]{200, 409}) {
            final String responseBody = http == 200 ? "{}" : "{\"failureCode\":\"CAMPAIGN_NOT_ACTIVE\"}";
            GatewayServer.VendorConnectionFactory factory = url -> new HttpURLConnection(new URL(url)) {
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() { }
                @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public int getResponseCode() { return http; }
                @Override public InputStream getInputStream() { return new java.io.ByteArrayInputStream(bytes(responseBody)); }
                @Override public InputStream getErrorStream() { return new java.io.ByteArrayInputStream(bytes(responseBody)); }
            };
            JSONObject acct = new JSONObject().put("id", "q").put("deviceToken", "dev-token");
            boolean threw = false;
            try {
                QoderCheckin.claim(acct, QoderCheckin.LEGACY_CAMPAIGN_ID, factory);
            } catch (IOException expected) {
                threw = true;
            }
            check(threw, "legacy claim rejects false success for HTTP " + http);
        }
        GatewayServer.VendorConnectionFactory alreadyFactory = url -> new HttpURLConnection(new URL(url)) {
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() { }
            @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            @Override public int getResponseCode() { return 409; }
            @Override public InputStream getInputStream() { return new java.io.ByteArrayInputStream(bytes("{\"result\":\"ALREADY_CLAIMED\"}")); }
            @Override public InputStream getErrorStream() { return new java.io.ByteArrayInputStream(bytes("{\"result\":\"ALREADY_CLAIMED\"}")); }
        };
        JSONObject already = QoderCheckin.claim(new JSONObject().put("deviceToken", "dev-token"), QoderCheckin.LEGACY_CAMPAIGN_ID, alreadyFactory);
        check("done".equals(already.optString("outcome")) && already.optBoolean("verified"), "ALREADY 409 still reports done");

        JSONObject account = new JSONObject().put("id", "q1").put("deviceToken", "dev-token").put("enabled", true);
        CheckinCenterRegressionTest.Host host = new CheckinCenterRegressionTest.Host(
                new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "qoder_cn").put("enabled", true).put("accounts", new JSONArray().put(account)))));
        long day1Noon = dayStart(1794564000000L) + 12 * 3600_000L;
        long[] clock = {day1Noon};
        AtomicInteger claims = new AtomicInteger();
        CheckinCenter.Transport transport = new CheckinCenter.Transport() {
            @Override public JSONObject checkin(String provider, JSONObject a) { throw new IllegalStateException("not used"); }
            @Override public JSONObject status(String provider, JSONObject a) {
                long start = dayStart(clock[0]), end = CheckinCenter.nextDay(clock[0]);
                return new JSONObject().put("outcome", "claimable").put("claimPossible", true).put("verified", false)
                        .put("campaignId", QoderCheckin.LEGACY_CAMPAIGN_ID).put("campaignStart", start).put("campaignEnd", end);
            }
            @Override public JSONObject claimQoder(JSONObject a, String campaign) {
                claims.incrementAndGet();
                return new JSONObject().put("outcome", "claimed").put("verified", true).put("credit", 100);
            }
        };
        try (CheckinCenter center = new CheckinCenter(host, transport, () -> clock[0])) {
            center.qoderCampaign("q1", null);
            center.qoderCampaign("q1", QoderCheckin.LEGACY_CAMPAIGN_ID);
            check(claims.get() == 1, "day 1 legacy claim executed");
            clock[0] = CheckinCenter.nextDay(day1Noon) + 3600_000L;
            center.qoderCampaign("q1", null);
            JSONObject row = center.snapshot().getJSONArray("accounts").getJSONObject(0);
            check("claimable".equals(row.optString("outcome")) && row.optBoolean("claimPossible") && !row.optBoolean("retryBlocked"),
                    "next day status is claimable, not locked by previous day's constant fenceId: " + row);
            center.qoderCampaign("q1", QoderCheckin.LEGACY_CAMPAIGN_ID);
            check(claims.get() == 2, "next day legacy claim is not permanently blocked");
        }
    }

    // ================= 4. Gateway instance: WorkBuddy re-login demote & Trae 4008 clear =================

    private static void demoteLifecycle() throws Exception {
        JSONObject old = new JSONObject().put("id", "wb_1").put("uid", "wb-uid").put("type", "token")
                .put("token", "old-token").put("access", "old-access").put("refresh", "old-refresh")
                .put("domain", "copilot.tencent.com").put("enabled", true);
        JSONObject wbProvider = new JSONObject().put("id", "workbuddy").put("enabled", true).put("protocol", "openai")
                .put("baseUrl", "https://copilot.tencent.com/v2").put("models", new JSONArray().put("auto"))
                .put("keys", new JSONArray()).put("accounts", new JSONArray().put(old));
        JSONObject cfg = new JSONObject().put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("network", new JSONObject().put("mode", "direct"))
                .put("providers", new JSONArray().put(wbProvider));
        GatewayServer inner = RoutingSetupOfflineTest.server(cfg);
        Path dir = Files.createTempDirectory("wb-relogin-");
        FileHack.setConfigFile(inner, dir.resolve("config.json").toFile());
        Files.write(dir.resolve("config.json"), bytes(cfg.toString()));

        call(inner, "demoteAccount", new Class<?>[]{String.class, String.class, long.class},
                "workbuddy", "wb_1", System.currentTimeMillis() + 24 * 3600_000L);
        Field demoteField = GatewayServer.class.getDeclaredField("accountDemoteUntil");
        demoteField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> map = (Map<String, Long>) demoteField.get(inner);
        check(map.containsKey("workbuddy:wb_1"), "precondition: 24h demote recorded for slot wb_1");

        JSONObject incoming = new JSONObject().put("name", "relogin").put("uid", "wb-uid").put("type", "token")
                .put("token", "new-token").put("access", "new-access").put("refresh", "new-refresh")
                .put("domain", "copilot.tencent.com");
        String savedId = (String) call(inner, "addWorkBuddyAccount", new Class<?>[]{String.class, JSONObject.class}, "workbuddy", incoming);
        check("wb_1".equals(savedId), "re-login reuses existing account slot: " + savedId);
        check(!map.containsKey("workbuddy:wb_1"), "re-login clears 24h demote on reused slot");

        // Trae 4008 30-min demote cleared by confirmed positive credit balance refresh.
        call(inner, "demoteAccount", new Class<?>[]{String.class, String.class, long.class},
                "trae-cn", "trae-1", System.currentTimeMillis() + 30 * 60_000L);
        check(map.containsKey("trae-cn:trae-1"), "precondition: Trae 4008 demote recorded");
        long now = System.currentTimeMillis();
        JSONObject pack = new JSONObject()
                .put("entitlement_base_info", new JSONObject().put("quota", new JSONObject().put("credits_limit", 100)).put("end_time", (now + 86400000L) / 1000))
                .put("usage", new JSONObject().put("credits_amount", 10));
        JSONObject usage = new JSONObject().put("user_entitlement_pack_list", new JSONArray().put(pack));
        call(inner, "traeCreditSummary", new Class<?>[]{String.class, JSONObject.class, long.class}, "trae-1", usage, now);
        check(!map.containsKey("trae-cn:trae-1"), "positive balance refresh lifts Trae 4008 demote");

        inner.retireForRestore();
    }

    private static final class FileHack {
        static void setConfigFile(GatewayServer inner, java.io.File file) throws Exception {
            setField(inner, "configFile", file);
        }
    }

    // ================= 5. Real loopback HTTP Trae v5 tests =================

    private static final class V5Upstream implements AutoCloseable {
        final ServerSocket server;
        final Thread thread;
        final AtomicInteger count = new AtomicInteger();
        final AtomicInteger modeCalls = new AtomicInteger();
        final List<String> bodies = new ArrayList<>();
        volatile String mode = "ok";
        volatile int failFirst;
        volatile int uploadUrlCalls, putBytes, commitCalls;
        final java.util.concurrent.CountDownLatch queueGate = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch queueSent = new java.util.concurrent.CountDownLatch(1);
        volatile boolean holdQueueMode;
        volatile Throwable failure;

        V5Upstream() throws Exception {
            server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket s = server.accept();
                        Thread t = new Thread(() -> handle(s));
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        if (!server.isClosed()) failure = e;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void handle(Socket s) {
            try (Socket c = s) {
                c.setSoTimeout(10000);
                InputStream in = c.getInputStream();
                ByteArrayOutputStream h = new ByteArrayOutputStream();
                int state = 0, x;
                while (state < 4 && (x = in.read()) != -1) {
                    h.write(x);
                    state = state == 0 && x == 13 ? 1 : state == 1 && x == 10 ? 2 : state == 2 && x == 13 ? 3 : state == 3 && x == 10 ? 4 : 0;
                }
                String header = h.toString("UTF-8");
                String path = header.split(" ")[1];
                int len = 0;
                for (String line : header.split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) len = Integer.parseInt(line.substring(15).trim());
                }
                byte[] data = new byte[len];
                int pos = 0, n;
                while (pos < len && (n = in.read(data, pos, len - pos)) != -1) pos += n;
                String body = new String(data, StandardCharsets.UTF_8);
                synchronized (bodies) { bodies.add(body); }
                count.incrementAndGet();
                String m = mode;
                synchronized (this) { if (failFirst > 0) { failFirst--; m = "err-5900000"; } }
                int mc = modeCalls.incrementAndGet();
                int status = 200;
                String ct = "text/event-stream";
                String out;
                String rc = "event: request_completion\ndata: {\"status\":\"completed\",\"finish_reason\":\"stop\"}\n\n";
                switch (m) {
                    case "ok": out = "event: output_text_delta\ndata: {\"delta\":\"你好\"}\n\n" + rc; break;
                    case "ok-json": out = "event: output_text_delta\ndata: {\"delta\":\"{\\\"a\\\":1}\"}\n\n" + rc; break;
                    case "not-json": out = "event: output_text_delta\ndata: {\"delta\":\"not json\"}\n\n" + rc; break;
                    case "eof-silent": out = "event: context_config\ndata: {\"context_id\":\"c1\"}\n\n"; break;
                    case "eof-partial": out = "event: output_text_delta\ndata: {\"delta\":\"partial\"}\n\n"; break;
                    case "empty-completed": out = rc; break;
                    case "reason-only":
                        out = "event: reasoning_delta\ndata: {\"delta\":\"We need answer...\"}\n\n"
                                + "event: request_completion\ndata: {\"status\":\"completed\"}\n\n";
                        break;
                    case "reason-only-then-ok":
                        out = mc == 1
                                ? "event: reasoning_delta\ndata: {\"delta\":\"We need answer...\"}\n\n" + "event: request_completion\ndata: {\"status\":\"completed\"}\n\n"
                                : "event: output_text_delta\ndata: {\"delta\":\"补问后的最终答案\"}\n\n" + rc;
                        break;
                    case "failed-completion": out = "event: request_completion\ndata: {\"status\":\"failed\",\"message\":\"model boom\"}\n\n"; break;
                    case "tool-despite-none":
                        out = "event: tool_call_delta\ndata: {\"tool_call_id\":\"tc1\",\"tool_name\":\"read\",\"arguments_delta\":\"{}\"}\n\n"
                                + "event: output_text_delta\ndata: {\"delta\":\"纯文本回答\"}\n\n" + rc;
                        break;
                    case "http401": status = 401; ct = "application/json"; out = "{\"code\":1001,\"message\":\"bad token\"}"; break;
                    case "err-5900000": status = 500; ct = "application/json"; out = "{\"code\":5900000,\"message\":\"backend busy\"}"; break;
                    case "rate4011": out = "event: error\ndata: {\"code\":4011,\"message\":\"rate limit\"}\n\n"; break;
                    default: out = "event: output_text_delta\ndata: {\"delta\":\"你好\"}\n\n" + rc;
                }
                if (path.equals("/api/ide/v1/get_resource_upload_url")) {
                    uploadUrlCalls++;
                    String respBody = "{\"data\":{\"store_infos\":[{\"store_uri\":\"tos/obj-" + uploadUrlCalls + ".png\",\"auth\":\"up-auth\"}],\"session_key\":\"sk-1\",\"upload_hosts\":[\"http://127.0.0.1:" + server.getLocalPort() + "\"]}}";
                    byte[] rb = bytes(respBody);
                    c.getOutputStream().write(bytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n"));
                    c.getOutputStream().write(rb); c.getOutputStream().flush();
                    return;
                }
                if (path.startsWith("/tos/")) {
                    putBytes += len;
                    byte[] rb = bytes("{}");
                    c.getOutputStream().write(bytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n"));
                    c.getOutputStream().write(rb); c.getOutputStream().flush();
                    return;
                }
                if (path.equals("/api/ide/v1/commit_resource_upload_result")) {
                    commitCalls++;
                    byte[] rb = bytes("{\"data\":{\"override_resource_id\":\"img-override-123\"}}");
                    c.getOutputStream().write(bytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + rb.length + "\r\nConnection: close\r\n\r\n"));
                    c.getOutputStream().write(rb); c.getOutputStream().flush();
                    return;
                }
                if (path.contains("/api/ide/")) {
                    status = 200; ct = "application/json"; out = "{\"function_configs\":[]}";
                }
                if ("hold-queue".equals(m)) {
                    String qPart = "event: queue_begin\ndata: {}\n\n"
                            + "event: request_wait_in_queue\ndata: {\"position\":88,\"message\":\"Too many current requests\"}\n\n";
                    OutputStream qos = c.getOutputStream();
                    qos.write(bytes("HTTP/1.1 200 Fixture\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n"));
                    qos.write(bytes(qPart));
                    qos.flush();
                    queueSent.countDown();
                    try { queueGate.await(6, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    qos.write(bytes("event: output_text_delta\ndata: {\"delta\":\"排队后的回答\"}\n\n" + rc));
                    qos.flush();
                    return;
                }
                byte[] outBytes = bytes(out);
                OutputStream os = c.getOutputStream();
                os.write(bytes("HTTP/1.1 " + status + " Fixture\r\nContent-Type: " + ct + "\r\nContent-Length: " + outBytes.length + "\r\nConnection: close\r\n\r\n"));
                os.write(outBytes);
                os.flush();
            } catch (Throwable ignored) {
                // Client disconnects on aborting failed streams are expected.
            }
        }

        int delta(AtomicInteger before) { return count.get() - before.get(); }

        public void close() throws Exception {
            server.close();
            thread.join(2000);
            if (failure != null) throw new AssertionError("v5 upstream failure", failure);
        }
    }

    private static final class V5Gateway extends NanoHTTPD implements AutoCloseable {
        final GatewayServer inner;
        V5Gateway(JSONObject config, Path dir, int upstreamPort) throws Exception {
            super("127.0.0.1", 0);
            inner = RoutingSetupOfflineTest.server(config);
            setField(inner, "configFile", dir.resolve("config.json").toFile());
            setField(inner, "groupTurns", new ConcurrentHashMap<String, Integer>());
            Files.write(dir.resolve("config.json"), bytes(config.toString()));
            inner.setTraeOriginForTests("http://127.0.0.1:" + upstreamPort);
            start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        }
        @Override public Response serve(IHTTPSession s) { return inner.serve(s); }
        @Override protected boolean useGzipWhenAccepted(Response r) { return inner.useGzipWhenAccepted(r); }
        public void close() { stop(); inner.retireForRestore(); }
    }

    private static final class Reply { int status; String body; }

    private static Reply chatFresh(V5Gateway g, JSONObject payload) throws Exception {
        Field f = GatewayServer.class.getDeclaredField("RESTS");
        f.setAccessible(true);
        ((Map<?, ?>) f.get(null)).clear();
        for (Field df : GatewayServer.class.getDeclaredFields()) {
            String dn = df.getName().toLowerCase(Locale.ROOT);
            if (!java.lang.reflect.Modifier.isStatic(df.getModifiers()) && java.util.Map.class.isAssignableFrom(df.getType())
                    && (dn.contains("cooldown") || dn.contains("refusal") || dn.contains("demote") || dn.contains("rest") || dn.contains("preflight"))) {
                df.setAccessible(true);
                Object v = df.get(g.inner);
                if (v instanceof Map) ((Map<?, ?>) v).clear();
            }
        }
        return chat(g, payload);
    }

    private static Reply chat(V5Gateway g, JSONObject payload) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + g.getListeningPort() + "/v1/chat/completions").openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setRequestProperty("Authorization", "Bearer fixture-auth");
        c.setRequestProperty("Content-Type", "application/json");
        c.setDoOutput(true);
        try (OutputStream os = c.getOutputStream()) { os.write(bytes(payload.toString())); }
        Reply r = new Reply();
        r.status = c.getResponseCode();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) try (InputStream i = in) {
            byte[] b = new byte[4096]; int n;
            while ((n = i.read(b)) != -1) out.write(b, 0, n);
        }
        r.body = out.toString("UTF-8");
        c.disconnect();
        return r;
    }

    private static JSONObject getJson(V5Gateway g, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + g.getListeningPort() + path).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        c.setRequestMethod("GET");
        c.setRequestProperty("Authorization", "Bearer " + GatewayManagementCredential.get());
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) try (InputStream i = in) {
            byte[] b = new byte[4096]; int n;
            while ((n = i.read(b)) != -1) out.write(b, 0, n);
        }
        c.disconnect();
        if (status != 200) throw new AssertionError("GET " + path + " status " + status + ": " + out.toString("UTF-8"));
        return new JSONObject(out.toString("UTF-8"));
    }

    private static JSONObject simpleChat(boolean stream) {
        return new JSONObject().put("model", "trae-cn/fixture").put("stream", stream)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello")));
    }

    private static void traeV5EndToEnd() throws Exception {
        try (V5Upstream up = new V5Upstream()) {
            JSONObject meta = new JSONObject().put("function", "chat_v3").put("modelName", "fixture__dev").put("multimodal", true).put("maxOutput", 4096);
            JSONObject modelMeta = new JSONObject().put("fixture", meta);
            JSONObject account = TraeDevice.create().put("id", "account-v5-test").put("generation", "gen-v5")
                    .put("token", "synthetic-v5-token").put("refresh", "synthetic-v5-refresh")
                    .put("expires", System.currentTimeMillis() + 86400000L).put("uid", "v5-uid").put("name", "fixture").put("enabled", true)
                    .put("models", new JSONArray().put("fixture")).put("modelMeta", modelMeta);
            JSONObject trae = new JSONObject().put("id", "trae-cn").put("status", "ported").put("protocol", "trae").put("enabled", true)
                    .put("baseUrl", "http://evil.invalid").put("keys", new JSONArray().put("synthetic-v5-token"))
                    .put("models", new JSONArray().put("fixture")).put("modelMeta", modelMeta).put("accounts", new JSONArray().put(account));
            JSONObject config = new JSONObject().put("server", new JSONObject().put("authKey", "fixture-auth"))
                    .put("setup", new JSONObject().put("done", true)).put("privacy", new JSONObject().put("enabled", false))
                    .put("routing", new JSONObject().put("groupsEnabled", false))
                    .put("failover", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(trae));
            Path dir = Files.createTempDirectory("trae-v5-test-");
            try (V5Gateway gw = new V5Gateway(config, dir, up.server.getLocalPort())) {
                // Normal v5 completion works.
                up.mode = "ok"; int before = up.count.get();
                Reply r = chatFresh(gw, simpleChat(false));
                check(r.status == 200 && r.body.contains("你好") && (up.count.get() - before) == 1, "v5 normal reply once: " + r.status + " " + r.body);

                // Post-send EOF / empty response / status:failed must NOT fake 200 and must NOT retry agent_type 3 times.
                for (String mode : new String[]{"eof-silent", "eof-partial", "failed-completion"}) {
                    up.mode = mode; before = up.count.get();
                    r = chatFresh(gw, simpleChat(false));
                    check(r.status != 200 && (up.count.get() - before) == 1, mode + " must fail once without fake 200/retry: status=" + r.status + " calls=" + (up.count.get() - before));
                }
                // Empty completion triggers ONE automatic follow-up; if still empty -> error, exactly 2 upstream calls.
                up.mode = "empty-completed"; before = up.count.get();
                r = chatFresh(gw, simpleChat(false));
                check(r.status != 200 && (up.count.get() - before) == 2, "empty completion does one bounded follow-up then fails: " + r.status + " calls=" + (up.count.get() - before));

                // Plan A: reasoning-only -> automatic follow-up yields real answer (non-stream).
                up.mode = "reason-only-then-ok"; up.modeCalls.set(0); before = up.count.get();
                r = chatFresh(gw, simpleChat(false));
                check(r.status == 200 && r.body.contains("补问后的最终答案") && (up.count.get() - before) == 2,
                        "reason-only non-stream auto follow-up produces answer once: " + r.status + " " + r.body);
                String fText = new JSONObject(up.bodies.get(up.bodies.size() - 1)).getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0).getString("text_content");
                check(fText.contains("Gateway follow-up"), "follow-up request carries explicit instruction");

                // Plan A: reasoning-only -> automatic follow-up yields real answer (streaming, normal [DONE], no error frame).
                up.mode = "reason-only-then-ok"; up.modeCalls.set(0); before = up.count.get();
                r = chatFresh(gw, simpleChat(true));
                check(r.status == 200 && r.body.contains("补问后的最终答案") && r.body.contains("[DONE]") && !r.body.contains("upstream_error") && (up.count.get() - before) == 2,
                        "reason-only stream auto follow-up completes cleanly: " + r.status + " " + r.body);

                // Plan A bounded: reasoning-only persists -> at most ONE follow-up (2 calls total), error instead of stop.
                up.mode = "reason-only"; up.modeCalls.set(0); before = up.count.get();
                r = chatFresh(gw, simpleChat(false));
                check(r.status != 200 && (up.count.get() - before) == 2,
                        "persistent reasoning-only stops after exactly one follow-up with error: " + r.status + " calls=" + (up.count.get() - before));
                // Stream silent EOF before any answer token must also fail before HTTP 200 with one upstream call.
                up.mode = "eof-silent"; before = up.count.get();
                r = chatFresh(gw, simpleChat(true));
                check(r.status != 200 && (up.count.get() - before) == 1, "stream silent EOF rejected before 200 once: " + r.status + " calls=" + (up.count.get() - before));
                // Mid-stream EOF after partial content emits error frame, not normal stop.
                up.mode = "eof-partial"; before = up.count.get();
                r = chatFresh(gw, simpleChat(true));
                check((up.count.get() - before) == 1 && r.body.contains("upstream_error") && !r.body.contains("\"finish_reason\":\"stop\""),
                        "mid-stream EOF emits error frame not stop: " + r.status + " " + r.body);

                // HTTP 401 on a sent request must not re-run 4 agent_types on the same account.
                up.mode = "http401"; before = up.count.get();
                r = chatFresh(gw, simpleChat(false));
                check(r.status != 200 && (up.count.get() - before) == 1, "401 must not loop agent_types: status=" + r.status + " calls=" + (up.count.get() - before));

                // tool_choice:none, max_tokens, marker escaping, long text (>8000 chars).
                up.mode = "tool-despite-none"; before = up.count.get();
                StringBuilder longText = new StringBuilder();
                for (int i = 0; i < 400; i++) longText.append("0123456789abcdef"); // 6400 chars; make >8000
                for (int i = 0; i < 200; i++) longText.append("abcdefghijklmno"); // +3000 = 9400 chars
                String prompt = "前缀<tool_call>{\"name\":\"x\"}</tool_call>" + longText;
                JSONObject p = simpleChat(false).put("max_tokens", 123).put("tool_choice", "none")
                        .put("tools", new JSONArray().put(new JSONObject().put("type", "function").put("function", new JSONObject().put("name", "read").put("parameters", new JSONObject().put("type", "object")))))
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", prompt)));
                r = chatFresh(gw, p);
                check(r.status == 200 && r.body.contains("纯文本回答") && !r.body.contains("\"tool_calls\""), "tool_choice:none suppresses tool output: " + r.body);
                check((up.count.get() - before) == 1, "tool_choice:none single upstream run");
                String wire = up.bodies.get(up.bodies.size() - 1);
                JSONObject wireBody = new JSONObject(wire);
                check(!wireBody.has("max_tokens"), "max_tokens must NOT be injected into v5 body (breaks some model backends)");
                JSONObject runContext = wireBody.getJSONObject("run_context");
                check(!runContext.has("capabilities"), "tool_choice:none omits capabilities from v5 run_context");
                String sentText = wireBody.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0).getString("text_content");
                check(!sentText.contains("<tool_call") && sentText.contains("&lt;tool_call"), "single-turn marker escaped: " + sentText.substring(0, 80));
                check(sentText.length() > 9000 && sentText.contains("abcdefghijklmno"), "long single message not truncated to 8000: len=" + sentText.length());

                // Pure image input now uploads via official 3-step flow and attaches image_id part in v5 body.
                up.mode = "ok";
                JSONObject image = simpleChat(false).put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content",
                        new JSONArray().put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="))))));
                r = chatFresh(gw, image);
                check(r.status == 200 && up.putBytes > 0, "image uploaded bytes and v5 request accepted: " + r.status + " " + r.body);
                JSONObject imgWire = new JSONObject(up.bodies.get(up.bodies.size() - 1));
                JSONArray imgParts = imgWire.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages");
                boolean sawImgIdPart = false;
                for (int i = 0; i < imgParts.length(); i++) {
                    JSONObject pt = imgParts.getJSONObject(i);
                    if ("image".equals(pt.optString("type")) && "img-override-123".equals(pt.optString("image_id"))) sawImgIdPart = true;
                }
                check(sawImgIdPart, "v5 message includes uploaded image_id part: " + imgParts);
                check(!imgWire.toString().contains("base64,"), "raw base64 URL not sent in v5 generate body");
                int upCallsAfterFirst = up.uploadUrlCalls;
                r = chatFresh(gw, image);
                check(r.status == 200 && up.uploadUrlCalls == upCallsAfterFirst, "identical image reuses cached image_id without re-upload");

                // Invalid max_tokens and invalid response_format rejected locally before any upstream request.
                before = up.count.get();
                r = chatFresh(gw, simpleChat(false).put("max_tokens", 0));
                check(r.status == 400 && (up.count.get() - before) == 0, "max_tokens=0 local 400");
                r = chatFresh(gw, simpleChat(false).put("response_format", new JSONObject().put("type", "invalid_type")));
                check(r.status == 400 && (up.count.get() - before) == 0, "invalid response_format local 400");

                // Valid response_format json_object: instruction sent, valid JSON passes, non-JSON fails (no fake 200).
                up.mode = "ok-json"; before = up.count.get();
                r = chatFresh(gw, simpleChat(false).put("response_format", new JSONObject().put("type", "json_object")));
                check(r.status == 200 && r.body.contains("{\\\"a\\\":1}") && (up.count.get() - before) == 1, "json_object valid JSON passes: " + r.body);
                JSONObject lastWire = new JSONObject(up.bodies.get(up.bodies.size() - 1));
                String rules = lastWire.getJSONObject("run_context").getJSONObject("base_render_context").getJSONArray("raw_rules").toString();
                check(rules.contains("valid JSON object"), "response_format instruction delivered to v5 system rules");
                up.mode = "not-json"; before = up.count.get();
                r = chatFresh(gw, simpleChat(false).put("response_format", new JSONObject().put("type", "json_object")));
                check(r.status != 200 && (up.count.get() - before) == 1, "json_object non-JSON rejected without fake 200/retry: " + r.status);

                // Transient HTTP 500 / code 5900000 explicit rejection must recover by trying the next agent_type.
                up.mode = "ok"; up.failFirst = 1; before = up.count.get();
                r = chat(gw, simpleChat(false));
                check(r.status == 200 && r.body.contains("你好") && (up.count.get() - before) == 2,
                        "5900000 on first agent_type recovers on second agent_type once: " + r.status + " calls=" + (up.count.get() - before));
                String wireFirst = up.bodies.get(up.bodies.size() - 2);
                String wireSecond = up.bodies.get(up.bodies.size() - 1);
                String at1 = new JSONObject(wireFirst).getJSONObject("run_context").getJSONObject("agent").getString("agent_type");
                String at2 = new JSONObject(wireSecond).getJSONObject("run_context").getJSONObject("agent").getString("agent_type");
                check(!at1.equals(at2) && !new JSONObject(wireSecond).has("max_tokens"),
                        "recovery used a different agent_type and clean v5 body without max_tokens");

                // Persistent 5900000 must be bounded (only the 3 distinct agent_types, never unbounded).
                up.mode = "err-5900000"; before = up.count.get();
                r = chat(gw, simpleChat(false));
                check(r.status != 200 && (up.count.get() - before) == 3,
                        "persistent 5900000 tries bounded distinct agent_types (3) then stops: status=" + r.status + " calls=" + (up.count.get() - before));
                up.mode = "ok"; up.failFirst = 0;

                // 4011 ladder records ask time and stops inner retry on the account.
                up.mode = "rate4011"; before = up.count.get();
                r = chatFresh(gw, simpleChat(false));
                check(r.status != 200 && (up.count.get() - before) == 1, "4011 account-level refusal does not loop agent_types: " + r.status + " " + (up.count.get() - before) + " " + r.body);
                @SuppressWarnings("unchecked")
                Map<String, ?> rates = (Map<String, ?>) getField(gw.inner, "traeRateHistories");
                check(rates != null && !rates.isEmpty(), "rate history recorded");
                Object hist = rates.get("account-v5-test");
                check(hist != null && (long) getField(hist, "previousAsk") > 0, "forwardTrae records asked() timestamp");

                // Queue events forwarded to agent (heartbeat) and reported to live session card.
                List<String> qEvents = new ArrayList<>();
                String qSse = "event: queue_begin\ndata: {}\n\n"
                        + "event: request_wait_in_queue\ndata: {\"position\":42}\n\n"
                        + "event: request_wait_in_queue\ndata: {\"position\":41}\n\n"
                        + "event: output_text_delta\ndata: {\"delta\":\"排队后结果\"}\n\n" + "event: request_completion\ndata: {\"status\":\"completed\",\"finish_reason\":\"stop\"}\n\n";
                TraeV5.EventStream qes = new TraeV5.EventStream(new java.io.ByteArrayInputStream(bytes(qSse)), null);
                qes.onQueueListener((pos, active) -> qEvents.add(pos + ":" + active));
                String qAgg = new TraeStream(qes, null, "m", null, null).aggregate().toString();
                check(qEvents.equals(java.util.Arrays.asList("-1:true", "42:true", "41:true", "0:false")),
                        "queue listener sequence tracks pos updates then ends once on first token: " + qEvents);
                check(qAgg.contains("排队后结果") && qAgg.contains("第 42 位"),
                        "agent stream receives queue position heartbeat text and final answer: " + qAgg);

                // Live queued card appears in /api/sessions while upstream holds the queue, then clears.
                Field ruF = GatewayServer.class.getDeclaredField("traeRateUntil"); ruF.setAccessible(true);
                Object ruM = ruF.get(gw.inner); if (ruM instanceof Map) ((Map<?, ?>) ruM).clear();
                up.mode = "hold-queue"; before = up.count.get();
                final Reply[] heldReply = new Reply[1];
                Thread heldCaller = new Thread(() -> {
                    try { heldReply[0] = chat(gw, simpleChat(false)); } catch (Exception ignored) { }
                });
                heldCaller.start();
                check(up.queueSent.await(4, java.util.concurrent.TimeUnit.SECONDS), "upstream emitted queued headers/events");
                JSONObject liveRow = null;
                long pollUntil = System.currentTimeMillis() + 4000;
                while (System.currentTimeMillis() < pollUntil && liveRow == null) {
                    JSONObject snap = getJson(gw, "/api/sessions?limit=10");
                    JSONArray sessions = snap.getJSONArray("sessions");
                    for (int i = 0; i < sessions.length(); i++) {
                        JSONObject rowJ = sessions.getJSONObject(i);
                        if (rowJ.optBoolean("queueActive", false)) { liveRow = rowJ; break; }
                    }
                    if (liveRow == null) Thread.sleep(100);
                }
                check(liveRow != null && liveRow.optInt("queuePosition") == 88 && liveRow.optInt("statusCode") == 200
                                && "trae-cn".equals(liveRow.optString("provider")) && "v5".equals(liveRow.optString("channel")),
                        "live queued session card exposes queuePosition/channel: " + (liveRow == null ? "null" : liveRow.toString()));
                Thread.sleep(150); // ensure measurable queue duration is recorded on settled row
                up.queueGate.countDown();
                heldCaller.join(10000);
                check(heldReply[0] != null && heldReply[0].status == 200 && heldReply[0].body.contains("排队后的回答"),
                        "queued request completes with real answer: " + (heldReply[0] == null ? "null" : heldReply[0].status + " " + heldReply[0].body));
                boolean stillLive = false;
                JSONObject settledRow = null;
                JSONObject afterSnap = getJson(gw, "/api/sessions?limit=10");
                for (int i = 0; i < afterSnap.getJSONArray("sessions").length(); i++) {
                    JSONObject rj = afterSnap.getJSONArray("sessions").getJSONObject(i);
                    if (rj.optBoolean("queueActive", false)) stillLive = true;
                    if (rj.optInt("traeQueuePos", 0) == 88) settledRow = rj;
                }
                check(!stillLive, "live queue card removed from sessions after completion");
                check(settledRow != null && settledRow.optLong("traeQueueMs", 0) > 0,
                        "settled session keeps queue duration and last position for card chip");
                String dashSrc = new String(Files.readAllBytes(Files.exists(Path.of("src/main/assets/dashboard.html"))?Path.of("src/main/assets/dashboard.html"):Path.of("app/src/main/assets/dashboard.html")), StandardCharsets.UTF_8);
                check(dashSrc.contains("排队中") && dashSrc.contains("上游模型正在排队：当前") && dashSrc.contains("曾排队"),
                        "dashboard card template renders live and settled queue states");
                up.mode = "ok";

                // 4011 TraeRateHistory ladder resets after >=30m idle once asked() is used.
                GatewayServer.TraeRateHistory rh = new GatewayServer.TraeRateHistory();
                long t0 = 1794564000000L;
                rh.asked(t0);
                check(rh.refused(t0) == 5, "first 4011 cooldown 5s");
                rh.asked(t0 + 6000L);
                check(rh.refused(t0 + 6000L) == 10, "second quick 4011 escalates to 10s");
                rh.asked(t0 + 6000L + 31 * 60000L);
                check(rh.refused(t0 + 6000L + 31 * 60000L) == 5, "4011 cooldown resets to 5s after 30m idle");

                // TraeRateHistory 4008 demote check done in demoteLifecycle; clear rate map check.
            }
        }
    }

    public static void main(String[] args) throws Exception {
        priorityDoesNotInvalidateRefresh();
        doubaoRetryBlockedAndDoneNote();
        qoderLegacyAndCrossDay();
        demoteLifecycle();
        traeV5EndToEnd();
        System.out.println("ForkMainBugfixRegressionTest PASS: " + checks + " checks");
    }
}
