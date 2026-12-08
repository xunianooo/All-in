package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercises the gateway's two-slot path while the first response awaits its account CAS. */
public final class RaccoonCommitInFlightOfflineTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("raccoon-commit-flight-");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch atCommit = new CountDownLatch(1), proceed = new CountDownLatch(1);
        GatewayServer gateway = null;
        try {
            JSONArray accounts = new JSONArray();
            for (int i = 0; i < 2; i++) accounts.put(new JSONObject().put("id", "slot-" + i)
                    .put("enabled", true).put("source", "browser").put("access", "access-" + i)
                    .put("token", "access-" + i).put("refresh", "shared-refresh").put("expires", 1));
            JSONObject provider = new JSONObject().put("id", "raccoon").put("enabled", true)
                    .put("accounts", accounts).put("keys", new JSONArray()).put("models", new JSONArray());
            gateway = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider)), root.resolve("config.json"));
            GatewayServer server = gateway;
            AtomicInteger calls = new AtomicInteger();
            server.setRaccoonRefreshTransportForTests((path, body) -> {
                calls.incrementAndGet();
                return new RaccoonRefreshService.Response(200, new JSONObject().put("code", 0)
                        .put("data", new JSONObject().put("access_token", "new-access")
                                .put("refresh_token", "new-refresh").put("expires_in", 3600)));
            });
            server.setRaccoonBeforeCommitForTests(() -> {
                atCommit.countDown();
                try { if (!proceed.await(5, TimeUnit.SECONDS)) throw new AssertionError("commit timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            });
            Future<?> first = workers.submit(() -> {
                try { ensure(server, "slot-0"); } catch (Exception e) { throw new RuntimeException(e); }
            });
            if (!atCommit.await(5, TimeUnit.SECONDS)) {
                if (first.isDone()) first.get();
                throw new AssertionError("first response did not reach commit");
            }
            Future<?> second = workers.submit(() -> {
                try { ensure(server, "slot-1"); throw new AssertionError("shared credential was not blocked"); }
                catch (Exception expected) { }
            });
            second.get(5, TimeUnit.SECONDS);
            if (calls.get() != 1) throw new AssertionError("second slot sent before first commit");
            proceed.countDown();
            first.get(5, TimeUnit.SECONDS);
            JSONObject firstSlot = (JSONObject) ensure(server, "slot-0");
            if (!"new-refresh".equals(firstSlot.optString("refresh"))) throw new AssertionError("rotation not committed");
            JSONArray live = MultiAccountGatewayOfflineTest.live(server).getJSONArray("providers")
                    .getJSONObject(0).getJSONArray("accounts");
            assertSlotB(live, "memory");
            JSONObject persisted = new JSONObject(new String(Files.readAllBytes(root.resolve("config.json")),
                    java.nio.charset.StandardCharsets.UTF_8));
            assertSlotB(persisted.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts"), "disk");
            try { ensure(server, "slot-1"); throw new AssertionError("spent credential replayed"); }
            catch (Exception expected) { }
            if (calls.get() != 1) throw new AssertionError("old shared credential replayed");
            commitCrashKeepsRotationSpent(root.resolve("crash"));
            pendingRotationMatchesScheduledDeadline(root.resolve("pending-key"));
            System.out.println("RaccoonCommitInFlightOfflineTest passed");
        } finally {
            proceed.countDown(); workers.shutdownNow(); workers.awaitTermination(5, TimeUnit.SECONDS);
            if (gateway != null) gateway.stop();
            MultiAccountGatewayOfflineTest.clean(root);
        }
    }
    private static void commitCrashKeepsRotationSpent(Path root) throws Exception {
        Files.createDirectories(root);
        JSONArray accounts = new JSONArray().put(new JSONObject().put("id", "a").put("enabled", true)
                .put("source", "browser").put("access", "old-access").put("refresh", "old-refresh").put("expires", 1));
        JSONObject provider = new JSONObject().put("id", "raccoon").put("enabled", true)
                .put("accounts", accounts).put("keys", new JSONArray()).put("models", new JSONArray());
        JSONObject config = MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider));
        AtomicInteger calls = new AtomicInteger();
        GatewayServer first = MultiAccountGatewayOfflineTest.gateway(config, root.resolve("config.json"));
        try {
            first.setRaccoonRefreshTransportForTests((path, body) -> {
                calls.incrementAndGet();
                return new RaccoonRefreshService.Response(200, new JSONObject().put("code", 0)
                        .put("data", new JSONObject().put("access_token", "new-access")
                                .put("refresh_token", "new-refresh").put("expires_in", 3600)));
            });
            first.setRaccoonBeforeCommitForTests(() -> { throw new IllegalStateException("injected commit failure"); });
            try { ensure(first, "a"); throw new AssertionError("commit failure not propagated"); }
            catch (Exception expected) { }
        } finally { first.stop(); }
        GatewayServer restarted = MultiAccountGatewayOfflineTest.gateway(config, root.resolve("config.json"));
        try {
            restarted.setRaccoonRefreshTransportForTests((path, body) -> {
                calls.incrementAndGet();
                throw new AssertionError("spent refresh replayed after restart");
            });
            try { ensure(restarted, "a"); throw new AssertionError("spent refresh was accepted"); }
            catch (Exception expected) { }
            if (calls.get() != 1) throw new AssertionError("unexpected refresh calls: " + calls.get());
        } finally { restarted.stop(); }
    }
    private static void assertSlotB(JSONArray accounts, String location) throws Exception {
        JSONObject b = accounts.getJSONObject(1);
        if (!"slot-1".equals(b.optString("id")) || !"access-1".equals(b.optString("access"))
                || !"access-1".equals(b.optString("token"))
                || !"shared-refresh".equals(b.optString("refresh"))) {
            throw new AssertionError("slot B changed after A rotation in " + location);
        }
    }
    private static void pendingRotationMatchesScheduledDeadline(Path root) throws Exception {
        Files.createDirectories(root);
        JSONArray accounts = new JSONArray().put(new JSONObject().put("id", "acc-1").put("name", "before")
                .put("enabled", true).put("source", "browser").put("access", "old-access")
                .put("token", "old-access").put("refresh", "old-refresh").put("expires", 1));
        JSONObject provider = new JSONObject().put("id", "raccoon").put("enabled", true)
                .put("accounts", accounts).put("keys", new JSONArray()).put("models", new JSONArray());
        JSONObject config = MultiAccountGatewayOfflineTest.config(new JSONArray().put(provider));
        AtomicInteger calls = new AtomicInteger();
        GatewayServer server = MultiAccountGatewayOfflineTest.gateway(config, root.resolve("config.json"));
        try {
            server.setRaccoonRefreshTransportForTests((path, body) -> {
                calls.incrementAndGet();
                return new RaccoonRefreshService.Response(200, new JSONObject().put("code", 0)
                        .put("data", new JSONObject().put("access_token", "new-access")
                                .put("refresh_token", "new-refresh").put("expires_in", 3600)));
            });
            server.setRaccoonBeforeCommitForTests(() -> {
                try {
                    JSONObject liveCfg = MultiAccountGatewayOfflineTest.live(server);
                    liveCfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts")
                            .getJSONObject(0).put("name", "renamed-concurrently");
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            try { ensure(server, "acc-1"); throw new AssertionError("expected CAS mismatch"); }
            catch (Exception expected) { }
            server.setRaccoonBeforeCommitForTests(null);
            JSONObject liveAcc = MultiAccountGatewayOfflineTest.live(server).getJSONArray("providers")
                    .getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
            long deadlineBefore = (Long) MultiAccountGatewayOfflineTest.invoke(server, "scheduledTokenDeadline",
                    new Class[]{String.class, JSONObject.class}, "raccoon", liveAcc);
            if (deadlineBefore != 0L) throw new AssertionError("pending rotation must force scheduledTokenDeadline=0, got " + deadlineBefore);
            JSONObject recovered = (JSONObject) ensure(server, "acc-1");
            if (!"new-refresh".equals(recovered.optString("refresh")) || !"new-access".equals(recovered.optString("access"))) {
                throw new AssertionError("pending rotation was not committed: " + recovered);
            }
            if (!"renamed-concurrently".equals(recovered.optString("name"))) {
                throw new AssertionError("concurrent non-credential edit lost: " + recovered);
            }
            if (calls.get() != 1) throw new AssertionError("recovery must not replay refresh: calls=" + calls.get());
            long deadlineAfter = (Long) MultiAccountGatewayOfflineTest.invoke(server, "scheduledTokenDeadline",
                    new Class[]{String.class, JSONObject.class}, "raccoon", recovered);
            if (deadlineAfter == 0L) throw new AssertionError("pending rotation was not cleared after commit");
        } finally { server.stop(); }
    }
    private static Object ensure(GatewayServer server, String id) throws Exception {
        return MultiAccountGatewayOfflineTest.invoke(server, "ensureRaccoonToken",
                new Class[]{String.class, String.class, int.class}, id, null, 0);
    }
}
