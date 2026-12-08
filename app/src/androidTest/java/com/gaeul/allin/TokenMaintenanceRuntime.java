package com.gaeul.allin;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.SystemClock;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Real scheduler and gateway with private synthetic accounts and fixture transports. */
final class TokenMaintenanceRuntime {
    private static final String MINI = "minimax-code";
    private static final String COPILOT = "github-copilot";
    private static final String WORKBUDDY = "workbuddy";
    private static final String MINI_REFRESH = "fixture-mini-previous-refresh";
    private static final String COPILOT_REFRESH = "fixture-copilot-previous-refresh";
    private static final String WB_REFRESH = "fixture-wb-previous-refresh";
    private static final String MINI_NEXT = "fixture-mini-next-refresh";
    private static final String COPILOT_NEXT = "fixture-copilot-next-access";
    private static final String WB_NEXT_REFRESH = "fixture-wb-next-refresh";
    private static final String ACCOUNT = "scheduler-fixture-account";
    private final File directory, config;
    private final AtomicBoolean network = new AtomicBoolean();
    private final AtomicInteger miniBodies = new AtomicInteger();
    private final AtomicInteger copilotExchanges = new AtomicInteger();
    private final AtomicInteger workBuddyExchanges = new AtomicInteger();

    private TokenMaintenanceRuntime(File directory) {
        this.directory = directory;
        config = new File(directory, "config.json");
    }

    static String run(Context target) throws Exception {
        File directory = new File(target.getFilesDir(), "token-maintenance-" + UUID.randomUUID());
        check(directory.mkdir(), "Cannot create scheduler fixture directory");
        try {
            File recover = new File(directory, "recovery");
            File ambiguous = new File(directory, "ambiguous");
            File workbuddy = new File(directory, "workbuddy");
            check(recover.mkdir() && ambiguous.mkdir() && workbuddy.mkdir(), "Cannot create scheduler scenario directories");
            new TokenMaintenanceRuntime(recover).pauseAndRecover(target);
            new TokenMaintenanceRuntime(ambiguous).restartAfterAmbiguity(target);
            new TokenMaintenanceRuntime(workbuddy).workBuddyAheadAndRecover(target);
            return "ANDROID_TOKEN_MAINTENANCE_PASS startup=deferred recovery=committed restart=ambiguous_no_repeat workbuddy=committed";
        } finally {
            delete(directory);
        }
    }

