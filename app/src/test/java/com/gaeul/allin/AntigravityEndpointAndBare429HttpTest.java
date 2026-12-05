package com.gaeul.allin;

import com.gaeul.allin.json.*;
import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Targeted HTTP regression verifying:
 * 1) Antigravity bare 429 cools at most one account per request (prevents shared-pool cascade);
 * 2) Explicit 429 (with error.details or Retry-After) still cools each affected account;
 * 3) Free/non-paid tier routing prefers prod (LOAD_BASE) and switches daily 401 -> prod without needless refresh,
 *    without overriding paid accounts' daily preference;
 * 4) Genuine expired token on prod still triggers token refresh recovery once.
 */
public final class AntigravityEndpointAndBare429HttpTest {
    private static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static JSONObject agAccount(String id, String access, String tier, String paidTier) throws Exception {
        JSONObject a = new JSONObject()
                .put("id", id)
                .put("email", id + "@example.invalid")
                .put("access", access)
                .put("token", access)
                .put("refresh", "SYNTHETIC_REFRESH_" + id)
                .put("enabled", true)
                .put("project", "proj-" + id)
                .put("expires", System.currentTimeMillis() + 3600000L);
        if (tier != null) a.put("tier", tier);
        if (paidTier != null) a.put("paidTier", paidTier);
        return a;
    }

