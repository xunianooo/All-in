package com.gaeul.allin;

import android.content.Context;
import android.content.ContextWrapper;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Exercises Android config and journal persistence with loopback management requests. */
final class MiniMaxSyncRecoveryRuntime implements GatewayServer.MiniMaxAuxTransport {
    private static final String PROVIDER = "minimax-code";
    private static final String ACCOUNT = "fixture-account";
    private static final String UID = "fixture-uid";
    private static final String OLD_ACCESS = "fixture-access-old";
    private static final String OLD_REFRESH = "fixture-refresh-old";
    private static final String NEW_ACCESS = "fixture-access-new";
    private static final String NEW_REFRESH = "fixture-refresh-new";
    private static final String MODEL = "fixture-synced-model";
    private static final String SYNC = "/api/auth/minimax-code/sync-models";
    private static final String CHECKIN = "/api/minimax/checkin";
    private static final long TIMEOUT_SECONDS = 5;

    private final AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    private final long initialExpiry = clock.get() + 660_000L;
    private final CountDownLatch checkinEntered = new CountDownLatch(1);
    private final CountDownLatch releaseCheckin = new CountDownLatch(1);
    private final AtomicInteger submissions = new AtomicInteger();
    private final AtomicInteger catalogs = new AtomicInteger();
    private final AtomicInteger checkins = new AtomicInteger();
    private final File directory;
    private final File config;
    private FutureTask<JSONObject> pendingCheckin;

    private MiniMaxSyncRecoveryRuntime(File directory) {
        this.directory = directory;
        config = new File(directory, "config.json");
    }

    static String run(Context target) throws Exception {
        File directory = new File(target.getFilesDir(), "minimax-sync-" + UUID.randomUUID());
        if (!directory.mkdir()) throw new IOException("Cannot create MiniMax fixture directory");
        try {
            new MiniMaxSyncRecoveryRuntime(directory).exercise(target);
            return "ANDROID_MINIMAX_SYNC_RECOVERY_PASS";
        } finally {
            delete(directory);
        }
    }

    private void exercise(Context target) throws Exception {
        JSONObject account = new JSONObject().put("id", ACCOUNT).put("uid", "").put("label", "Fixture account")
                .put("access", OLD_ACCESS).put("token", OLD_ACCESS).put("refresh", OLD_REFRESH)
                .put("expires", initialExpiry);
        JSONObject provider = new JSONObject().put("id", PROVIDER).put("protocol", "minimax").put("enabled", true)
                .put("models", new JSONArray().put("fixture-old-model")).put("accounts", new JSONArray().put(account));
        JSONObject settings = new JSONObject().put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-inference-key"))
                .put("providers", new JSONArray().put(provider))
                .put("checkin", new JSONObject().put("autoEnabled", false));
        AtomicConfigFile.write(config, settings.toString());
        Context context = new ContextWrapper(target) {
            @Override public File getFilesDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
        };

        GatewayServer gateway = open(context);
        pendingCheckin = new FutureTask<>(() -> post(gateway, CHECKIN));
        Thread checkinClient = new Thread(pendingCheckin, "minimax-fixture-checkin");
        checkinClient.start();
        try {
            if (!checkinEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                String message = "Check-in did not acquire the old credential";
                if (!pendingCheckin.isDone()) throw new AssertionError(message + " (request still pending)");
                JSONObject reply;
                try {
                    reply = pendingCheckin.get();
                } catch (ExecutionException failure) {
                    Throwable cause = failure.getCause();
                    throw new AssertionError(message + ": " + cause, cause);
                }
                throw new AssertionError(message + ": " + reply);
            }
            clock.addAndGet(120_000L); // Move the same credential into the ten-minute refresh window.
            checkCatalog(post(gateway, SYNC));
            checkRotation();
            check(submissions.get() == 1 && catalogs.get() == 1, "Expected one refresh body and one catalog request");
            checkDone(post(gateway, CHECKIN), true);
            check(checkins.get() == 1, "Same-day repeat must reuse the first result");
        } finally {
            releaseCheckin.countDown();
            gateway.stop();
            checkinClient.join(12_000L);
        }

        // Successful completion records a spent token through the real Android directory fsync.
        MiniMaxRefreshJournal journal = new MiniMaxRefreshJournal(directory);
        journal.syncDirectory();
        check("spent".equals(journal.protectionTag(OLD_REFRESH)), "Original refresh token was not durably marked spent");
        GatewayServer reopened = open(context);
        try {
            checkDone(post(reopened, CHECKIN), true);
            check(checkins.get() == 1, "Restart must preserve the same-day fence");
            checkCatalog(post(reopened, SYNC));
            checkRotation();
            check(submissions.get() == 1 && catalogs.get() == 2, "Restart must reuse rotated access without resubmitting refresh");
        } finally {
            reopened.stop();
        }
    }

