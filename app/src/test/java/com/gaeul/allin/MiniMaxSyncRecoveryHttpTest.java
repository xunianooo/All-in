package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Real loopback management HTTP, with MiniMax HTTPS stopped at the connection boundary. */
public final class MiniMaxSyncRecoveryHttpTest {
    private static final String MODEL = "synthetic-synced-model";
    private static final String CATALOG = "{\"providers\":[{\"providerId\":\"minimax\",\"config\":{\"models\":{\"" + MODEL + "\":{\"name\":\"Fixture catalog\"}}}}]}";
    private static final List<String> catalogAuth = Collections.synchronizedList(new ArrayList<>());
    private static final List<String> refreshBodies = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger refreshOpens = new AtomicInteger();
    private static final List<String> copilotSends = Collections.synchronizedList(new ArrayList<>());
    private static volatile int copilotStatus = 200;
    private static volatile int failBeforeSends;
    private static volatile boolean loseRefreshResponse;
    private static volatile boolean rejectRefresh;
    private static volatile int catalogStatus = 200;
    private static volatile Runnable onRefreshResponse;
    private static volatile Runnable onCatalogResponse;
    private static volatile Runnable onCheckinStatus;
    private static final AtomicInteger checkinUserInfoOpens = new AtomicInteger();
    private static final AtomicInteger checkinStatusOpens = new AtomicInteger();
    private static final AtomicInteger checkinClaimOpens = new AtomicInteger();
    private static volatile boolean checkinClaimAvailable;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void installHttpsFixture() {
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                boolean refresh = (MiniMaxAuth.ACCOUNT + "/oauth2/token").equals(url.toString());
                boolean copilot = CopilotAuth.COPILOT_TOKEN_URL.equals(url.toString());
                boolean signedAccount = "agent.minimaxi.com".equals(url.getHost());
                boolean userInfo = signedAccount && "/v1/api/user/info".equals(url.getPath());
                boolean checkinStatus = signedAccount && "/minimax-cloud/api/v1/signin/status".equals(url.getPath());
                boolean checkinClaim = signedAccount && "/minimax-cloud/api/v1/signin/claim".equals(url.getPath());
                if (userInfo) checkinUserInfoOpens.incrementAndGet();
                if (checkinStatus) checkinStatusOpens.incrementAndGet();
                if (checkinClaim) checkinClaimOpens.incrementAndGet();
                check(refresh || copilot || userInfo || checkinStatus || (checkinClaim && checkinClaimAvailable)
                        || ("agent.minimax.cn".equals(url.getHost()) && "/mavis/api/v1/models".equals(url.getPath())),
                        "Unexpected HTTPS connection");
                return new HttpURLConnection(url) {
                    @Override public OutputStream getOutputStream() throws IOException {
                        check((refresh || checkinClaim) && "POST".equals(getRequestMethod()), "Unexpected request body");
                        if (checkinClaim) return new ByteArrayOutputStream();
                        if (refreshOpens.incrementAndGet() <= failBeforeSends) throw new IOException("Synthetic failure before refresh body");
                        return new ByteArrayOutputStream() {
                            @Override public void close() { refreshBodies.add(new String(toByteArray(), StandardCharsets.UTF_8)); }
                        };
                    }
                    @Override public int getResponseCode() throws IOException {
                        if (copilot) {
                            if (responseCode == -1) {
                                check("GET".equals(getRequestMethod()), "Copilot uses the short-lived token exchange");
                                copilotSends.add(getRequestProperty("Authorization"));
                                responseCode = copilotStatus;
                            }
                            return responseCode;
                        }
                        if (refresh) {
                            if (onRefreshResponse != null) onRefreshResponse.run();
                            if (loseRefreshResponse) throw new IOException("Synthetic response loss after refresh body");
                            return rejectRefresh ? 400 : 200;
                        }
                        if (checkinClaim) {
                            check("POST".equals(getRequestMethod()) && "Bearer access-a".equals(getRequestProperty("Authorization"))
                                    && url.getQuery().contains("user_id=fixture-uid"), "Claim uses the discovered UID and original access");
                            return 200;
                        }
                        if (userInfo || checkinStatus) {
                            check("GET".equals(getRequestMethod()) && "Bearer access-a".equals(getRequestProperty("Authorization")),
                                    "Check-in uses the original access credential");
                            if (checkinStatus) {
                                check(onCheckinStatus != null && url.getQuery().contains("user_id=fixture-uid"),
                                        "The check-in request uses the discovered UID");
                                onCheckinStatus.run();
                            }
                            return 200;
                        }
                        catalogAuth.add(getRequestProperty("Authorization"));
                        if (onCatalogResponse != null) onCatalogResponse.run();
                        return catalogStatus;
                    }
                    @Override public InputStream getInputStream() {
                        String body = CATALOG;
                        if (copilot) {
                            body = new JSONObject().put("token", "copilot-new")
                                    .put("expires_at", System.currentTimeMillis() / 1000L + 1800).toString();
                        } else if (userInfo) {
                            body = "{\"data\":{\"userInfo\":{\"realUserID\":\"fixture-uid\"}}}";
                        } else if (checkinStatus) {
                            int status = checkinClaimAvailable ? 2 : 3;
                            JSONArray days = new JSONArray().put(new JSONObject().put("day_no", 1)
                                    .put("is_today", true).put("status", status).put("points", 17));
                            for (int day = 2; day <= 7; day++) {
                                days.put(new JSONObject().put("day_no", day).put("is_today", false).put("status", 1));
                            }
                            body = new JSONObject().put("data", new JSONObject().put("days", days)).toString();
                        } else if (checkinClaim) {
                            body = "{\"data\":{\"claim_result\":1,\"points\":17}}";
                        } else if (refresh) {
                            String submitted = refreshBodies.get(refreshBodies.size() - 1);
                            String account = submitted.contains("refresh_token=refresh-b&") ? "b" : "a";
                            body = new JSONObject().put("access_token", "access-" + account + "-new")
                                    .put("refresh_token", "refresh-" + account + "-new").put("expires_in", 3600).toString();
                        }
                        return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                    }
                    @Override public InputStream getErrorStream() {
                        return new ByteArrayInputStream("{\"error\":\"invalid_grant\"}".getBytes(StandardCharsets.UTF_8));
                    }
                    @Override public void connect() { }
                    @Override public void disconnect() { }
                    @Override public boolean usingProxy() { return false; }
                };
            }
            @Override protected URLConnection openConnection(URL url, Proxy proxy) { return openConnection(url); }
        });
    }

    private static JSONObject account(String id, long expires) {
        String access = "access-" + id;
        return new JSONObject().put("id", id).put("access", access).put("token", access)
                .put("refresh", "refresh-" + id).put("expires", expires);
    }

    private static JSONObject provider(JSONObject config) {
        return config.getJSONArray("providers").getJSONObject(0);
    }

    private static JSONObject read(Path file) throws IOException {
        return new JSONObject(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    private static void write(Path file, JSONObject... accounts) throws IOException {
        JSONObject provider = new JSONObject().put("id", "minimax-code").put("protocol", "minimax")
                .put("models", new JSONArray().put("old-model"))
                .put("modelMeta", new JSONObject().put("old-model", new JSONObject().put("displayName", "Old catalog")))
                .put("accounts", new JSONArray(Arrays.asList(accounts)));
        JSONObject config = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-inference-key"))
                .put("providers", new JSONArray().put(provider));
        Files.write(file, config.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static GatewayServer reopen(Path file) throws Exception {
        GatewayServer gateway = RoutingSetupOfflineTest.server(read(file));
        ResponsesGatewayOfflineTest.set(gateway, "configFile", file.toFile());
        ResponsesGatewayOfflineTest.set(gateway, "miniMaxJournal", MiniMaxTestJournal.fixture(file.getParent().toFile()));
        return gateway;
    }

    private static JSONObject sync(GatewayServer gateway, int expectedStatus) throws Exception {
        return sync(gateway, expectedStatus, false);
    }

    private static JSONObject sync(GatewayServer gateway, int expectedStatus, boolean expectInterrupted) throws Exception {
        return post(gateway, "/api/auth/minimax-code/sync-models", expectedStatus, expectInterrupted);
    }

    private static JSONObject post(GatewayServer gateway, String path, int expectedStatus, boolean expectInterrupted) throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean();
        NanoHTTPD listener = new NanoHTTPD("127.0.0.1", 0) {
            @Override public Response serve(IHTTPSession session) {
                try { return gateway.serve(session); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            }
        };
        listener.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        try {
            URL url = new URL("http://127.0.0.1:" + listener.getListeningPort() + path);
            HttpURLConnection client = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            try {
                client.setConnectTimeout(3000);
                client.setReadTimeout(5000);
                client.setRequestMethod("POST");
                client.setRequestProperty("X-All-In-Management", GatewayManagementCredential.get());
                int status = client.getResponseCode();
                check(status == expectedStatus, path + " HTTP " + status + ", expected " + expectedStatus);
                check(interrupted.get() == expectInterrupted, "Expected request thread interrupt flag: " + expectInterrupted);
                try (InputStream body = status >= 400 ? client.getErrorStream() : client.getInputStream()) {
                    return new JSONObject(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
            } finally { client.disconnect(); }
        } finally { listener.stop(); }
    }

    private static void checkCatalog(Path file, JSONObject reply) throws IOException {
        check(reply.getBoolean("ok") && reply.getInt("count") == 1, "Successful one-model sync");
        JSONArray models = reply.getJSONArray("models");
        JSONObject saved = provider(read(file));
        check(MODEL.equals(models.getString(0)) && saved.getJSONArray("models").similar(models),
                "HTTP model list matches the catalog saved on disk");
        JSONObject metadata = saved.getJSONObject("modelMeta");
        check(metadata.length() == 1 && metadata.has(MODEL), "Only the winning catalog metadata is saved");
    }

    private static void disabledFirst(Path file, JSONObject b) throws Exception {
        for (JSONObject flags : Arrays.asList(new JSONObject().put("enabled", false),
                new JSONObject().put("off", true), new JSONObject().put("status", "OFF"))) {
            JSONObject a = account("a", 1);
            for (String key : flags.keySet()) a.put(key, flags.get(key));
            write(file, a, b);
            catalogAuth.clear();
            checkCatalog(file, sync(reopen(file), 200));
            check(catalogAuth.equals(Collections.singletonList("Bearer access-b")) && refreshOpens.get() == 0,
                    "Only B sends a catalog request; disabled A sends neither catalog nor refresh");
        }
        System.out.println("sync-models HTTP 200 for enabled=false, off=true and status=OFF on A; only B sent; catalog saved");
    }

    private static void recoverUnsent(Path file) throws Exception {
        catalogAuth.clear();
        failBeforeSends = 1;
        write(file, account("a", 1));
        byte[] original = Files.readAllBytes(file);
        MiniMaxRefreshJournal journal = MiniMaxTestJournal.fixture(file.getParent().toFile());
        check(journal.complete(journal.begin("history", "historical-refresh")), "Historical spent fence created");
        GatewayServer first = reopen(file);
        JSONObject failure = sync(first, 500);
        check(failure.getJSONObject("error").getString("message").contains("before send"),
                "Default refresh propagates the pre-send failure");
        check(refreshOpens.get() == 1 && refreshBodies.isEmpty() && catalogAuth.isEmpty(), "A failed before any body or catalog send");
        check(Arrays.equals(original, Files.readAllBytes(file)), "Pre-send failure leaves the sole account unchanged");

        checkCatalog(file, sync(reopen(file), 200));
        JSONArray saved = provider(read(file)).getJSONArray("accounts");
        JSONObject newA = saved.getJSONObject(0);
        check("access-a-new".equals(newA.getString("access")) && "access-a-new".equals(newA.getString("token"))
                && "refresh-a-new".equals(newA.getString("refresh")) && newA.getLong("expires") > System.currentTimeMillis()
                && saved.length() == 1, "Restart persisted the sole account's full rotation");
        check(refreshOpens.get() == 2 && refreshBodies.size() == 1 && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                && catalogAuth.equals(Collections.singletonList("Bearer access-a-new")), "Exactly one A refresh body and one rotated catalog request");
        try {
            MiniMaxTestJournal.fixture(file.getParent().toFile()).begin("history", "historical-refresh");
            throw new AssertionError("Historical spent fence was removed");
        } catch (MiniMaxRefreshJournal.Blocked expected) { }
        System.out.println("sole account pre-send HTTP 500 with zero refresh bodies; restart HTTP 200 with one A rotation; historical fence preserved");
    }

    private static void preserveUnknownFence(Path file) throws Exception {
        byte[] original = Files.readAllBytes(file);
        GatewayServer gateway = reopen(file);
        loseRefreshResponse = true;
        Throwable failure = forceRefreshFailure(gateway);
        check(failure instanceof MiniMaxAuth.RefreshFailure
                && ((MiniMaxAuth.RefreshFailure) failure).kind == MiniMaxAuth.RefreshFailure.Kind.OUTCOME_UNKNOWN,
                "Expected typed after-send failure");
        check(forceRefreshFailure(gateway) instanceof MiniMaxLifecycle.Unavailable, "Unknown outcome quarantines A in memory");
        check(forceRefreshFailure(reopen(file)) instanceof MiniMaxRefreshJournal.Blocked, "Restart honors A's pending fence");
        check(refreshOpens.get() == 3 && refreshBodies.size() == 2
                && refreshBodies.get(1).contains("refresh_token=refresh-a-new&") && Arrays.equals(original, Files.readAllBytes(file)),
                "After-send response loss causes exactly one submission and no credential change");
        System.out.println("after-send response loss submitted once; retry blocked before and after reopening");
    }

    private static Throwable forceRefreshFailure(GatewayServer gateway) throws Exception {
        try {
            MiniMaxIntegrationHttpTest.forced(gateway, MiniMaxIntegrationHttpTest.account(gateway));
            throw new AssertionError("Expected refresh failure");
        } catch (InvocationTargetException error) {
            return error.getCause();
        }
    }

    private static Path scenario(Path dir, String name) throws IOException {
        catalogAuth.clear();
        refreshBodies.clear();
        copilotSends.clear();
        copilotStatus = 200;
        refreshOpens.set(0);
        failBeforeSends = 0;
        loseRefreshResponse = false;
        rejectRefresh = false;
        catalogStatus = 200;
        onRefreshResponse = null;
        onCatalogResponse = null;
        onCheckinStatus = null;
        checkinUserInfoOpens.set(0);
        checkinStatusOpens.set(0);
        checkinClaimOpens.set(0);
        checkinClaimAvailable = false;
        return Files.createDirectory(dir.resolve(name)).resolve("config.json");
    }

    private static void concurrentCheckin(Path dir) throws Exception {
        Path file = scenario(dir, "uid-discovered-during-refresh");
        long now = System.currentTimeMillis();
        write(file, account("a", now + 660000).put("uid", "").put("label", "Fixture A"));
        GatewayServer gateway = reopen(file);
        AtomicLong clock = new AtomicLong(now);
        ResponsesGatewayOfflineTest.set(gateway, "minimaxLifecycle", new MiniMaxLifecycle(clock::get));
        CountDownLatch checkinEntered = new CountDownLatch(1);
        CountDownLatch releaseCheckin = new CountDownLatch(1);
        onCheckinStatus = () -> {
            checkinEntered.countDown();
            try {
                check(releaseCheckin.await(5, TimeUnit.SECONDS), "Refresh did not reach the response boundary");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        FutureTask<JSONObject> checkin = new FutureTask<>(() -> post(gateway, "/api/minimax/checkin", 200, false));
        Thread checkinClient = new Thread(checkin, "minimax-fixture-checkin");
        checkinClient.start();
        try {
            check(checkinEntered.await(5, TimeUnit.SECONDS), "Check-in acquired the original lease without refreshing");
            clock.addAndGet(120000); // Bring the same credential into the refresh window.
            onRefreshResponse = () -> {
                releaseCheckin.countDown();
                try {
                    JSONObject first = checkin.get(3, TimeUnit.SECONDS);
                    checkDone(first, false);
                    JSONObject committed = read(file);
                    JSONObject saved = provider(committed).getJSONArray("accounts").getJSONObject(0);
                    JSONObject fence = committed.getJSONObject("checkin").getJSONObject("records").getJSONObject("minimax-code:a");
                    check(first.getString("fingerprint").equals(fence.getString("fingerprint"))
                            && "done".equals(fence.getString("outcome")), "The first HTTP result has a durable terminal fence");
                    check("fixture-uid".equals(saved.getString("uid")) && "done".equals(saved.getString("checkinOutcome"))
                            && saved.getInt("checkinCredit") == 17 && "refresh-a".equals(saved.getString("refresh")),
                            "Check-in discovered the UID and saved its result before the refresh response");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            checkCatalog(file, sync(gateway, 200));
        } finally {
            releaseCheckin.countDown();
            checkinClient.join(6000);
        }
        JSONObject saved = provider(read(file)).getJSONArray("accounts").getJSONObject(0);
        check("fixture-uid".equals(saved.getString("uid")) && "done".equals(saved.getString("checkinOutcome"))
                && saved.getInt("checkinCredit") == 17 && !saved.getString("checkinDate").isEmpty()
                && "Fixture A".equals(saved.getString("label")), "Rotation preserves the UID and check-in metadata");
        check("access-a-new".equals(saved.getString("access")) && "access-a-new".equals(saved.getString("token"))
                && "refresh-a-new".equals(saved.getString("refresh")) && saved.getLong("expires") > now + 660000,
                "Rotation persists every credential field");
        check("spent".equals(MiniMaxTestJournal.fixture(file.getParent().toFile()).protectionTag("refresh-a")),
                "Durable rotation marks the original refresh token spent");
        check(checkinUserInfoOpens.get() == 1 && checkinStatusOpens.get() == 1, "First check-in did one UID lookup and one status request");
        checkDone(post(gateway, "/api/minimax/checkin", 200, false), true);
        check(checkinUserInfoOpens.get() == 1 && checkinStatusOpens.get() == 1, "Same-day repeat made no upstream check-in requests");
        GatewayServer reopened = reopen(file);
        checkDone(post(reopened, "/api/minimax/checkin", 200, false), true);
        check(checkinUserInfoOpens.get() == 1 && checkinStatusOpens.get() == 1, "Reopen preserved the no-upstream fence");
        checkCatalog(file, sync(reopened, 200));
        check(refreshOpens.get() == 1 && refreshBodies.size() == 1 && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                && catalogAuth.equals(Arrays.asList("Bearer access-a-new", "Bearer access-a-new")),
                "The old refresh token was sent once and both catalog requests use the rotated access token");
    }

    private static void checkDone(JSONObject reply, boolean reused) {
        check(reply.optBoolean("ok") && "done".equals(reply.optString("outcome")) && reply.optBoolean("verified")
                && reply.optInt("credit") == 17 && reply.optBoolean("reused") == reused, "Expected verified check-in result, reused=" + reused);
    }

    private static void checkinCommitFailure(Path dir) throws Exception {
        Path file = scenario(dir, "uid-terminal-write-failure");
        write(file, account("a", System.currentTimeMillis() + 900000).put("uid", ""));
        GatewayServer gateway = reopen(file);
        checkinClaimAvailable = true;
        onCheckinStatus = () -> GatewayServer.setConfigWriteHookForTests(() -> { throw new IllegalStateException("Synthetic write failure"); });
        JSONObject first;
        try {
            first = post(gateway, "/api/minimax/checkin", 200, false);
        } finally {
            GatewayServer.setConfigWriteHookForTests(null);
        }
        JSONObject durable = read(file);
        check("unknown".equals(first.optString("outcome"))
                && provider(durable).getJSONArray("accounts").getJSONObject(0).optString("uid").isEmpty()
                && "running".equals(durable.getJSONObject("checkin").getJSONObject("records").getJSONObject("minimax-code:a").optString("outcome")),
                "A failed terminal write leaves only the original intent and UID");
        JSONObject afterReopen = post(reopen(file), "/api/minimax/checkin", 200, false);
        check("unknown".equals(afterReopen.optString("outcome")) && afterReopen.optBoolean("reused")
                && checkinUserInfoOpens.get() == 1 && checkinStatusOpens.get() == 1 && checkinClaimOpens.get() == 1
                && refreshOpens.get() == 0, "An unresolved claim is not replayed after reopening");
    }

    private static void fallback(Path dir, JSONObject b) throws Exception {
        for (String mode : Arrays.asList("unsent", "rejected", "unknown")) {
            Path file = scenario(dir, mode);
            JSONObject a = account("a", 1);
            write(file, a, b);
            failBeforeSends = "unsent".equals(mode) ? 1 : 0;
            rejectRefresh = "rejected".equals(mode);
            loseRefreshResponse = "unknown".equals(mode);
            GatewayServer gateway = reopen(file);
            checkCatalog(file, sync(gateway, 200));
            check(refreshOpens.get() == 1 && refreshBodies.size() == 1 - failBeforeSends
                    && catalogAuth.equals(Collections.singletonList("Bearer access-b")), mode + ": only B fetches the catalog");
            check(provider(read(file)).getJSONArray("accounts").similar(new JSONArray(Arrays.asList(a, b))),
                    mode + ": saved account credentials are unchanged");
            if (loseRefreshResponse) {
                checkCatalog(file, sync(gateway, 200));
                checkCatalog(file, sync(reopen(file), 200));
                check(refreshOpens.get() == 1 && refreshBodies.size() == 1
                        && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                        && catalogAuth.equals(Arrays.asList("Bearer access-b", "Bearer access-b", "Bearer access-b")),
                        "Unknown A was submitted once across the live quarantine and the reopened journal fence");
            }
        }
        Path file = scenario(dir, "rotate-b");
        JSONObject a = account("a", 1);
        write(file, a, account("b", 1));
        failBeforeSends = 1;
        checkCatalog(file, sync(reopen(file), 200));
        JSONArray saved = provider(read(file)).getJSONArray("accounts");
        check(refreshOpens.get() == 2 && refreshBodies.size() == 1 && refreshBodies.get(0).contains("refresh_token=refresh-b&")
                && catalogAuth.equals(Collections.singletonList("Bearer access-b-new"))
                && saved.getJSONObject(0).similar(a) && "refresh-b-new".equals(saved.getJSONObject(1).getString("refresh")),
                "B renews with its own refresh credential, then uses its newly persisted access token for the catalog");
        System.out.println("A pre-send failure, explicit refusal and unknown outcome fall back to B; unknown A spent once across reopen; expired B rotates");
    }

    private static void boundedFallback(Path dir, JSONObject b) throws Exception {
        Path file = scenario(dir, "both-rejected");
        write(file, account("a", 1), account("b", 1), account("c", b.getLong("expires")));
        rejectRefresh = true;
        byte[] original = Files.readAllBytes(file);
        sync(reopen(file), 500);
        check(refreshOpens.get() == 2 && refreshBodies.size() == 2
                && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                && refreshBodies.get(1).contains("refresh_token=refresh-b&") && catalogAuth.isEmpty()
                && Arrays.equals(original, Files.readAllBytes(file)), "Only A and B are attempted; old catalog remains");

        file = scenario(dir, "duplicate-refresh");
        write(file, account("a", 1), account("b", 1).put("refresh", "refresh-a"), account("c", b.getLong("expires")));
        failBeforeSends = 1;
        sync(reopen(file), 500);
        check(refreshOpens.get() == 1 && refreshBodies.isEmpty() && catalogAuth.isEmpty(),
                "B cannot bypass a released fence using A's refresh credential; C is untouched");
        System.out.println("A/B rejection stops before C; duplicate refresh blocked even after pre-send fence release");
    }

    private static void save(GatewayServer gateway, JSONObject config) {
        try {
            java.lang.reflect.Method save = GatewayServer.class.getDeclaredMethod("persistConfigStrict", JSONObject.class);
            save.setAccessible(true);
            save.invoke(gateway, config);
        } catch (Exception e) { throw new AssertionError(e); }
    }

    private static void disable(GatewayServer gateway, int index) {
        try {
            JSONObject config = new JSONObject(ResponsesGatewayOfflineTest.config(gateway).toString());
            provider(config).getJSONArray("accounts").getJSONObject(index).put("enabled", false);
            save(gateway, config);
        } catch (Exception e) { throw new AssertionError(e); }
    }

    private static void rejectLateCheckinAfterReplacement(Path dir) throws Exception {
        for (String edit : Arrays.asList("known-uid", "credentials", "disable-enable", "remove-reinsert")) {
            Path file = scenario(dir, "replace-during-checkin-" + edit);
            write(file, account("a", System.currentTimeMillis() + 900000)
                    .put("uid", "known-uid".equals(edit) ? "fixture-uid" : ""));
            GatewayServer gateway = reopen(file);
            onCheckinStatus = () -> {
                JSONObject original;
                try { original = read(file); }
                catch (IOException failure) { throw new AssertionError(failure); }
                JSONObject changed = new JSONObject(original.toString());
                JSONArray accounts = provider(changed).getJSONArray("accounts");
                JSONObject account = accounts.getJSONObject(0);
                switch (edit) {
                    case "known-uid": account.put("uid", "replacement-uid"); break;
                    case "credentials": account.put("access", "replacement-access").put("refresh", "replacement-refresh"); break;
                    case "disable-enable": account.put("enabled", false); break;
                    case "remove-reinsert": accounts.remove(0); break;
                    default: throw new AssertionError(edit);
                }
                save(gateway, changed);
                if ("disable-enable".equals(edit) || "remove-reinsert".equals(edit)) save(gateway, original);
            };
            JSONObject reply = post(gateway, "/api/minimax/checkin", 200, false);
            JSONObject durable = read(file);
            JSONObject fence = durable.getJSONObject("checkin").getJSONObject("records").getJSONObject("minimax-code:a");
            JSONObject account = provider(durable).getJSONArray("accounts").getJSONObject(0);
            check("account_changed".equals(reply.optString("outcome")) && "running".equals(fence.optString("outcome"))
                    && !account.has("checkinOutcome") && account.optString("uid").equals("known-uid".equals(edit) ? "replacement-uid" : ""),
                    edit + ": stale check-in cannot enrich the account or write a terminal outcome");
        }
    }

    private static void rejectLateRotationAfterReplacement(Path dir, JSONObject b) throws Exception {
        for (String edit : Arrays.asList("credentials", "known-uid", "untrusted-first-uid", "disable-enable", "remove-reinsert")) {
            Path file = scenario(dir, "replace-during-refresh-" + edit);
            JSONObject a = account("a", 1).put("uid", "untrusted-first-uid".equals(edit) ? "" : "original-uid");
            write(file, a, b);
            GatewayServer gateway = reopen(file);
            JSONObject original = read(file);
            JSONObject changed = new JSONObject(original.toString());
            JSONArray accounts = provider(changed).getJSONArray("accounts");
            JSONObject current = accounts.getJSONObject(0);
            switch (edit) {
                case "credentials":
                    current.put("access", "replacement-access").put("token", "replacement-access").put("refresh", "replacement-refresh");
                    break;
                case "known-uid":
                case "untrusted-first-uid":
                    current.put("uid", "replacement-uid");
                    break;
                case "disable-enable":
                    current.put("status", "OFF");
                    break;
                case "remove-reinsert":
                    accounts.remove(0);
                    break;
                default: throw new AssertionError(edit);
            }
            boolean restore = "disable-enable".equals(edit) || "remove-reinsert".equals(edit);
            onRefreshResponse = () -> {
                save(gateway, changed);
                if (restore) save(gateway, original);
            };
            sync(gateway, 500);
            check(refreshOpens.get() == 1 && refreshBodies.size() == 1 && catalogAuth.isEmpty()
                    && read(file).similar(restore ? original : changed), edit + ": late A rotation cannot change the config or fall back to B");
            check("unknown".equals(MiniMaxTestJournal.fixture(file.getParent().toFile()).protectionTag("refresh-a")),
                    edit + ": A's submitted refresh token retains its pending fence");
        }
    }

    private static void stopOnNonCredentialErrors(Path dir, JSONObject b) throws Exception {
        for (int status : Arrays.asList(500, 401)) {
            Path file = scenario(dir, "catalog-" + status);
            write(file, account("a", b.getLong("expires")), b);
            catalogStatus = status;
            sync(reopen(file), 500);
            check(catalogAuth.equals(status == 401 ? Arrays.asList("Bearer access-a", null) : Collections.singletonList("Bearer access-a"))
                    && refreshOpens.get() == 0, "Catalog failure retains existing authenticated/anonymous behavior without B");
        }

        for (int index = 0; index < 2; index++) {
            Path file = scenario(dir, "invalidated-during-refresh-" + index);
            write(file, account("a", 1), b);
            GatewayServer gateway = reopen(file);
            int changed = index;
            onRefreshResponse = () -> disable(gateway, changed);
            loseRefreshResponse = true;
            sync(gateway, 500);
            check(refreshBodies.size() == 1 && catalogAuth.isEmpty()
                    && !provider(read(file)).getJSONArray("accounts").getJSONObject(index).getBoolean("enabled"),
                    "An invalidated A or B prevents fallback after the renewal response is lost");
        }

        Path file = scenario(dir, "invalidated-during-catalog");
        write(file, account("a", b.getLong("expires")), b);
        GatewayServer gateway = reopen(file);
        onCatalogResponse = () -> disable(gateway, 0);
        sync(gateway, 409);
        check(catalogAuth.equals(Collections.singletonList("Bearer access-a")) && refreshOpens.get() == 0
                && "old-model".equals(provider(read(file)).getJSONArray("models").getString(0)),
                "Concurrent invalidation discards A's catalog and does not call B");

        file = scenario(dir, "persistence-failure");
        write(file, account("a", b.getLong("expires")), b);
        GatewayServer unwritable = reopen(file);
        byte[] original = Files.readAllBytes(file);
        GatewayServer.setConfigWriteHookForTests(() -> { throw new IllegalStateException("Synthetic write failure"); });
        try {
            sync(unwritable, 409);
        } finally {
            GatewayServer.setConfigWriteHookForTests(null);
        }
        check(catalogAuth.equals(Collections.singletonList("Bearer access-a")) && refreshOpens.get() == 0
                && Arrays.equals(original, Files.readAllBytes(file)), "Catalog write failure does not call B or replace the old catalog");

        file = scenario(dir, "cancelled");
        write(file, account("a", 1), b);
        GatewayServer cancelled = reopen(file);
        onRefreshResponse = () -> { throw new java.util.concurrent.CancellationException("Synthetic cancellation"); };
        sync(cancelled, 500);
        check(refreshBodies.size() == 1 && catalogAuth.isEmpty(), "Wrapped cancellation does not start B");
        file = scenario(dir, "interrupted");
        write(file, account("a", 1), b);
        onRefreshResponse = () -> Thread.currentThread().interrupt();
        loseRefreshResponse = true;
        sync(reopen(file), 500, true);
        check(refreshBodies.size() == 1 && catalogAuth.isEmpty(), "Interruption is retained and does not start B");

        file = scenario(dir, "interrupted-with-valid-refresh");
        write(file, account("a", 1), b);
        GatewayServer interruptedAfterRefresh = reopen(file);
        interruptedAfterRefresh.setMiniMaxRefreshForTests(token -> {
            MiniMaxAuth.SignIn next = MiniMaxAuth.refreshChecked(token);
            Thread.currentThread().interrupt();
            return next;
        });
        sync(interruptedAfterRefresh, 500, true);
        JSONObject saved = provider(read(file));
        check(refreshBodies.size() == 1 && catalogAuth.isEmpty(), "Interruption prevents catalog and fallback");
        check("refresh-a-new".equals(saved.getJSONArray("accounts").getJSONObject(0).getString("refresh")),
                "A valid rotation is saved despite interruption");
        check("old-model".equals(saved.getJSONArray("models").getString(0)), "Interruption preserves the catalog");
        checkCatalog(file, sync(interruptedAfterRefresh, 200));
        check(refreshBodies.size() == 1 && catalogAuth.equals(Collections.singletonList("Bearer access-a-new")),
                "The next sync uses A's saved access token without refreshing again");
        file = scenario(dir, "interrupted-during-config-write");
        write(file, account("a", 1), b);
        GatewayServer interruptedDuringWrite = reopen(file);
        GatewayServer.setConfigWriteHookForTests(() -> Thread.currentThread().interrupt());
        try { sync(interruptedDuringWrite, 500, true); }
        finally { GatewayServer.setConfigWriteHookForTests(null); }
        checkCatalog(file, sync(interruptedDuringWrite, 200));
        check(refreshBodies.size() == 1 && catalogAuth.equals(Collections.singletonList("Bearer access-a-new")),
                "An interrupt during the config write leaves the rotated credentials usable");
        System.out.println("Catalog errors, concurrent A/B invalidation, persistence failure, cancellation and interruption never start fallback");
    }

    private static JSONObject oauth(String id, long expires) {
        return account(id, expires).put("type", "oauth");
    }

    private static void scheduledEligibilityAndBound(Path dir) throws Exception {
        Path file = scenario(dir, "scheduled-eligibility");
        long now = System.currentTimeMillis();
        write(file, oauth("a", now - 2000), oauth("b", now + 30_000),
                oauth("too-early", now + 8 * 60_000), oauth("disabled", now - 5000).put("enabled", false),
                oauth("duplicate", now - 5000), oauth("dupe-disabled", now - 5000)
                        .put("refresh", "refresh-duplicate").put("enabled", false));
        JSONObject config = read(file);
        config.getJSONArray("providers").put(new JSONObject().put("id", "github-copilot")
                .put("accounts", new JSONArray().put(account("github", now + 4 * 60_000))
                        .put(oauth("unknown-expiry", 0)).put(account("non-oauth", now - 5000).put("type", "key"))));
        Files.writeString(file, config.toString(), StandardCharsets.UTF_8);
        AtomicBoolean network = new AtomicBoolean();
        AtomicLong elapsed = new AtomicLong();
        try (TokenMaintenance maintenance = reopen(file).newTokenMaintenance(network::get, elapsed::get)) {
            maintenance.sweep();
            check(refreshBodies.isEmpty() && copilotSends.isEmpty(), "Unvalidated network defers all sends");
            network.set(true);
            maintenance.sweep();
            check(refreshBodies.size() == 2 && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                    && refreshBodies.get(1).contains("refresh_token=refresh-b&") && copilotSends.isEmpty(),
                    "The earliest two eligible credentials are sent in a single sweep");
            maintenance.sweep();
            check(copilotSends.isEmpty(), "A repeated signal cannot bypass sweep spacing");
            elapsed.addAndGet(30_000L);
            maintenance.sweep();
            check(refreshBodies.size() == 2 && copilotSends.equals(Collections.singletonList("Bearer refresh-github"))
                    && catalogAuth.isEmpty(), "Only the remaining eligible Copilot account gets an exchange (MiniMax sends="
                            + refreshBodies.size() + ", Copilot sends=" + copilotSends.size() + ", catalog sends=" + catalogAuth.size() + ")");
            JSONObject saved = read(file);
            JSONObject github = saved.getJSONArray("providers").getJSONObject(1).getJSONArray("accounts").getJSONObject(0);
            check("copilot-new".equals(github.getString("access")) && "refresh-github".equals(github.getString("refresh"))
                    && github.getLong("expires") > now, "Copilot short-lived credential persisted with its original minting token");
            check("refresh-b-new".equals(provider(saved).getJSONArray("accounts").getJSONObject(1).getString("refresh")),
                    "MiniMax rotation persisted through the same journal and config path");
        }
    }

    private static void scheduledBackoffAndPoison(Path dir) throws Exception {
        Path file = scenario(dir, "scheduled-fence");
        write(file, oauth("a", System.currentTimeMillis() - 2000L));
        AtomicLong elapsed = new AtomicLong();
        failBeforeSends = 1;
        GatewayServer gateway = reopen(file);
        try (TokenMaintenance maintenance = gateway.newTokenMaintenance(() -> true, elapsed::get)) {
            maintenance.sweep();
            check(refreshOpens.get() == 1 && refreshBodies.isEmpty(), "Proven pre-send failure transmits no body");
            elapsed.set(119_999L);
            maintenance.sweep();
            check(refreshOpens.get() == 1, "Signals during backoff do not open a second connection");
            elapsed.set(240_000L);
            loseRefreshResponse = true;
            maintenance.sweep();
            check(refreshBodies.size() == 1, "A definitely unsent credential may be sent once after backoff");
            elapsed.set(4_000_000L);
            maintenance.sweep();
            check(refreshBodies.size() == 1 && refreshOpens.get() == 2, "Lost response suppresses proactive replay");
        }
        elapsed.set(0L);
        try (TokenMaintenance maintenance = reopen(file).newTokenMaintenance(() -> true, elapsed::get)) {
            maintenance.sweep();
            check(refreshBodies.size() == 1 && refreshOpens.get() == 2, "Durable journal blocks replay after reopening");
        }
    }

    private static void scheduledCopilotReauth(Path dir) throws Exception {
        Path file = scenario(dir, "scheduled-copilot-reauth");
        JSONObject account = oauth("github", System.currentTimeMillis() - 2000L);
        JSONObject config = new JSONObject().put("providers", new JSONArray()
                .put(new JSONObject().put("id", "github-copilot").put("accounts", new JSONArray().put(account))));
        Files.writeString(file, config.toString(), StandardCharsets.UTF_8);
        GatewayServer gateway = reopen(file);
        AtomicLong elapsed = new AtomicLong();
        copilotStatus = 401;
        try (TokenMaintenance maintenance = gateway.newTokenMaintenance(() -> true, elapsed::get)) {
            maintenance.sweep();
            elapsed.set(4_000_000L);
            maintenance.sweep();
            check(copilotSends.equals(Collections.singletonList("Bearer refresh-github")), "Rejected Copilot revision stays deferred");
            account.put("refresh", "replacement-github");
            save(gateway, config);
            copilotStatus = 200;
            elapsed.addAndGet(30_000L);
            maintenance.sweep();
            check(copilotSends.equals(Arrays.asList("Bearer refresh-github", "Bearer replacement-github")),
                    "A new credential revision clears the Copilot deferral");
        }
    }

    private static void scheduledDoesNotResurrect(Path dir) throws Exception {
        Path file = scenario(dir, "scheduled-no-resurrection");
        long due = System.currentTimeMillis() - 2000L;
        write(file, oauth("a", due - 1000), oauth("b", due), oauth("c", due + 1000));
        GatewayServer gateway = reopen(file);
        JSONObject changed = read(file);
        JSONArray accounts = provider(changed).getJSONArray("accounts");
        accounts.getJSONObject(1).put("enabled", false);
        accounts.remove(0);
        onRefreshResponse = () -> save(gateway, changed);
        AtomicLong elapsed = new AtomicLong();
        TokenMaintenance maintenance = gateway.newTokenMaintenance(() -> true, elapsed::get);
        maintenance.sweep();
        maintenance.close();
        elapsed.addAndGet(4_000_000L);
        maintenance.sweep();
        JSONArray remaining = provider(read(file)).getJSONArray("accounts");
        check(refreshBodies.size() == 1 && refreshBodies.get(0).contains("refresh_token=refresh-a&")
                && remaining.length() == 2 && !remaining.getJSONObject(0).getBoolean("enabled")
                && "refresh-c".equals(remaining.getJSONObject(1).getString("refresh")),
                "The deleted rotation stays fenced, the disabled account is skipped, and stop prevents a later C send");
    }

    private static void scheduledSharesPassiveLease(Path dir) throws Exception {
        Path file = scenario(dir, "scheduled-passive-lease");
        write(file, oauth("a", System.currentTimeMillis() - 2000L));
        GatewayServer gateway = reopen(file);
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onRefreshResponse = () -> {
            sent.countDown();
            try { check(release.await(5, TimeUnit.SECONDS), "Release the passive rotation"); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        FutureTask<JSONObject> passive = new FutureTask<>(() -> sync(gateway, 200));
        new Thread(passive, "fixture-passive-refresh").start();
        CountDownLatch queued = new CountDownLatch(4);
        try (TokenMaintenance maintenance = gateway.newTokenMaintenance(() -> { queued.countDown(); return true; }, () -> 0L)) {
            FutureTask<Void> proactive = new FutureTask<>(() -> { maintenance.sweep(); return null; });
            try {
                check(sent.await(5, TimeUnit.SECONDS), "Passive refresh sent one body");
                new Thread(proactive, "fixture-proactive-refresh").start();
                check(queued.await(5, TimeUnit.SECONDS), "Proactive pass loaded the same account while the response was pending");
            } finally { release.countDown(); }
            checkCatalog(file, passive.get(5, TimeUnit.SECONDS));
            proactive.get(5, TimeUnit.SECONDS);
            check(refreshOpens.get() == 1 && refreshBodies.size() == 1,
                    "Passive and proactive contenders share one exchange and one durable rotation");
        }
    }

    public static void main(String[] args) throws Exception {
        installHttpsFixture();
        Path dir = Files.createTempDirectory("minimax-sync-recovery-");
        try {
            JSONObject b = account("b", System.currentTimeMillis() + 3600000);
            Path file = scenario(dir, "disabled");
            disabledFirst(file, b);

            file = scenario(dir, "healthy-first");
            write(file, account("a", b.getLong("expires")), account("b", 1));
            checkCatalog(file, sync(reopen(file), 200));
            check(catalogAuth.equals(Collections.singletonList("Bearer access-a")) && refreshOpens.get() == 0,
                    "Healthy A is the sole request; expired B is untouched");

            file = scenario(dir, "sole-account");
            recoverUnsent(file);
            preserveUnknownFence(file);
            fallback(dir, b);
            boundedFallback(dir, b);
            concurrentCheckin(dir);
            checkinCommitFailure(dir);
            rejectLateCheckinAfterReplacement(dir);
            rejectLateRotationAfterReplacement(dir, b);
            stopOnNonCredentialErrors(dir, b);
            scheduledEligibilityAndBound(dir);
            scheduledBackoffAndPoison(dir);
            scheduledCopilotReauth(dir);
            scheduledDoesNotResurrect(dir);
            scheduledSharesPassiveLease(dir);
            System.out.println("MiniMaxSyncRecoveryHttpTest passed");
        } finally {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(path);
            }
        }
    }
}
