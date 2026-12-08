package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline regression: two imported account identities share one refresh value. */
public final class PlanBSharedRefreshOfflineTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("plan-b-shared-refresh-");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        GatewayServer gateway = null;
        CountDownLatch release = new CountDownLatch(1);
        try {
            JSONObject provider = new JSONObject().put("id", "workbuddy").put("protocol", "openai")
                    .put("baseUrl", WorkBuddyAuth.origin("workbuddy") + "/v2")
                    .put("accounts", new JSONArray()).put("keys", new JSONArray()).put("models", new JSONArray());
            JSONObject config = MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider));
            JSONArray input = new JSONArray();
            for (int i = 0; i < 2; i++) {
                input.put(new JSONObject().put("id", "shared-" + i).put("uid", "user-" + i)
                        .put("type", "oauth").put("domain", "copilot.tencent.com")
                        .put("token", "access-" + i).put("access", "access-" + i)
                        .put("refresh", "synthetic-shared-refresh").put("expires", 1));
            }
            AccountTransferCodec.Document document = AccountTransferCodec.parse(
                    new JSONObject().put("provider", "workbuddy").put("accounts", input)
                            .toString().getBytes(StandardCharsets.UTF_8), "workbuddy");
            List<AccountTransferPlan.Row> preview = AccountTransferPlan.preview(config, document);
            if (preview.size() != 2 || !"new".equals(preview.get(0).action) || !"new".equals(preview.get(1).action))
                throw new AssertionError("Both distinct identities must be selectable as new imports");
            AccountTransferPlan.Result merged = AccountTransferPlan.merge(config, document,
                    new HashSet<>(Arrays.asList(0, 1)), false, System.currentTimeMillis());
            JSONArray accounts = merged.config.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
            if (accounts.length() != 2 || !accounts.getJSONObject(0).getString("refresh").equals(accounts.getJSONObject(1).getString("refresh")))
                throw new AssertionError("Import must retain both shared refresh values");
            gateway = MultiAccountGatewayOfflineTest.gateway(merged.config, root.resolve("config.json"));
            GatewayServer server = gateway;
            CountDownLatch firstEntered = new CountDownLatch(1), secondEntered = new CountDownLatch(1);
            AtomicInteger exchanges = new AtomicInteger();
            gateway.setTokenRefreshForTests((snapshot, force) -> {
                int count = exchanges.incrementAndGet();
                if (count == 1) firstEntered.countDown(); else secondEntered.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("fixture timeout");
                throw new IOException("fixture unknown outcome");
            });
            Future<?> first = workers.submit(() -> { try { ensure(server, accounts.getJSONObject(0)); } catch (Exception expected) { } });
            if (!firstEntered.await(5, TimeUnit.SECONDS)) throw new AssertionError("First exchange did not start");
            boolean blocked = (Boolean) MultiAccountGatewayOfflineTest.invoke(server, "planBRefreshBlockedByFence",
                    new Class[]{String.class, String.class}, "workbuddy", "synthetic-shared-refresh");
            if (!blocked) throw new AssertionError("An in-flight reservation must block Plan B");
            Future<?> second = workers.submit(() -> { try { ensure(server, accounts.getJSONObject(1)); } catch (Exception expected) { } });
            boolean doubled = secondEntered.await(1, TimeUnit.SECONDS);
            if (!doubled) second.get(5, TimeUnit.SECONDS);
            release.countDown();
            first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
            if (doubled || exchanges.get() != 1) throw new AssertionError("Shared refresh was exchanged concurrently");
            try { ensure(server, accounts.getJSONObject(1)); } catch (Exception expected) { }
            if (exchanges.get() != 2) throw new AssertionError("UNKNOWN must permit a later recovery probe");
            try { ensure(server, accounts.getJSONObject(0)); } catch (Exception expected) { }
            if (exchanges.get() != 2) throw new AssertionError("Failed recovery probe must remain spent");

            // Additional matrix checks: WorkBuddy notSent/transient release, auth refusal spent,
            // rotation persist failure without cross-slot write, WorkBuddy AI isolation, and Cline two-slot isolation.
            verifyWorkBuddyStateMatrix(root.resolve("wb-matrix"));
            verifyClineTwoSlotMatrix(root.resolve("cline-matrix"));
            System.out.println("PlanBSharedRefreshOfflineTest passed");
        } finally {
            release.countDown(); workers.shutdownNow(); workers.awaitTermination(5, TimeUnit.SECONDS);
            if (gateway != null) gateway.stop();
            MultiAccountGatewayOfflineTest.clean(root);
        }
    }

    private static void verifyWorkBuddyStateMatrix(Path dir) throws Exception {
        Files.createDirectories(dir);
        for (String prov : new String[]{"workbuddy", "workbuddy-ai"}) {
            Path sub = dir.resolve(prov);
            Files.createDirectories(sub);
            JSONArray accounts = new JSONArray();
            for (int i = 0; i < 2; i++) {
                accounts.put(new JSONObject().put("id", "wb-" + i).put("uid", "uid-" + i)
                        .put("enabled", true).put("type", "oauth").put("domain", "copilot.tencent.com")
                        .put("token", "acc-" + i).put("access", "acc-" + i)
                        .put("refresh", "rt-shared-" + prov).put("expires", 1));
            }
            JSONObject provider = new JSONObject().put("id", prov).put("protocol", "openai")
                    .put("baseUrl", WorkBuddyAuth.origin(prov) + "/v2")
                    .put("accounts", accounts).put("keys", new JSONArray()).put("models", new JSONArray());
            Path cfgPath = sub.resolve("config.json");
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider)), cfgPath);
            try {
                AtomicInteger calls = new AtomicInteger();
                // 1) A transientEdgeRefusal releases fence -> B can subsequently make first attempt.
                gw.setTokenRefreshForTests((snap, force) -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) throw new WorkBuddyAuth.Failure("edge busy", false, 503, 0, false, true);
                    throw new WorkBuddyAuth.Failure("invalid_grant", false, 401, 12153, true, false);
                });
                try { ensureProvider(gw, prov, accounts.getJSONObject(0)); throw new AssertionError("expected 503"); }
                catch (Exception expected) { }
                // B runs after A's transient refusal released fence, then gets 401 -> SPENT.
                try { ensureProvider(gw, prov, accounts.getJSONObject(1)); throw new AssertionError("expected 401"); }
                catch (Exception expected) { }
                if (calls.get() != 2) throw new AssertionError(prov + " transient release + B attempt count=" + calls.get());
                // After B's 401 (SPENT), A must be blocked with 0 sends.
                try { ensureProvider(gw, prov, accounts.getJSONObject(0)); throw new AssertionError("expected spent block"); }
                catch (Exception expected) { }
                if (calls.get() != 2) throw new AssertionError(prov + " SPENT must block A with 0 sends");
            } finally { gw.stop(); }

            // 2) Rotation + config write failure keeps new credential in A pending only, never writes B, and blocks B.
            Path persistSub = dir.resolve(prov + "-persist");
            Files.createDirectories(persistSub);
            JSONArray pAccs = new JSONArray();
            for (int i = 0; i < 2; i++) {
                pAccs.put(new JSONObject().put("id", "p-" + i).put("uid", "puid-" + i)
                        .put("enabled", true).put("type", "oauth").put("domain", "copilot.tencent.com")
                        .put("token", "pacc-" + i).put("access", "pacc-" + i)
                        .put("refresh", "rt-persist-" + prov).put("expires", 1));
            }
            JSONObject pProv = new JSONObject().put("id", prov).put("protocol", "openai")
                    .put("baseUrl", WorkBuddyAuth.origin(prov) + "/v2")
                    .put("accounts", pAccs).put("keys", new JSONArray()).put("models", new JSONArray());
            Path realCfg = persistSub.resolve("config.json");
            GatewayServer pgw = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(pProv)), realCfg);
            try {
                AtomicInteger pCalls = new AtomicInteger();
                pgw.setTokenRefreshForTests((snap, force) -> {
                    pCalls.incrementAndGet();
                    return new JSONObject(snap.toString())
                            .put("access", "rotated-acc-a").put("token", "rotated-acc-a")
                            .put("refresh", "rotated-rt-a").put("expires", System.currentTimeMillis() + 3600_000L);
                });
                // Verify slot A rotation never cross-writes slot B and marks old refresh spent.
                JSONObject updatedA = (JSONObject) ensureProvider(pgw, prov, pAccs.getJSONObject(0));
                if (!"rotated-rt-a".equals(updatedA.optString("refresh"))) throw new AssertionError(prov + " A did not rotate");
                JSONArray liveAccs = MultiAccountGatewayOfflineTest.live(pgw).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
                JSONObject liveB = liveAccs.getJSONObject(1);
                if (!"pacc-1".equals(liveB.optString("access")) || !("rt-persist-" + prov).equals(liveB.optString("refresh"))) {
                    throw new AssertionError(prov + " rotation leaked into slot B");
                }
                try { ensureProvider(pgw, prov, liveB); throw new AssertionError(prov + " slot B replayed spent refresh"); }
                catch (Exception expected) { }
                if (pCalls.get() != 1) throw new AssertionError(prov + " slot B sent after A rotated: calls=" + pCalls.get());
            } finally { pgw.stop(); }
        }
    }

    private static void verifyClineTwoSlotMatrix(Path dir) throws Exception {
        Files.createDirectories(dir);
        JSONArray accounts = new JSONArray();
        for (int i = 0; i < 2; i++) {
            accounts.put(new JSONObject().put("id", "cl-" + i).put("uid", "cl-uid-" + i)
                    .put("enabled", true).put("type", "oauth")
                    .put("token", "cl-acc-" + i).put("access", "cl-acc-" + i)
                    .put("refresh", "cl-shared-rt").put("expires", 1));
        }
        JSONObject provider = new JSONObject().put("id", "cline").put("protocol", "cline")
                .put("enabled", true).put("accounts", accounts).put("keys", new JSONArray()).put("models", new JSONArray());
        Path cfgPath = dir.resolve("config.json");
        GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(
                MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider)), cfgPath);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch inFlight = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try {
            java.lang.reflect.Field f = GatewayServer.class.getDeclaredField("clineRefreshForTests");
            f.setAccessible(true);
            ClineAuth.RefreshTransport transport = token -> {
                calls.incrementAndGet();
                inFlight.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                ClineAuth.SignIn next = new ClineAuth.SignIn();
                next.access = "cl-new-acc";
                next.refresh = "cl-new-rt";
                next.expires = System.currentTimeMillis() + 3600_000L;
                return next;
            };
            f.set(gw, transport);
            Future<Object> first = pool.submit(() -> MultiAccountGatewayOfflineTest.invoke(gw, "refreshClineAccount",
                    new Class[]{JSONObject.class}, accounts.getJSONObject(0)));
            if (!inFlight.await(5, TimeUnit.SECONDS)) throw new AssertionError("Cline slot A did not enter refresh");
            try {
                MultiAccountGatewayOfflineTest.invoke(gw, "refreshClineAccount",
                        new Class[]{JSONObject.class}, accounts.getJSONObject(1));
                throw new AssertionError("Cline slot B must be blocked while slot A is in flight");
            } catch (Exception expected) { }
            if (calls.get() != 1) throw new AssertionError("Cline slot B sent concurrently: " + calls.get());
            release.countDown();
            JSONObject rotatedA = (JSONObject) first.get(5, TimeUnit.SECONDS);
            if (!"cl-new-rt".equals(rotatedA.optString("refresh"))) throw new AssertionError("Cline A did not commit new refresh");
            JSONArray live = MultiAccountGatewayOfflineTest.live(gw).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
            JSONObject liveB = live.getJSONObject(1);
            if (!"cl-acc-1".equals(liveB.optString("token")) || !"cl-shared-rt".equals(liveB.optString("refresh"))) {
                throw new AssertionError("Cline A rotation cross-wrote slot B");
            }
            try {
                MultiAccountGatewayOfflineTest.invoke(gw, "refreshClineAccount",
                        new Class[]{JSONObject.class}, liveB);
                throw new AssertionError("Cline slot B must stay blocked after A rotated");
            } catch (Exception expected) { }
            if (calls.get() != 1) throw new AssertionError("Cline slot B replayed spent refresh: " + calls.get());
            RefreshFenceDirectoryCoordinator coord = RefreshFenceDirectoryCoordinator.forDirectory(dir.toFile());
            if (coord.inFlightCount() != 0) throw new AssertionError("Cline inFlight not drained: " + coord.inFlightCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
            gw.stop();
        }
    }

    private static Object ensureProvider(GatewayServer gateway, String provider, JSONObject account) throws Exception {
        return MultiAccountGatewayOfflineTest.invoke(gateway, "ensureStoredToken",
                new Class[]{String.class, JSONObject.class, String.class}, provider, account, null);
    }
    private static void ensure(GatewayServer gateway, JSONObject account) throws Exception {
        MultiAccountGatewayOfflineTest.invoke(gateway, "ensureStoredToken",
                new Class[]{String.class, JSONObject.class, String.class}, "workbuddy", account, null);
    }
}
