package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Loopback management HTTP with all CatPaw requests intercepted before opening a socket. */
public final class CatPawReloginHttpTest {
    private static final String BASE = CatPawRelogin.PATH;
    private static final String STANDARD = CatPawRelogin.STANDARD_PATH;
    private static volatile String token = "fresh-a";
    private static volatile JSONObject identity = identity("uid-a");
    private static volatile java.util.Map<String, JSONObject> savedIdentities = java.util.Collections.emptyMap();
    private static volatile JSONObject quota = quota(0);
    private static volatile Runnable duringOpen;
    private static volatile Runnable duringIdentity;
    private static volatile Runnable duringBalance;
    private static volatile String balanceToken;
    private static volatile int authorizations;
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static JSONObject identity(String uid) {
        return new JSONObject().put("code", 0).put("data", new JSONObject().put("userId", uid).put("userName", "different name"));
    }

    private static JSONObject quota(int value) {
        return new JSONObject().put("code", 0).put("data", new JSONObject().put("availableCredits", value));
    }

    private static void installFixture() {
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                if (!url.toString().startsWith(CatPawAuth.PASSPORT + "/api/gateway/")) throw new AssertionError("Unexpected HTTPS route " + url.getPath());
                return new HttpURLConnection(url) {
                    @Override public int getResponseCode() { return 200; }
                    @Override public InputStream getInputStream() {
                        JSONObject body;
                        switch (url.getPath()) {
                            case "/api/gateway/passport/login-config":
                                authorizations++;
                                Runnable opening = duringOpen;
                                if (opening != null) opening.run();
                                body = new JSONObject().put("data", new JSONObject().put("loginEntryUrl", "https://auth.fixture.invalid/login"));
                                break;
                            case "/api/gateway/passport/poll-token":
                                if (url.getQuery() == null || !url.getQuery().matches("sid=[a-f0-9]{32}")) throw new AssertionError("Expected official sid");
                                body = new JSONObject().put("data", token);
                                break;
                            case "/api/gateway/passport/current-user":
                                String credential = getRequestProperty("X-Auth-Token");
                                if (!token.equals(credential)) {
                                    body = savedIdentities.getOrDefault(credential, new JSONObject().put("code", 401));
                                    break;
                                }
                                Runnable during = duringIdentity;
                                if (during != null) during.run();
                                body = identity;
                                break;
                            case "/api/gateway/credit/balance":
                                balanceToken = getRequestProperty("X-Auth-Token");
                                Runnable balance = duringBalance;
                                if (balance != null) balance.run();
                                body = quota;
                                break;
                            default: throw new AssertionError("Unexpected CatPaw path " + url.getPath());
                        }
                        return new ByteArrayInputStream(body.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    @Override public void disconnect() { }
                    @Override public void connect() { }
                    @Override public boolean usingProxy() { return false; }
                };
            }
            @Override protected URLConnection openConnection(URL url, Proxy proxy) { return openConnection(url); }
        });
    }

    private static final class Fixture implements AutoCloseable {
        final Path file;
        final GatewayServer gateway;
        final NanoHTTPD listener;

        Fixture(Path file) throws Exception {
            this.file = file;
            JSONObject a = new JSONObject("{\"id\":\"a\",\"uid\":\"uid-a\",\"token\":\"old-a\",\"access\":\"old-a\",\"name\":\"Original\",\"label\":\"My label\",\"addedAt\":42,\"enabled\":true,\"models\":[\"account-model\"]}");
            JSONObject b = new JSONObject("{\"id\":\"b\",\"uid\":\"uid-b\",\"token\":\"old-b\",\"name\":\"Original\"}");
            b.put("access", "old-b").put("transferLoginVerified", false);
            JSONObject legacy = new JSONObject("{\"id\":\"legacy\",\"name\":\"uid-a\",\"accountId\":\"uid-a\",\"token\":\"old-legacy\"}");
            JSONObject provider = new JSONObject("{\"id\":\"catpaw\",\"protocol\":\"catpaw\",\"models\":[\"cached-model\"],\"modelMeta\":{\"cached-model\":{\"modelTypeId\":5}},\"keys\":[\"old-a\",\"old-b\",\"old-legacy\",\"independent\"]}")
                    .put("accounts", new JSONArray().put(a).put(b).put(legacy));
            JSONObject config = new JSONObject().put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "fixture-inference-key"))
                    .put("providers", new JSONArray().put(provider));
            Files.writeString(file, config.toString());
            gateway = RoutingSetupOfflineTest.server(config);
            ResponsesGatewayOfflineTest.set(gateway, "configFile", file.toFile());
            listener = new NanoHTTPD("127.0.0.1", 0) {
                @Override public Response serve(IHTTPSession session) { return gateway.serve(session); }
            };
            listener.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        }

        JSONObject get(String path) throws Exception {
            return request("GET", path, null, GatewayManagementCredential.get(), 200);
        }

        JSONObject post(String path, JSONObject body) throws Exception {
            return request("POST", path, body, GatewayManagementCredential.get(), 200);
        }

        JSONObject request(String method, String path, JSONObject body, String key, int expected) throws Exception {
            URL url = new URL("http://127.0.0.1:" + listener.getListeningPort() + path);
            HttpURLConnection client = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            try {
                client.setConnectTimeout(3000);
                client.setReadTimeout(6000);
                client.setRequestMethod(method);
                client.setRequestProperty("Connection", "close");
                if (key != null) client.setRequestProperty("Authorization", "Bearer " + key);
                if (body != null) {
                    client.setDoOutput(true);
                    client.setRequestProperty("Content-Type", "application/json");
                    try (java.io.OutputStream out = client.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
                }
                int status = client.getResponseCode();
                try (InputStream in = status >= 400 ? client.getErrorStream() : client.getInputStream()) {
                    String response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    check(status == expected, path + " status " + status + " expected " + expected + ": " + response);
                    return new JSONObject(response);
                }
            } finally { client.disconnect(); }
        }

        JSONObject provider() throws Exception {
            JSONArray providers = new JSONObject(Files.readString(file)).getJSONArray("providers");
            for (int i = 0; i < providers.length(); i++) {
                JSONObject provider = providers.getJSONObject(i);
                if ("catpaw".equals(provider.optString("id"))) return provider;
            }
            throw new AssertionError("CatPaw provider missing");
        }

        JSONObject flow() throws Exception {
            JSONObject init = post(BASE + "init", new JSONObject().put("accountId", "a"));
            check(init.getBoolean("ok") && init.getString("url").startsWith("https://auth.fixture.invalid/login?"), "official authorization returned");
            check(!init.has("sid"), "relogin poll uses its own flow id");
            return new JSONObject().put("flowId", init.getString("flowId"));
        }

        JSONObject poll(JSONObject flow) throws Exception { return post(BASE + "poll", flow); }

        String stateToken() throws Exception { return get("/api/config").getJSONObject("providerStateTokens").getString("catpaw"); }

        void mutate(String operation, String field, Object value) throws Exception {
            JSONObject body = new JSONObject().put("id", "a").put("expectedStateToken", stateToken());
            if (field != null) body.put(field, value);
            check(post("/api/auth/catpaw/" + operation, body).getBoolean("ok"), "management mutation " + operation);
        }

        @Override public void close() { listener.stop(); }
    }

    private static void successful(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            JSONObject selection = new JSONObject().put("accountId", "a");
            fixture.request("POST", BASE + "init", selection, null, 401);
            fixture.request("POST", BASE + "init", selection, "fixture-inference-key", 401);
            fixture.request("GET", BASE + "init", null, GatewayManagementCredential.get(), 405);
            check(authorizations == 0, "management boundary before official start");
            String legacy = fixture.post(BASE + "init", new JSONObject().put("accountId", "legacy")).getString("status");
            check("standard_login_required".equals(legacy) && authorizations == 0, "legacy name and accountId do not substitute for UID");
            JSONObject imported = fixture.post(BASE + "init", new JSONObject().put("accountId", "b"));
            check("standard_login_required".equals(imported.getString("status")) && authorizations == 0,
                    "unverified transferred UID requires standard login");
            check("unknown".equals(fixture.poll(new JSONObject().put("flowId", "missing")).getString("status")), "unknown flow cannot update");
            JSONObject before = fixture.provider();
            JSONObject flow = fixture.flow();
            token = "";
            check("pending".equals(fixture.poll(flow).getString("status")) && before.similar(fixture.provider()), "pending does not write");
            token = "fresh-a";
            JSONObject result = fixture.poll(flow);
            check("ready".equals(result.getString("status")) && "a".equals(result.getString("accountId")), "confirmed scoped completion");
            check(result.getJSONObject("balance").getJSONObject("allowance").getDouble("remaining") == 0 && token.equals(balanceToken), "new credential used for a verified zero balance");
            check(!result.toString().contains(token) && result.similar(fixture.poll(flow)), "terminal readback is idempotent and redacted");
            JSONObject after = fixture.provider();
            JSONObject expected = before.getJSONArray("accounts").getJSONObject(0).put("token", token).put("access", token);
            check(expected.similar(after.getJSONArray("accounts").getJSONObject(0)), "account metadata unchanged apart from access and token");
            check(before.getJSONArray("accounts").similar(after.getJSONArray("accounts")), "other records and account order unchanged");
            check(before.getJSONArray("models").similar(after.getJSONArray("models")) && before.getJSONObject("modelMeta").similar(after.getJSONObject("modelMeta")), "catalog preserved");
            String keys = after.getJSONArray("keys").toString();
            check(!keys.contains("old-a") && keys.contains(token) && keys.contains("old-b") && keys.contains("independent"), "updated account-owned mirror plus other keys");

            JSONObject init = fixture.get("/api/auth/catpaw/init");
            check(init.getBoolean("ok") && init.has("sid"), "standard login still returns official SID");
            token = "fresh-new";
            identity = identity("uid-new").getJSONObject("data").put("userName", "new login");
            identity = new JSONObject().put("code", 0).put("data", identity);
            JSONObject added = fixture.get("/api/auth/catpaw/poll?sid=" + init.getString("sid"));
            check("ready".equals(added.getString("status")) && fixture.provider().getJSONArray("accounts").length() == 4, "standard login still adds a new account");
        }
    }

    private static void rejected(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            byte[] before = Files.readAllBytes(file);
            token = "fresh-a";
            for (JSONObject response : Arrays.asList(identity("uid-b"), identity(""), identity("uid-a").put("code", 4011),
                    new JSONObject().put("data", new JSONObject().put("userId", new JSONObject().put("id", "uid-a"))))) {
                identity = response;
                check("failed".equals(fixture.poll(fixture.flow()).getString("status")), "reject wrong, missing, refused, or structured UID");
                check(Arrays.equals(before, Files.readAllBytes(file)), "unverified identity leaves exact bytes unchanged");
            }
            identity = identity("uid-a");
            token = "old-b";
            check("failed".equals(fixture.poll(fixture.flow()).getString("status")), "another account's token cannot be assigned to target");
            token = "fresh-a";
            JSONObject scheduled = fixture.flow();
            CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
            duringIdentity = () -> {
                reached.countDown();
                try { if (!release.await(4, TimeUnit.SECONDS)) throw new AssertionError("fixture poll did not release"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            };
            CompletableFuture<JSONObject> inFlight = CompletableFuture.supplyAsync(() -> {
                try { return fixture.poll(scheduled); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            try {
                check(reached.await(4, TimeUnit.SECONDS), "poll reached verification");
                check("cancelled".equals(fixture.post(BASE + "cancel", scheduled).getString("status")), "cancel accepted before commit");
            } finally { release.countDown(); duringIdentity = null; }
            check("cancelled".equals(inFlight.get(5, TimeUnit.SECONDS).getString("status")), "in-flight result honors cancellation");
            check(Arrays.equals(before, Files.readAllBytes(file)), "cancel leaves original bytes unchanged");

            quota = new JSONObject().put("code", 0).put("data", new JSONObject());
            JSONObject result = fixture.poll(fixture.flow());
            check("ready".equals(result.getString("status")) && "unknown".equals(result.getJSONObject("balance").getString("errorKind")), "verified sign-in and unknown balance are distinguishable");
        }
    }

    private static void races(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            JSONObject flow = fixture.flow();
            fixture.mutate("label", "label", "Edited");
            fixture.mutate("label", "label", "My label");
            check("failed".equals(fixture.poll(flow).getString("status")), "label edit and revert invalidates the flow");
            flow = fixture.flow();
            fixture.mutate("enabled", "enabled", false);
            fixture.mutate("enabled", "enabled", true);
            check("failed".equals(fixture.poll(flow).getString("status")), "disable and reenable invalidates the flow");
            flow = fixture.flow();
            fixture.mutate("remove", null, null);
            check("failed".equals(fixture.poll(flow).getString("status")), "deletion invalidates the flow");
            check(fixture.provider().getJSONArray("accounts").length() == 2, "deleted account never recreated");
        }
    }

    private static void committedRaces(Path file) throws Exception {
        identity = identity("uid-a");
        quota = quota(42);
        try (Fixture fixture = new Fixture(file)) {
            for (boolean remove : new boolean[] {false, true}) {
                token = remove ? "fresh-a-again" : "fresh-a";
                JSONObject flow = fixture.flow();
                CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
                duringBalance = () -> {
                    reached.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("fixture balance did not release");
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                };
                CompletableFuture<JSONObject> inFlight = CompletableFuture.supplyAsync(() -> {
                    try { return fixture.poll(flow); }
                    catch (Exception e) { throw new RuntimeException(e); }
                });
                try {
                    check(reached.await(4, TimeUnit.SECONDS), "poll reached balance refresh after commit");
                    check(token.equals(fixture.provider().getJSONArray("accounts").getJSONObject(0).getString("token")),
                            "credential is already on disk while balance refresh waits");
                    JSONObject committed = fixture.post(BASE + "cancel", flow);
                    check(committed.getBoolean("ok") && "committed".equals(committed.getString("status"))
                                    && "a".equals(committed.getString("accountId")) && !committed.has("balance"),
                            "close after commit reports saved credentials with no unconfirmed balance");
                    check(committed.similar(fixture.post(BASE + "status", flow)), "status confirms commit independently");
                    check("pending".equals(fixture.poll(flow).getString("status")), "concurrent poll waits for the same refresh");
                    if (remove) fixture.mutate("remove", null, null);
                } finally { release.countDown(); duringBalance = null; }
                JSONObject result = inFlight.get(6, TimeUnit.SECONDS);
                if (remove) {
                    check("account_changed".equals(result.getString("status")) && !result.has("balance"),
                            "late quota for the removed account is discarded");
                    check(fixture.provider().getJSONArray("accounts").length() == 2, "late quota cannot recreate the deleted account");
                } else {
                    check("ready".equals(result.getString("status")) && result.similar(fixture.post(BASE + "cancel", flow)),
                            "closing after completion returns the finished result");
                    fixture.mutate("enabled", "enabled", false);
                    fixture.mutate("enabled", "enabled", true);
                    check("account_changed".equals(fixture.post(BASE + "status", flow).getString("status")),
                            "disabling and re-enabling the account invalidates cached success");
                }
            }
        }
    }

    private static void cancelWhileOpening(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            JSONObject before = fixture.provider();
            JSONObject account = new JSONObject().put("accountId", "a");
            int previous = authorizations;
            JSONObject prepared = fixture.post(BASE + "prepare", account);
            check(prepared.getBoolean("ok") && !prepared.has("url") && authorizations == previous,
                    "reserve a cancellable flow without contacting the vendor");
            JSONObject flow = new JSONObject().put("flowId", prepared.getString("flowId"));
            check("cancelled".equals(fixture.post(BASE + "cancel", flow).optString("status")), "cancel before opening");
            check("cancelled".equals(fixture.post(BASE + "open", flow).optString("status")) && authorizations == previous,
                    "late open cannot start a cancelled reservation");

            JSONObject openingFlow = new JSONObject().put("flowId", fixture.post(BASE + "prepare", account).getString("flowId"));
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            duringOpen = () -> {
                entered.countDown();
                try { check(release.await(3, TimeUnit.SECONDS), "fixture released slow login configuration"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            };
            CompletableFuture<JSONObject> opening = CompletableFuture.supplyAsync(() -> {
                try { return fixture.post(BASE + "open", openingFlow); }
                catch (Exception e) { throw new java.util.concurrent.CompletionException(e); }
            });
            try {
                check(entered.await(2, TimeUnit.SECONDS), "slow vendor open started");
                check("pending".equals(fixture.post(BASE + "open", openingFlow).optString("status")), "duplicate open starts no second request");
                check("cancelled".equals(fixture.post(BASE + "cancel", openingFlow).optString("status")), "cancel while vendor is still responding");
            } finally {
                duringOpen = null;
                release.countDown();
            }
            JSONObject reply = opening.get(4, TimeUnit.SECONDS);
            check("cancelled".equals(reply.optString("status")) && !reply.has("url") && authorizations == previous + 1,
                    "late vendor result cannot reopen the cancelled flow");
            check("cancelled".equals(fixture.poll(openingFlow).optString("status")) && before.similar(fixture.provider()),
                    "cancelled flow cannot persist an account or change its balance");
        }
    }

    private static void verifyImportedAccount(Path file) throws Exception {
        for (String loginToken : new String[]{"old-b", "rotated-b"}) {
            try (Fixture fixture = new Fixture(file)) {
                token = loginToken;
                identity = new JSONObject().put("code", 400).put("data", new JSONObject().put("userId", "uid-b"));
                String base = "/api/auth/catpaw/";
                String sid = fixture.get(base + "init").getString("sid");
                fixture.get(base + "poll?sid=" + sid);
                check(!fixture.provider().getJSONArray("accounts").getJSONObject(1).optBoolean("transferLoginVerified"),
                        "failed identity lookup cannot verify imported B");
                if (!"old-b".equals(loginToken)) {
                    token = "verified-rotated-b";
                    savedIdentities = java.util.Collections.singletonMap("old-b", identity("uid-b"));
                }
                identity = new JSONObject().put("code", 0).put("data", new JSONObject().put("userId", "uid-b"));
                sid = fixture.get(base + "init").getString("sid");
                JSONObject verified = fixture.get(base + "poll?sid=" + sid);
                check("ready".equals(verified.optString("status")) && "b".equals(verified.optString("keyId")),
                        "official login verifies the original account ID");
                JSONObject account = fixture.provider().getJSONArray("accounts").getJSONObject(1);
                check(account.getBoolean("transferLoginVerified") && token.equals(account.getString("token"))
                        && token.equals(account.getString("access")), "verified flag and credentials saved together");
                JSONObject init = fixture.post(BASE + "init", new JSONObject().put("accountId", "b"));
                check(init.getBoolean("ok"), "verified import can start the targeted relogin");
                sid = fixture.get(base + "init").getString("sid");
                check("duplicate".equals(fixture.get(base + "poll?sid=" + sid).optString("status")),
                        "a repeat sign-in for an already verified credential stays a duplicate");
            } finally { savedIdentities = java.util.Collections.emptyMap(); }
        }
    }

    private static JSONObject standardFlow(Fixture fixture) throws Exception {
        JSONObject prepared = fixture.post(STANDARD + "prepare", new JSONObject());
        JSONObject flow = new JSONObject().put("flowId", prepared.getString("flowId"));
        check(fixture.post(STANDARD + "open", flow).getBoolean("ok"), "ordinary flow opened");
        return flow;
    }

    private static void standardCancellationAndCommit(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            token = "ordinary-rotated";
            identity = identity("uid-a");
            byte[] before = Files.readAllBytes(file);
            java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
            GatewayServer.setConfigWriteHookForTests(writes::incrementAndGet);
            for (boolean cancel : new boolean[]{true, false}) {
                JSONObject flow = standardFlow(fixture);
                CountDownLatch verifying = new CountDownLatch(1), release = new CountDownLatch(1);
                duringIdentity = () -> {
                    verifying.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("identity fixture did not release");
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                };
                CompletableFuture<JSONObject> polling = CompletableFuture.supplyAsync(() -> {
                    try { return fixture.post(STANDARD + "poll", flow); }
                    catch (Exception e) { throw new RuntimeException(e); }
                });
                try {
                    check(verifying.await(4, TimeUnit.SECONDS), "ordinary flow reached blocked identity lookup");
                    check("pending".equals(fixture.post(STANDARD + "poll", flow).optString("status")), "concurrent poll shares flow");
                    check("unknown".equals(fixture.post(BASE + "cancel", flow).optString("status")), "directed endpoint cannot cancel ordinary flow");
                    if (cancel) check("cancelled".equals(fixture.post(STANDARD + "cancel", flow).optString("status")), "ordinary cancellation accepted before save");
                } finally { release.countDown(); duringIdentity = null; }
                JSONObject result = polling.get(6, TimeUnit.SECONDS);
                check(result.similar(fixture.post(STANDARD + "cancel", flow)), "close reads the same terminal result");
                check(result.similar(fixture.post(STANDARD + "poll", flow)), "replayed ordinary poll reads the result");
                check(writes.get() == (cancel ? 0 : 1), "ordinary cancellation and terminal replay leave the exact durable write count");
                if (cancel) {
                    check("cancelled".equals(result.optString("status")) && Arrays.equals(before, Files.readAllBytes(file)),
                            "late identity does not write after accepted cancellation");
                } else {
                    check("ready".equals(result.optString("status")) && "a".equals(result.optString("keyId")),
                            "close after saving confirms original verified account ID");
                    JSONArray accounts = fixture.provider().getJSONArray("accounts");
                    check(accounts.length() == 3 && token.equals(accounts.getJSONObject(0).optString("access"))
                            && "My label".equals(accounts.getJSONObject(0).optString("label")), "single save preserves account metadata");
                }
            }
        } finally { GatewayServer.setConfigWriteHookForTests(null); }
    }

    private static void standardMigration(Path file) throws Exception {
        try (Fixture fixture = new Fixture(file)) {
            JSONArray before = fixture.provider().getJSONArray("accounts");
            token = "new-legacy-token";
            identity = new JSONObject().put("code", 0).put("data", new JSONObject().put("userId", "uid-b").put("userName", "uid-a"));
            JSONObject result = fixture.post(STANDARD + "poll", standardFlow(fixture));
            check("ready".equals(result.optString("status")) && !result.optBoolean("updated")
                    && !result.optString("migrationNotice").isEmpty(), "unverifiable ownership reports a separate account and migration path");
            JSONArray after = fixture.provider().getJSONArray("accounts");
            check(after.length() == 4 && before.getJSONObject(1).similar(after.getJSONObject(1))
                    && before.getJSONObject(2).similar(after.getJSONObject(2)), "unverified UID, accountId and display name do not select an existing record");
        }
        try (Fixture fixture = new Fixture(file)) {
            token = "new-legacy-token";
            identity = identity("verified-legacy-owner");
            savedIdentities = java.util.Collections.singletonMap("old-legacy", identity);
            JSONObject result = fixture.post(STANDARD + "poll", standardFlow(fixture));
            check("legacy".equals(result.optString("keyId")) && result.optBoolean("updated"), "old credential independently proves rotated account ownership");
            check(fixture.provider().getJSONArray("accounts").length() == 3, "verified migration preserves the original record");
        } finally { savedIdentities = java.util.Collections.emptyMap(); }
    }

    public static void main(String[] args) throws Exception {
        installFixture();
        Path directory = Files.createTempDirectory("catpaw-relogin-");
        try {
            Path file = directory.resolve("config.json");
            successful(file);
            rejected(file);
            races(file);
            committedRaces(file);
            verifyImportedAccount(file);
            cancelWhileOpening(file);
            standardCancellationAndCommit(file);
            standardMigration(file);
        } finally {
            try (Stream<Path> paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(path);
            }
        }
        System.out.println("CatPawReloginHttpTest PASS: " + checks + " checks");
    }
}