    private static String syntheticJwt(long iatSec, long expSec) {
        String h = android.util.Base64.encodeToString(
                "{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        String p = android.util.Base64.encodeToString(
                new JSONObject().put("iat", iatSec).put("exp", expSec).toString().getBytes(StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        return h + "." + p + ".sig";
    }

    private void workBuddyAheadAndRecover(Context target) throws Exception {
        long now = System.currentTimeMillis();
        long nowSec = now / 1000L;
        // The background renewal window is ten days before expiry, with account jitter.
        long agedAccessExpiry = nowSec + 9 * 86400L;
        String agedAccess = syntheticJwt(nowSec - 20 * 86400L, agedAccessExpiry);
        final String freshAccess = syntheticJwt(nowSec, nowSec + 28 * 86400L);
        JSONObject account = new JSONObject()
                .put("id", ACCOUNT)
                .put("type", "oauth")
                .put("uid", "fixture-wb-uid")
                .put("domain", "copilot.tencent.com")
                .put("access", agedAccess)
                .put("token", agedAccess)
                .put("refresh", WB_REFRESH)
                .put("expires", agedAccessExpiry * 1000L)
                .put("refreshExpiresAt", now + 29 * 86400_000L);
        JSONArray providers = new JSONArray().put(new JSONObject()
                .put("id", WORKBUDDY)
                .put("accounts", new JSONArray().put(account)));
        AtomicConfigFile.write(config, new JSONObject().put("providers", providers)
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-inference-key"))
                .put("checkin", new JSONObject().put("autoEnabled", false)).toString());

        Context isolated = new ContextWrapper(target) {
            @Override public File getFilesDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
        };
        GatewayServer gateway = new GatewayServer(isolated, GatewayServer.planListen("127.0.0.1", true, 0, 0));
        gateway.setTokenRefreshForTests((snap, force) -> WorkBuddyAuth.refreshCandidate(WORKBUDDY, snap, (p, acc) -> {
            check(network.get() && WB_REFRESH.equals(acc.optString("refresh")), "Unexpected WorkBuddy exchange");
            workBuddyExchanges.incrementAndGet();
            // 不返回 refreshExpiresIn，验证旧 refreshExpiresAt 被正确清理
            return new JSONObject()
                    .put("accessToken", freshAccess)
                    .put("refreshToken", WB_NEXT_REFRESH)
                    .put("expiresIn", 28 * 86400);
        }));
        try {
            gateway.start(5_000, true);
            check(gateway.getListeningPort() > 0, "WorkBuddy fixture gateway did not bind");
            gateway.startTokenMaintenance(network::get);
            JSONObject paused = awaitSchedule(gateway, WORKBUDDY, "deferred");
            check("unobserved".equals(outcome(paused, "renewal")), "Paused WorkBuddy scheduler recorded renewal");
            check(workBuddyExchanges.get() == 0, "Paused WorkBuddy startup exchanged credentials");
            network.set(true);
            gateway.signalTokenMaintenance();
            check("committed".equals(outcome(awaitSchedule(gateway, WORKBUDDY, "completed"), "renewalCommit")),
                    "WorkBuddy scheduler completion lacked durable commit");
            check(workBuddyExchanges.get() == 1, "WorkBuddy recovery exchanged unexpected count: " + workBuddyExchanges.get());
            JSONObject saved = savedAccount(0);
            check(freshAccess.equals(saved.optString("access")) && WB_NEXT_REFRESH.equals(saved.optString("refresh")),
                    "WorkBuddy rotated credentials missing on disk");
            check(!saved.has("refreshExpiresAt"), "Stale WorkBuddy refreshExpiresAt was not cleared");
        } finally {
            gateway.stop();
        }
    }

    private void pauseAndRecover(Context target) throws Exception {
        seed(true);
        GatewayServer gateway = open(target, false);
        try {
            JSONObject paused = awaitSchedule(gateway, MINI, "deferred");
            check("unobserved".equals(outcome(paused, "renewal")), "Paused scheduler recorded a renewal");
            check(miniBodies.get() == 0 && copilotExchanges.get() == 0, "Paused startup exchanged credentials");
            network.set(true);
            gateway.signalTokenMaintenance();
            check("committed".equals(outcome(awaitSchedule(gateway, MINI, "completed"), "renewalCommit")),
                    "MiniMax scheduler completion lacked a durable commit");
            check("committed".equals(outcome(awaitSchedule(gateway, COPILOT, "completed"), "renewalCommit")),
                    "Copilot scheduler completion lacked a durable commit");
            check(miniBodies.get() == 1 && copilotExchanges.get() == 1, "Recovery did not exchange each due credential once");
            check(MINI_NEXT.equals(savedAccount(0).optString("refresh")), "MiniMax rotation missing on disk");
            JSONObject copilot = savedAccount(1);
            check(COPILOT_NEXT.equals(copilot.optString("access")) && COPILOT_REFRESH.equals(copilot.optString("refresh")),
                    "Copilot mint or reusable refresh token missing on disk");
            check("spent".equals(new MiniMaxRefreshJournal(directory).protectionTag(MINI_REFRESH)),
                    "MiniMax previous credential was not durably marked spent");
        } finally {
            gateway.stop();
        }
    }

    private void restartAfterAmbiguity(Context target) throws Exception {
        seed(false);
        network.set(true);
        GatewayServer gateway = open(target, true);
        try {
            JSONObject failed = awaitSchedule(gateway, MINI, "failed");
            check("outcome_unknown".equals(outcome(failed, "renewal"))
                    && "unobserved".equals(outcome(failed, "renewalCommit")), "Ambiguous response appeared committed");
            check(miniBodies.get() == 1 && MINI_REFRESH.equals(savedAccount(0).optString("refresh")),
                    "Ambiguous refresh did not preserve the previous disk state");
        } finally {
            gateway.stop();
        }
        check("unknown".equals(new MiniMaxRefreshJournal(directory).protectionTag(MINI_REFRESH)),
                "Ambiguous refresh fence was not durable");
        GatewayServer reopened = open(target, true);
        try {
            JSONObject skipped = awaitSchedule(reopened, MINI, "skipped");
            check(miniBodies.get() == 1 && "unobserved".equals(outcome(skipped, "renewalCommit"))
                    && "unobserved".equals(outcome(skipped, "renewal")), "Restart repeated or credited a fenced exchange");
        } finally {
            reopened.stop();
        }
    }

    private void seed(boolean includeCopilot) throws IOException {
        long expires = System.currentTimeMillis() - 1_000L;
        JSONArray providers = new JSONArray().put(provider(MINI, MINI_REFRESH, expires));
        if (includeCopilot) providers.put(provider(COPILOT, COPILOT_REFRESH, expires + 1));
        AtomicConfigFile.write(config, new JSONObject().put("providers", providers)
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-inference-key"))
                .put("checkin", new JSONObject().put("autoEnabled", false)).toString());
    }

    private static JSONObject provider(String provider, String refresh, long expires) {
        JSONObject account = new JSONObject().put("id", ACCOUNT).put("type", "oauth")
                .put("access", "fixture-old-access").put("token", "fixture-old-access").put("refresh", refresh)
                .put("expires", expires);
        return new JSONObject().put("id", provider).put("accounts", new JSONArray().put(account));
    }

    private GatewayServer open(Context target, boolean ambiguous) throws IOException {
        Context isolated = new ContextWrapper(target) {
            @Override public File getFilesDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
        };
        GatewayServer gateway = new GatewayServer(isolated, GatewayServer.planListen("127.0.0.1", true, 0, 0));
        gateway.setMiniMaxRefreshForTests(token -> MiniMaxAuth.refreshChecked(token, address -> miniConnection(address, ambiguous)));
        gateway.setTokenRefreshForTests((account, force) -> CopilotAuth.refreshCandidate(account, token -> {
            check(network.get() && COPILOT_REFRESH.equals(token), "Unexpected Copilot exchange");
            copilotExchanges.incrementAndGet();
            CopilotAuth.Tok next = new CopilotAuth.Tok();
            next.token = COPILOT_NEXT;
            next.expires = System.currentTimeMillis() + 3_600_000L;
            return new CopilotAuth.ExchangeResult(next, HttpURLConnection.HTTP_OK);
        }));
        try {
            gateway.start(5_000, true);
            check(gateway.getListeningPort() > 0, "Scheduler fixture gateway did not bind");
            gateway.startTokenMaintenance(network::get);
            return gateway;
        } catch (IOException | RuntimeException | Error failure) {
            gateway.stop();
            throw failure;
        }
    }

    private HttpURLConnection miniConnection(String address, boolean ambiguous) throws IOException {
        return new HttpURLConnection(new URL(address)) {
            @Override public OutputStream getOutputStream() {
                return new ByteArrayOutputStream() {
                    @Override public void close() throws IOException {
                        check(network.get() && toString("UTF-8").contains("&refresh_token=" + MINI_REFRESH + "&"),
                                "Unexpected MiniMax refresh body");
                        miniBodies.incrementAndGet();
                    }
                };
            }
            @Override public int getResponseCode() throws IOException {
                if (ambiguous) throw new IOException("Fixture lost the response after sending");
                return HTTP_OK;
            }
            @Override public InputStream getInputStream() {
                JSONObject body = new JSONObject().put("access_token", "fixture-mini-next-access")
                        .put("refresh_token", MINI_NEXT).put("expires_in", 3_600);
                return new ByteArrayInputStream(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            @Override public void connect() { throw new AssertionError("Fixture attempted real network"); }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
        };
    }

    private static JSONObject awaitSchedule(GatewayServer gateway, String provider, String expected) throws Exception {
        long until = SystemClock.elapsedRealtime() + 25_000L;
        do {
            JSONArray rows = diagnostics(gateway).getJSONArray("providers");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                if (provider.equals(row.optString("provider")) && expected.equals(outcome(row, "schedule"))) return row;
            }
            SystemClock.sleep(250L);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("Missing scheduler outcome " + provider + " " + expected);
    }

    private static JSONObject diagnostics(GatewayServer gateway) throws Exception {
        URL url = new URL("http://127.0.0.1:" + gateway.getListeningPort() + "/api/providers/diagnostics");
        HttpURLConnection client = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            client.setConnectTimeout(3_000);
            client.setReadTimeout(3_000);
            String management = GatewayManagementCredential.get();
            check(!management.isEmpty(), "Fixture management credential unavailable");
            client.setRequestProperty("X-All-In-Management", management);
            check(client.getResponseCode() == HttpURLConnection.HTTP_OK, "Diagnostics request failed");
            check("no-store".equals(client.getHeaderField("Cache-Control")), "Diagnostics response is cacheable");
            try (InputStream body = client.getInputStream()) {
                String text = read(body);
                check(!text.contains("fixture-") && !text.contains(ACCOUNT) && !text.contains(management),
                        "Diagnostics response contains account or credential data");
                return new JSONObject(text);
            }
        } finally {
            client.disconnect();
        }
    }

    private JSONObject savedAccount(int index) throws IOException {
        try (InputStream body = new FileInputStream(config)) {
            return new JSONObject(read(body)).getJSONArray("providers").getJSONObject(index)
                    .getJSONArray("accounts").getJSONObject(0);
        }
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        return output.toString("UTF-8");
    }

    private static String outcome(JSONObject row, String area) { return row.getJSONObject(area).optString("outcome"); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        file.delete();
    }
}
