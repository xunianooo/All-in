package com.gaeul.allin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

public final class CodexPersistenceOfflineTest {
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static final class Fixture {
        GatewayServer gateway;
        JSONObject original;
        File file;
        Fixture() throws Exception {
            original = new JSONObject().put("id", "local-id").put("accountId", "account-id")
                    .put("access", "old-access").put("token", "old-access").put("refresh", "old-refresh")
                    .put("idToken", "old-id").put("expires", 100L).put("lastRefresh", 10L);
            JSONObject provider = new JSONObject().put("id", "codex").put("enabled", true)
                    .put("accounts", new JSONArray().put(original));
            JSONObject config = new JSONObject().put("providers", new JSONArray().put(provider));
            gateway = RoutingSetupOfflineTest.server(config);
            file = new File(Files.createTempDirectory("codex-persistence").toFile(), "config.json");
            Files.write(file.toPath(), config.toString().getBytes(StandardCharsets.UTF_8));
            field("configFile").set(gateway, file);
        }
        Field field(String name) throws Exception { Field f=GatewayServer.class.getDeclaredField(name); f.setAccessible(true); return f; }
        JSONObject config() throws Exception { return (JSONObject) field("configJson").get(gateway); }
        JSONObject provider() throws Exception { return config().getJSONArray("providers").getJSONObject(0); }
        JSONObject account() throws Exception { return provider().getJSONArray("accounts").getJSONObject(0); }
        CodexAuth.SignInInfo bind() throws Exception {
            CodexAuth.SignInInfo i=oldInfo();
            Method m=GatewayServer.class.getDeclaredMethod("bindCodexPersistence",JSONObject.class,CodexAuth.SignInInfo.class);
            m.setAccessible(true);
            try { m.invoke(gateway, original, i); } catch (InvocationTargetException e) { throw (Exception)e.getCause(); }
            return i;
        }
        void failCommit(CodexAuth.SignInInfo bound) throws Exception {
            try { bound.refreshCommit.commit(oldInfo(),candidate()); throw new AssertionError("commit accepted stale or unavailable account"); }
            catch (IOException expected) { check(bound.accessToken.equals("old-access"), "failed commit changed info"); }
        }
    }
    static CodexAuth.SignInInfo oldInfo() {
        CodexAuth.SignInInfo i=new CodexAuth.SignInInfo(); i.accessToken="old-access"; i.refreshToken="old-refresh"; i.idToken="old-id"; i.expiresAt=100; i.lastRefresh=10; return i;
    }
    static CodexAuth.SignInInfo candidate() {
        CodexAuth.SignInInfo i=new CodexAuth.SignInInfo(); i.accessToken="new-access"; i.refreshToken="new-refresh"; i.idToken="new-id"; i.expiresAt=200; i.lastRefresh=20; return i;
    }
    static void checkNew(JSONObject a) {
        check(a.optString("access").equals("new-access"),"access"); check(a.optString("token").equals("new-access"),"token");
        check(a.optString("refresh").equals("new-refresh"),"refresh"); check(a.optString("idToken").equals("new-id"),"idToken");
        check(a.optLong("expires")==200 && a.optLong("lastRefresh")==20,"timestamps");
    }
    static void apiKeyLabelDoesNotDisclose() throws Exception {
        String key = "sk-fixture-codex-label-only-0000";
        CodexAuth.SignInInfo info = CodexAuth.parseCredentials(key);
        check("apikey".equals(info.authMode) && key.equals(info.accessToken), "API key credential unchanged");
        check("Codex API Key".equals(info.email), "API key account uses a fixed non-secret label");
        check(!info.email.contains(key.substring(0, 10)), "API key prefix must not enter public identity");
    }
    static JSONObject diagnostics(Fixture f) throws Exception {
        return f.gateway.providerDiagnostics().snapshot(f.config().getJSONArray("providers"))
                .getJSONArray("providers").getJSONObject(0);
    }
    static void recoveryDiagnostics() throws Exception {
        Fixture direct = new Fixture();
        CodexAuth.SignInInfo bound = direct.bind();
        direct.gateway.providerDiagnostics().recordRenewal("codex", ProviderDiagnostics.Renewal.COMMITTED, FailureLayers.Kind.NONE);
        direct.field("configRecoveryRequired").setBoolean(direct.gateway, true);
        bound.refreshCommit.commit(oldInfo(), candidate());
        checkNew(direct.account());
        check(new JSONObject(new String(Files.readAllBytes(direct.file.toPath()), StandardCharsets.UTF_8))
                .getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                .optString("refresh").equals("old-refresh"), "recovery must not write credentials");
        JSONObject state = diagnostics(direct);
        check("memory_only".equals(state.getJSONObject("renewal").optString("outcome")), "direct recovery diagnostic");
        check("local_rejection".equals(state.getJSONObject("renewal").optString("failureKind")), "direct recovery failure kind");
        check("committed".equals(state.getJSONObject("renewalCommit").optString("outcome")), "previous durable observation retained");
        direct.gateway.providerDiagnostics().recordRenewal("codex", ProviderDiagnostics.Renewal.FAILED, FailureLayers.Kind.AUTH);
        check("failed".equals(diagnostics(direct).getJSONObject("renewal").optString("outcome")), "later renewal replaces observation");
        check("unobserved".equals(diagnostics(new Fixture()).getJSONObject("renewal").optString("outcome")), "observations are instance scoped");

        Fixture pending = new Fixture();
        CodexAuth.SignInInfo first = pending.bind();
        pending.field("configFile").set(pending.gateway, new File(pending.file.getParentFile(), "missing/config.json"));
        pending.failCommit(first);
        pending.field("configFile").set(pending.gateway, pending.file);
        pending.field("configRecoveryRequired").setBoolean(pending.gateway, true);
        CodexAuth.SignInInfo recovered = pending.bind();
        checkNew(pending.account());
        check("new-refresh".equals(recovered.refreshToken), "pending credentials adopted");
        check("memory_only".equals(diagnostics(pending).getJSONObject("renewal").optString("outcome")), "pending recovery diagnostic");
        check("unobserved".equals(diagnostics(pending).getJSONObject("renewalCommit").optString("outcome")), "memory adoption is not durable commit");
        check(new JSONObject(new String(Files.readAllBytes(pending.file.toPath()), StandardCharsets.UTF_8))
                .getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                .optString("refresh").equals("old-refresh"), "pending recovery must not write credentials");
    }
    static void ambiguousRefreshStaysFencedAfterRestart() throws Exception {
        Fixture fixture = new Fixture();
        java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer upstream = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            try {
                posts.incrementAndGet();
                try (java.io.InputStream body = exchange.getRequestBody()) {
                    while (body.read() != -1) { /* consume the synthetic POST */ }
                }
                byte[] malformed = "{\"access_token\":\"fixture\"} trailing".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, malformed.length);
                exchange.getResponseBody().write(malformed);
            } finally { exchange.close(); }
        });
        upstream.start();
        CodexAuth.CatalogConnectionFactory saved = CodexAuth.refreshConnectionFactoryForTests;
        try {
            CodexAuth.refreshConnectionFactoryForTests = unused -> (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:" + upstream.getAddress().getPort()).openConnection();
            try {
                CodexAuth.refreshToken(fixture.bind(), "forced");
                throw new AssertionError("ambiguous refresh accepted");
            } catch (CodexAuth.RefreshFailure expected) {
                check("parse_response".equals(expected.stage), "unexpected response classification");
            }
            check(posts.get() == 1, "first refresh must reach the upstream once");
            for (int i = 0; i < 2; i++) {
                try {
                    CodexAuth.refreshToken(fixture.bind(), "forced");
                    throw new AssertionError("fenced refresh accepted");
                } catch (CodexAuth.RefreshFailure expected) {
                    check("refresh_fenced".equals(expected.stage), "fenced failure was not classified");
                }
                if (i == 0) {
                    fixture.gateway = RoutingSetupOfflineTest.server(new JSONObject(
                            new String(Files.readAllBytes(fixture.file.toPath()), StandardCharsets.UTF_8)));
                    fixture.field("configFile").set(fixture.gateway, fixture.file);
                }
            }
            check(posts.get() == 1, "old refresh replayed after ambiguous response");
            check(new File(fixture.file.getParentFile(), "refresh-uncertain.codex.fence").isFile(),
                    "Codex fence must survive a gateway restart");
        } finally {
            CodexAuth.refreshConnectionFactoryForTests = saved;
            upstream.stop(0);
        }
    }

    public static void main(String[] args) throws Exception {
        apiKeyLabelDoesNotDisclose();
        ambiguousRefreshStaysFencedAfterRestart();
        recoveryDiagnostics();
        Fixture good=new Fixture(); CodexAuth.SignInInfo one=good.bind();
        one.refreshCommit.commit(oldInfo(),candidate());
        checkNew(good.account());
        checkNew(new JSONObject(new String(Files.readAllBytes(good.file.toPath()),StandardCharsets.UTF_8)).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0));
        check(good.original.optString("access").equals("old-access"),"old object mutated");
        Fixture stale=new Fixture(); CodexAuth.SignInInfo b=stale.bind(); stale.account().put("refresh","different"); stale.failCommit(b);
        Fixture disabled=new Fixture(); b=disabled.bind(); disabled.account().put("enabled",false); disabled.failCommit(b);
        Fixture deleted=new Fixture(); b=deleted.bind(); deleted.provider().put("accounts",new JSONArray()); deleted.failCommit(b);
        Fixture providerDisabled=new Fixture(); b=providerDisabled.bind(); providerDisabled.provider().put("enabled",false); providerDisabled.failCommit(b);
        Fixture replaced=new Fixture(); b=replaced.bind(); replaced.provider().getJSONArray("accounts").put(0,new JSONObject(replaced.original.toString()).put("id","other")); replaced.failCommit(b);
        Fixture retired=new Fixture(); b=retired.bind(); retired.field("backupRetired").setBoolean(retired.gateway,true); retired.failCommit(b);
        Fixture failed=new Fixture(); b=failed.bind(); JSONObject before=failed.config(); failed.field("configFile").set(failed.gateway,new File(failed.file.getParentFile(),"missing/config.json")); failed.failCommit(b);
        check(failed.config()==before && failed.account().optString("access").equals("old-access"),"failed write changed memory");
        Fixture concurrent=new Fixture(); CodexAuth.SignInInfo left=concurrent.bind(), right=concurrent.bind();
        CountDownLatch start=new CountDownLatch(1); ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<?> x=pool.submit(()->{ start.await(); left.refreshCommit.commit(oldInfo(),candidate()); return null; });
            Future<?> y=pool.submit(()->{ start.await(); right.refreshCommit.commit(oldInfo(),candidate()); return null; });
            start.countDown(); x.get(); y.get(); checkNew(concurrent.account());
        } finally { pool.shutdownNow(); }
        System.out.println("CodexPersistenceOfflineTest passed");
    }
}