    private GatewayServer open(Context context) throws Exception {
        GatewayServer gateway = new GatewayServer(context, GatewayServer.planListen("127.0.0.1", true, 0, 0));
        Field lifecycle = GatewayServer.class.getDeclaredField("minimaxLifecycle");
        lifecycle.setAccessible(true);
        lifecycle.set(gateway, new MiniMaxLifecycle(clock::get));
        // Startup can register these credentials before the fixture replaces the lifecycle.
        Field states = GatewayServer.class.getDeclaredField("minimaxStates");
        states.setAccessible(true);
        ((Map<?, ?>) states.get(gateway)).clear();
        gateway.setMiniMaxRefreshForTests(token -> MiniMaxAuth.refreshChecked(token, this::refreshConnection));
        gateway.setMiniMaxAuxForTests(this);
        gateway.start(5_000, true);
        return gateway;
    }

    @Override public JSONObject checkin(String token, String uid) throws Exception {
        checkins.incrementAndGet();
        check(OLD_ACCESS.equals(token) && uid.isEmpty(), "Check-in must begin with old access and no saved UID");
        checkinEntered.countDown();
        check(releaseCheckin.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Refresh did not reach the response boundary");
        return new JSONObject().put("ok", true).put("verified", true).put("outcome", "done")
                .put("credit", 17).put("uid", UID);
    }

    @Override public List<String> models(String token) {
        check(NEW_ACCESS.equals(token), "Catalog request did not use rotated access");
        catalogs.incrementAndGet();
        return Collections.singletonList(MODEL);
    }

    private HttpURLConnection refreshConnection(String address) throws Exception {
        check((MiniMaxAuth.ACCOUNT + "/oauth2/token").equals(address), "Unexpected MiniMax refresh URL");
        return new HttpURLConnection(new URL(address)) {
            private final ByteArrayOutputStream sent = new ByteArrayOutputStream() {
                @Override public void close() throws IOException {
                    check(submissions.incrementAndGet() == 1, "Refresh body was submitted more than once");
                    check(toString("UTF-8").contains("&refresh_token=" + OLD_REFRESH + "&"), "Refresh did not submit the old token");
                }
            };

            @Override public OutputStream getOutputStream() {
                check("POST".equals(getRequestMethod()), "Refresh request must be POST");
                return sent;
            }

            @Override public int getResponseCode() throws IOException {
                releaseCheckin.countDown();
                try {
                    checkDone(pendingCheckin.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), false);
                    JSONObject saved = savedAccount();
                    check(UID.equals(saved.getString("uid")) && OLD_REFRESH.equals(saved.getString("refresh")),
                            "Check-in must persist the discovered UID before the refresh response");
                    checkCheckin(saved);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for fixture check-in", interrupted);
                } catch (Exception failure) {
                    throw new IOException("Fixture check-in did not persist before rotation", failure);
                }
                return HTTP_OK;
            }

            @Override public InputStream getInputStream() {
                JSONObject response = new JSONObject().put("access_token", NEW_ACCESS)
                        .put("refresh_token", NEW_REFRESH).put("expires_in", 3600);
                return new ByteArrayInputStream(response.toString().getBytes(StandardCharsets.UTF_8));
            }

            @Override public void connect() { throw new AssertionError("Fixture attempted real network"); }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
        };
    }