    private static GatewayServer createServer(Path dir, JSONArray accounts, AntigravityAuth.Transport wire) throws Exception {
        JSONObject meta = new JSONObject().put("variantMetadata", new JSONObject().put("gemini-3-flash",
                new JSONObject().put("modelProvider", "MODEL_PROVIDER_GOOGLE")));
        JSONObject provider = new JSONObject()
                .put("id", "antigravity")
                .put("protocol", "antigravity")
                .put("enabled", true)
                .put("accountRouting", "order")
                .put("models", new JSONArray().put("gemini-3-flash"))
                .put("modelMeta", new JSONObject().put("gemini-3-flash", meta))
                .put("accounts", accounts);
        JSONObject failover = new JSONObject().put("enabled", true).put("maxTargets", 6).put("maxAttempts", 8);
        GatewayServer g = RoutingSetupOfflineTest.server(new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "SYNTHETIC_INFERENCE"))
                .put("failover", failover)
                .put("providers", new JSONArray().put(provider))
                .put("privacy", new JSONObject().put("enabled", false)));
        RoutingAuditOfflineTest.file(g, dir.resolve("config.json").toFile());
        g.setAntigravityTransportForTests(wire);
        return g;
    }

    private static JSONObject chatBody() throws Exception {
        return new JSONObject()
                .put("model", "antigravity/gemini-3-flash")
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "ping")));
    }

    private static AntigravityAuth.Link linkFor(int status, String body, String extraHeaders, List<String> authSeen, String authHeader) {
        if (authSeen != null && authHeader != null) authSeen.add(authHeader);
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        byte[] h = ("HTTP/1.1 " + status + " Synthetic\r\nContent-Type: application/json\r\n"
                + (extraHeaders == null ? "" : extraHeaders)
                + "Content-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        return new AntigravityAuth.Link() {
            public InputStream in() { return new SequenceInputStream(new ByteArrayInputStream(h), new ByteArrayInputStream(b)); }
            public OutputStream out() { return new ByteArrayOutputStream(); }
            public void close() { }
        };
    }

    private static void verifyTierBaseSelection() throws Exception {
        String oldChat = AntigravityAuth.chatBase, oldLoad = AntigravityAuth.loadBase;
        try {
            AntigravityAuth.applyBases(AntigravityAuth.REQ_BASE, AntigravityAuth.LOAD_BASE);
            JSONObject free = agAccount("free", "acc-free", "free-tier", "");
            JSONObject paid = agAccount("paid", "acc-paid", "free-tier", "g1-pro-tier");
            JSONObject ultra = agAccount("ultra", "acc-ultra", "", "g1-ultra-lite-tier");
            JSONObject unknown = agAccount("unk", "acc-unk", "", "");

            check(!AntigravityAuth.isPaidAccount(free) && AntigravityAuth.isExplicitFreeAccount(free), "free account classification");
            check(AntigravityAuth.isPaidAccount(paid) && !AntigravityAuth.isExplicitFreeAccount(paid), "pro paidTier classification");
            check(AntigravityAuth.isPaidAccount(ultra), "ultra sub-tier classification");
            check(!AntigravityAuth.isPaidAccount(unknown) && !AntigravityAuth.isExplicitFreeAccount(unknown), "unknown fixture stays neutral");

            String[] freeBases = AntigravityAuth.forwardBasesForAccount(free, null);
            String[] paidBases = AntigravityAuth.forwardBasesForAccount(paid, null);
            String[] unknownBases = AntigravityAuth.forwardBasesForAccount(unknown, null);
            check(AntigravityAuth.LOAD_BASE.equals(freeBases[0]) && AntigravityAuth.REQ_BASE.equals(freeBases[1]), "free prefers prod then daily");
            check(AntigravityAuth.REQ_BASE.equals(paidBases[0]) && AntigravityAuth.LOAD_BASE.equals(paidBases[1]), "paid prefers daily then prod");
            check(AntigravityAuth.REQ_BASE.equals(unknownBases[0]), "unknown keeps chatBase first");

            AntigravityAuth.applyBases(AntigravityAuth.LOAD_BASE, AntigravityAuth.LOAD_BASE);
            String[] paidDuringFallback = AntigravityAuth.forwardBasesForAccount(paid, null);
            check(AntigravityAuth.LOAD_BASE.equals(paidDuringFallback[0]), "probed unreachable daily respects LOAD_BASE");
        } finally {
            AntigravityAuth.applyBases(oldChat, oldLoad);
        }
    }

    private static void verifyBare429AntiCascade(Path dir) throws Exception {
        String oldChat = AntigravityAuth.chatBase, oldLoad = AntigravityAuth.loadBase;
        AntigravityAuth.applyBases(AntigravityAuth.REQ_BASE, AntigravityAuth.LOAD_BASE);
        try {
            String bareBody = "{\"error\":{\"code\":429,\"message\":\"Resource has been exhausted\",\"status\":\"RESOURCE_EXHAUSTED\"}}";
            String detailedBody = "{\"error\":{\"code\":429,\"message\":\"Quota exceeded\",\"status\":\"RESOURCE_EXHAUSTED\",\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\",\"reason\":\"RATE_LIMIT_EXCEEDED\"}]}}";
            String okSse = "data: {\"response\":{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}}\n\n";

            check(AntigravityAuth.isBare429(429, null, bareBody), "bare 429 detected");
            check(!AntigravityAuth.isBare429(429, "15", bareBody), "429 with Retry-After is not bare");
            check(!AntigravityAuth.isBare429(429, null, detailedBody), "429 with details is not bare");

            List<String> hits = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger phase = new AtomicInteger(1);
            AntigravityAuth.Transport wire = (url, host, port, connect, read) -> {
                ByteArrayOutputStream req = new ByteArrayOutputStream();
                byte[] okBytes = okSse.getBytes(StandardCharsets.UTF_8);
                byte[] bareBytes = bareBody.getBytes(StandardCharsets.UTF_8);
                return new AntigravityAuth.Link() {
                    int st = 500;
                    byte[] bodyBytes = new byte[0];
                    @Override public OutputStream out() { return req; }
                    private void resolveIfNeeded() {
                        if (st != 500) return;
                        String raw = new String(req.toByteArray(), StandardCharsets.UTF_8);
                        String id = raw.contains("TOK-A") ? "A" : raw.contains("TOK-B") ? "B" : raw.contains("TOK-C") ? "C" : "?";
                        hits.add(phase.get() + ":" + id);
                        if (phase.get() == 1) {
                            st = 429;
                            bodyBytes = bareBytes;
                        } else {
                            st = 200;
                            bodyBytes = okBytes;
                        }
                    }
                    @Override public InputStream in() {
                        resolveIfNeeded();
                        byte[] h = ("HTTP/1.1 " + st + " Synthetic\r\nContent-Type: "
                                + (st == 200 ? "text/event-stream" : "application/json")
                                + "\r\nContent-Length: " + bodyBytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                        return new SequenceInputStream(new ByteArrayInputStream(h), new ByteArrayInputStream(bodyBytes));
                    }
                    @Override public void close() { }
                };
            };

            JSONArray accs = new JSONArray()
                    .put(agAccount("ag-a", "TOK-A", "free-tier", "g1-pro-tier"))
                    .put(agAccount("ag-b", "TOK-B", "free-tier", "g1-pro-tier"))
                    .put(agAccount("ag-c", "TOK-C", "free-tier", "g1-pro-tier"));
            GatewayServer g = createServer(dir, accs, wire);
            try {
                // Request 1: all 3 return bare 429 -> should cool ONLY ag-a, leaving ag-b and ag-c uncooled!
                NanoHTTPD.Response r1 = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatBody().toString());
                check(r1.getStatus().getRequestStatus() == 429, "all bare 429 returns 429, got " + r1.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r1);
                check(hits.equals(Arrays.asList("1:A", "1:B", "1:C")), "request 1 tried all 3 accounts: " + hits);

                // Request 2 (normal small request): ag-a is cooled, so ag-b must be tried IMMEDIATELY and succeed!
                hits.clear();
                phase.set(2);
                NanoHTTPD.Response r2 = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatBody().toString());
                check(r2.getStatus().getRequestStatus() == 200, "request 2 succeeds via uncooled ag-b, got " + r2.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r2);
                check(hits.equals(Collections.singletonList("2:B")), "ag-a cooled but ag-b remained uncooled and served immediately: " + hits);
            } finally {
                g.stop();
            }
        } finally {
            AntigravityAuth.applyBases(oldChat, oldLoad);
        }
    }

    private static void verifyDaily401ToProdAndTierRouting(Path dir) throws Exception {
        String oldChat = AntigravityAuth.chatBase, oldLoad = AntigravityAuth.loadBase;
        AntigravityAuth.applyBases(AntigravityAuth.REQ_BASE, AntigravityAuth.LOAD_BASE);
        try {
            String okSse = "data: {\"response\":{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}}\n\n";
            List<String> calls = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger refreshes = new AtomicInteger();

            AntigravityAuth.Transport wire = (url, host, port, connect, read) -> {
                ByteArrayOutputStream req = new ByteArrayOutputStream();
                return new AntigravityAuth.Link() {
                    @Override public OutputStream out() { return req; }
                    @Override public InputStream in() {
                        String raw = new String(req.toByteArray(), StandardCharsets.UTF_8);
                        String tok = raw.contains("TOK-EXPIRED") ? "EXP" : raw.contains("TOK-NEW") ? "NEW"
                                : raw.contains("TOK-PAID") ? "PAID" : "FREE";
                        calls.add(host + ":" + tok);
                        int st;
                        byte[] b;
                        if ("EXP".equals(tok) || (host.startsWith("daily-") && !"PAID".equals(tok))) {
                            st = 401;
                            b = "{\"error\":{\"code\":401,\"status\":\"UNAUTHENTICATED\"}}".getBytes(StandardCharsets.UTF_8);
                        } else {
                            st = 200;
                            b = okSse.getBytes(StandardCharsets.UTF_8);
                        }
                        byte[] h = ("HTTP/1.1 " + st + " Synthetic\r\nContent-Type: "
                                + (st == 200 ? "text/event-stream" : "application/json")
                                + "\r\nContent-Length: " + b.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                        return new SequenceInputStream(new ByteArrayInputStream(h), new ByteArrayInputStream(b));
                    }
                    @Override public void close() { }
                };
            };

            // Scenario 1: unknown-tier non-paid account hits daily 401 -> switches to prod WITHOUT refresh and remembers prod;
            // paid account keeps daily preference unaffected!
            JSONArray accs = new JSONArray().put(agAccount("legacy-nonpaid", "TOK-FREE", "", ""));
            GatewayServer g = createServer(dir, accs, wire);
            g.setTokenRefreshForTests((snapshot, force) -> {
                refreshes.incrementAndGet();
                return new JSONObject(snapshot.toString()).put("access", "TOK-NEW").put("token", "TOK-NEW")
                        .put("expires", System.currentTimeMillis() + 3600000L);
            });
            try {
                NanoHTTPD.Response r1 = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatBody().toString());
                check(r1.getStatus().getRequestStatus() == 200, "daily 401 non-paid switches to prod and succeeds, got " + r1.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r1);
                check(refreshes.get() == 0, "switch to prod did not waste OAuth refresh: " + refreshes.get());
                check(calls.equals(Arrays.asList("daily-cloudcode-pa.googleapis.com:FREE", "cloudcode-pa.googleapis.com:FREE")),
                        "exact switch path daily -> prod: " + calls);
                check(AntigravityAuth.REQ_BASE.equals(AntigravityAuth.chatBase), "global chatBase stays REQ_BASE for paid accounts");

                calls.clear();
                NanoHTTPD.Response r2 = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatBody().toString());
                check(r2.getStatus().getRequestStatus() == 200, "second request uses remembered prod directly");
                Audit53RegressionTest.body(r2);
                check(calls.equals(Collections.singletonList("cloudcode-pa.googleapis.com:FREE")),
                        "remembered prod directly on request 2: " + calls);
            } finally {
                g.stop();
            }

            // Scenario 2: expired token on explicit free account tries prod -> 401 -> refreshes once -> succeeds on prod
            calls.clear();
            refreshes.set(0);
            JSONArray expAccs = new JSONArray().put(agAccount("free-exp", "TOK-EXPIRED", "free-tier", ""));
            GatewayServer g2 = createServer(dir, expAccs, wire);
            g2.setTokenRefreshForTests((snapshot, force) -> {
                refreshes.incrementAndGet();
                return new JSONObject(snapshot.toString()).put("access", "TOK-NEW").put("token", "TOK-NEW")
                        .put("expires", System.currentTimeMillis() + 3600000L);
            });
            try {
                NanoHTTPD.Response r3 = Audit53RegressionTest.request(g2, "/v1/chat/completions", "POST", chatBody().toString());
                check(r3.getStatus().getRequestStatus() == 200, "expired token on prod triggers refresh and recovers, got " + r3.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r3);
                check(refreshes.get() == 1, "expired token refreshed once: " + refreshes.get());
                check(calls.equals(Arrays.asList("cloudcode-pa.googleapis.com:EXP", "cloudcode-pa.googleapis.com:NEW")),
                        "free-tier skipped daily, refreshed once on prod: " + calls);
            } finally {
                g2.stop();
            }
        } finally {
            AntigravityAuth.applyBases(oldChat, oldLoad);
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("ag-bare429-tier-");
        try {
            verifyTierBaseSelection();
            verifyBare429AntiCascade(dir);
            verifyDaily401ToProdAndTierRouting(dir);
            System.out.println("AntigravityEndpointAndBare429HttpTest PASS checks=" + checks);
        } finally {
            try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }
}