    private static JSONObject post(GatewayServer gateway, String path) throws Exception {
        URL url = new URL("http://127.0.0.1:" + gateway.getListeningPort() + path);
        HttpURLConnection client = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            client.setConnectTimeout(3_000);
            client.setReadTimeout(10_000);
            client.setRequestMethod("POST");
            String managementCredential = GatewayManagementCredential.get();
            check(!managementCredential.isEmpty(), "Fixture management credential unavailable: " + GatewayManagementCredential.error());
            client.setRequestProperty("X-All-In-Management", managementCredential);
            byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
            client.setDoOutput(true);
            client.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            client.setFixedLengthStreamingMode(payload.length);
            try (OutputStream body = client.getOutputStream()) {
                body.write(payload);
            }
            int status = client.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                try (InputStream error = client.getErrorStream()) {
                    String detail = error == null ? "" : ": " + read(error);
                    throw new AssertionError(path + " returned HTTP " + status + detail);
                }
            }
            try (InputStream body = client.getInputStream()) {
                return new JSONObject(read(body));
            }
        } finally {
            client.disconnect();
        }
    }

    private void checkCatalog(JSONObject reply) throws IOException {
        check(reply.getBoolean("ok") && reply.getInt("count") == 1, "MiniMax model directory sync failed");
        JSONArray models = reply.getJSONArray("models");
        check(models.length() == 1 && MODEL.equals(models.getString(0))
                && savedProvider().getJSONArray("models").similar(models), "Synced model directory was not persisted");
    }

    private void checkRotation() throws IOException {
        JSONObject saved = savedAccount();
        check(NEW_ACCESS.equals(saved.getString("access")) && NEW_ACCESS.equals(saved.getString("token"))
                && NEW_REFRESH.equals(saved.getString("refresh")) && saved.getLong("expires") > initialExpiry,
                "Rotated access, refresh and expiry were not persisted");
        check(UID.equals(saved.getString("uid")) && "Fixture account".equals(saved.getString("label")),
                "Rotation lost the discovered UID or account label");
        checkCheckin(saved);
    }

    private static void checkDone(JSONObject reply, boolean reused) {
        check(reply.optBoolean("ok") && "done".equals(reply.optString("outcome")) && reply.optBoolean("verified")
                && reply.optInt("credit") == 17 && reply.optBoolean("reused") == reused,
                "Expected verified check-in result, reused=" + reused);
    }

    private static void checkCheckin(JSONObject saved) {
        check("done".equals(saved.getString("checkinOutcome")) && saved.getInt("checkinCredit") == 17
                && !saved.getString("checkinDate").isEmpty(), "Check-in metadata was not persisted");
    }

    private JSONObject savedAccount() throws IOException {
        JSONArray accounts = savedProvider().getJSONArray("accounts");
        check(accounts.length() == 1, "Expected one MiniMax account");
        JSONObject saved = accounts.getJSONObject(0);
        check(ACCOUNT.equals(saved.getString("id")), "MiniMax account identity changed");
        return saved;
    }

    private JSONObject savedProvider() throws IOException {
        try (InputStream input = new FileInputStream(config)) {
            JSONArray providers = new JSONObject(read(input)).getJSONArray("providers");
            for (int i = 0; i < providers.length(); i++) {
                JSONObject provider = providers.getJSONObject(i);
                if (PROVIDER.equals(provider.getString("id"))) return provider;
            }
        }
        throw new AssertionError("MiniMax provider missing from saved config");
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = input.read(buffer)) != -1;) bytes.write(buffer, 0, n);
        return bytes.toString("UTF-8");
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) delete(child);
        file.delete();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
