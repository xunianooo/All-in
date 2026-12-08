package com.gaeul.allin;

import android.app.Instrumentation;
import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.content.Context;
import android.content.Intent;
import android.webkit.WebView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

final class LoginLifecycleRuntime {
    static String run(Instrumentation test) throws Exception {
        cancelLogin(test, false);
        if (android.os.Build.VERSION.SDK_INT >= 26) cancelLogin(test, true);
        LoginActivity.skipCatPawWebCleanupForTests = true;
        try {
            catPawRecreation(test, true);
            catPawRecreation(test, false);
        } finally { LoginActivity.skipCatPawWebCleanupForTests = false; }
        return "ANDROID_LOGIN_LIFECYCLE_PASS worker cleanup and renderer exit on API 26+; directed and ordinary CatPaw init/poll recreation, explicit exit, late cancel and close after save";
    }

    private static void cancelLogin(Instrumentation test, boolean rendererExit) throws Exception {
        Context app = test.getTargetContext();
        BridgeSocketIdentity fixtureIdentity = new BridgeSocketIdentity();
        try (ServerSocket fixture = GatewayServer.openLoopbackCallbackPort(0)) {
            LocalBridge.useEndpointForTests(new LocalBridge.Endpoint(fixture.getLocalPort(), fixtureIdentity));
            // Codex initialization makes a local request; the fixture holds the response open.
            Intent intent = new Intent(app, LoginActivity.class).putExtra("provider", "codex")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            fixture.setSoTimeout(4000);
            LoginActivity activity = (LoginActivity) test.startActivitySync(intent);
            try (Socket held = accept(fixture, fixtureIdentity)) {
                held.setSoTimeout(4000);
                Field webView = LoginActivity.class.getDeclaredField("webView");
                webView.setAccessible(true);
                WebView view = (WebView) webView.get(activity);
                Method start = LoginActivity.class.getDeclaredMethod("startLoginTask", Runnable.class);
                start.setAccessible(true);
                CountDownLatch entered = new CountDownLatch(1);
                CountDownLatch interrupted = new CountDownLatch(1);
                start.invoke(activity, (Runnable) () -> {
                    entered.countDown();
                    try { Thread.sleep(60_000); }
                    catch (InterruptedException expected) { interrupted.countDown(); }
                });
                if (!entered.await(2, TimeUnit.SECONDS)) throw new AssertionError("login worker not started");
                String request = GatewayServer.readCallbackRequestLine(held);
                if (request == null || !request.startsWith("GET /api/auth/codex/init"))
                    throw new AssertionError("login did not reach the fixture");
                FutureTask<Void> finished = new FutureTask<>(() -> {
                    while (held.getInputStream().read() != -1) { }
                    return null;
                });
                Thread acceptEof = new Thread(finished); acceptEof.setDaemon(true); acceptEof.start();
                if (rendererExit) {
                    test.runOnMainSync(() -> view.loadUrl("about:blank"));
                    PanelRefreshRuntime.awaitScript(test, view, "document.readyState === 'complete'");
                    test.runOnMainSync(() -> view.loadUrl("chrome://crash"));
                } else {
                    test.runOnMainSync(activity::finish);
                }
                finished.get(3, TimeUnit.SECONDS);
                if (!interrupted.await(1, TimeUnit.SECONDS)) throw new AssertionError("login worker did not stop");
                test.waitForIdleSync();
                if (!activity.isDestroyed() || webView.get(activity) != null || view.getParent() != null)
                    throw new AssertionError("closed login WebView is still attached");
            } finally { test.runOnMainSync(activity::finish); }
        } finally { LocalBridge.useEndpointForTests(null); }
    }

    private static void catPawRecreation(Instrumentation test, boolean directed) throws Exception {
        Context app = test.getTargetContext();
        Application application = (Application) app.getApplicationContext();
        BlockingQueue<LoginActivity> created = new LinkedBlockingQueue<>();
        BlockingQueue<LoginActivity> destroyed = new LinkedBlockingQueue<>();
        Application.ActivityLifecycleCallbacks callbacks = new Application.ActivityLifecycleCallbacks() {
            public void onActivityCreated(Activity activity, Bundle state) {
                if (activity instanceof LoginActivity) created.add((LoginActivity) activity);
            }
            public void onActivityStarted(Activity activity) { }
            public void onActivityResumed(Activity activity) { }
            public void onActivityPaused(Activity activity) { }
            public void onActivityStopped(Activity activity) { }
            public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
            public void onActivityDestroyed(Activity activity) {
                if (activity instanceof LoginActivity) destroyed.add((LoginActivity) activity);
            }
        };
        test.runOnMainSync(() -> application.registerActivityLifecycleCallbacks(callbacks));
        LoginActivity current = null;
        BridgeSocketIdentity fixtureIdentity = new BridgeSocketIdentity();
        try (ServerSocket fixture = GatewayServer.openLoopbackCallbackPort(0)) {
            LocalBridge.useEndpointForTests(new LocalBridge.Endpoint(fixture.getLocalPort(), fixtureIdentity));
            fixture.setSoTimeout(8000);
            Intent intent = new Intent(app, LoginActivity.class).putExtra("provider", "catpaw")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String path = directed ? CatPawRelogin.PATH : CatPawRelogin.STANDARD_PATH;
            String accountId = directed ? "fixture-account" : "";
            if (directed) intent.putExtra("reloginAccountId", accountId);
            current = (LoginActivity) test.startActivitySync(intent);
            if (created.poll(4, TimeUnit.SECONDS) != current) throw new AssertionError("initial Activity missing");
            Field sessionField = LoginActivity.class.getDeclaredField("catPawSession");
            sessionField.setAccessible(true);
            Object session = sessionField.get(current);
            try (Socket init = accept(fixture, fixtureIdentity)) {
                requireRequest(init, path, "init", "accountId", accountId);
                current = recreate(test, created, current, sessionField, session);
                assertNoRequest(fixture, fixtureIdentity);
                reply(init, "{\"ok\":true,\"flowId\":\"fixture-flow\",\"url\":\"about:blank\"}");
            }
            fixture.setSoTimeout(8000);
            try (Socket poll = accept(fixture, fixtureIdentity)) {
                requireRequest(poll, path, "poll", "flowId", "fixture-flow");
                current = recreate(test, created, current, sessionField, session);
                assertNoRequest(fixture, fixtureIdentity);
                reply(poll, "{\"ok\":true,\"status\":\"pending\"}");
            }
            fixture.setSoTimeout(8000);
            try (Socket poll = accept(fixture, fixtureIdentity)) {
                requireRequest(poll, path, "poll", "flowId", "fixture-flow");
                reply(poll, "{\"ok\":true,\"status\":\"pending\"}");
            }
            LoginActivity toClose = current;
            test.runOnMainSync(toClose::onBackPressed);
            fixture.setSoTimeout(8000);
            try (Socket cancel = accept(fixture, fixtureIdentity)) {
                requireRequest(cancel, path, "cancel", "flowId", "fixture-flow");
                reply(cancel, "{\"ok\":false,\"status\":\"cancelled\"}");
            }
            awaitDestroyed(destroyed, current);
            assertNoRequest(fixture, fixtureIdentity);

            fixture.setSoTimeout(8000);
            current = (LoginActivity) test.startActivitySync(intent);
            try (Socket init = accept(fixture, fixtureIdentity)) {
                requireRequest(init, path, "init", "accountId", accountId);
                test.runOnMainSync(current::onBackPressed);
                awaitDestroyed(destroyed, current);
                reply(init, "{\"ok\":true,\"flowId\":\"late-flow\",\"url\":\"about:blank\"}");
            }
            try (Socket cancel = accept(fixture, fixtureIdentity)) {
                requireRequest(cancel, path, "cancel", "flowId", "late-flow");
                reply(cancel, "{\"ok\":false,\"status\":\"cancelled\"}");
            }
            assertNoRequest(fixture, fixtureIdentity);

            if (!directed) {
                fixture.setSoTimeout(8000);
                current = (LoginActivity) test.startActivitySync(intent);
                CatPawLoginSession normal = (CatPawLoginSession) sessionField.get(current);
                try (Socket init = accept(fixture, fixtureIdentity)) {
                    requireRequest(init, path, "init", "accountId", "");
                    reply(init, "{\"ok\":true,\"flowId\":\"committing\",\"url\":\"about:blank\"}");
                }
                try (Socket poll = accept(fixture, fixtureIdentity)) {
                    requireRequest(poll, path, "poll", "flowId", "committing");
                    test.runOnMainSync(current::finish);
                    try (Socket cancel = accept(fixture, fixtureIdentity)) {
                        requireRequest(cancel, path, "cancel", "flowId", "committing");
                        reply(cancel, "{\"ok\":true,\"status\":\"ready\",\"accountId\":\"saved\",\"keyId\":\"saved\"}");
                    }
                    awaitDestroyed(destroyed, current);
                    if (!"ready".equals(normal.result.optString("status")))
                        throw new AssertionError("saved ordinary login was reported as cancelled");
                }
                assertNoRequest(fixture, fixtureIdentity);
            }
        } finally {
            LocalBridge.useEndpointForTests(null);
            if (current != null) {
                LoginActivity toFinish = current;
                test.runOnMainSync(toFinish::finish);
            }
            test.runOnMainSync(() -> application.unregisterActivityLifecycleCallbacks(callbacks));
        }
    }

    private static void awaitDestroyed(BlockingQueue<LoginActivity> destroyed, LoginActivity activity) throws InterruptedException {
        long deadline = android.os.SystemClock.elapsedRealtime() + 3000;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (destroyed.poll(500, TimeUnit.MILLISECONDS) == activity) return;
        }
        throw new AssertionError("explicit exit did not finish Activity promptly");
    }

    private static LoginActivity recreate(Instrumentation test, BlockingQueue<LoginActivity> created,
            LoginActivity old, Field sessionField, Object session) throws Exception {
        test.runOnMainSync(old::recreate);
        LoginActivity replacement = created.poll(8, TimeUnit.SECONDS);
        if (replacement == null || replacement == old) throw new AssertionError("Activity was not recreated");
        test.waitForIdleSync();
        if (!old.isDestroyed() || sessionField.get(replacement) != session)
            throw new AssertionError("CatPaw session not retained across recreation");
        return replacement;
    }

    private static Socket accept(ServerSocket fixture, BridgeSocketIdentity identity) throws Exception {
        Socket socket = fixture.accept();
        identity.accepted(socket);
        return socket;
    }

    private static void assertNoRequest(ServerSocket fixture, BridgeSocketIdentity fixtureIdentity) throws Exception {
        fixture.setSoTimeout(800);
        try (Socket unexpected = accept(fixture, fixtureIdentity)) {
            throw new AssertionError("unexpected request during recreation or after exit");
        } catch (SocketTimeoutException expected) { }
    }

    private static void requireRequest(Socket socket, String path, String action, String field, String value) throws Exception {
        socket.setSoTimeout(4000);
        InputStream input = socket.getInputStream();
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4 && header.size() < 16384) {
            int b = input.read();
            if (b < 0) throw new AssertionError("truncated fixture request");
            header.write(b);
            state = (state == 0 || state == 2) ? (b == '\r' ? state + 1 : 0)
                    : (b == '\n' ? state + 1 : 0);
        }
        if (state != 4) throw new AssertionError("fixture headers too large");
        String text = header.toString("UTF-8");
        if (!text.startsWith("POST " + path + action + " "))
            throw new AssertionError("unexpected CatPaw request: " + text.split("\r\n")[0]);
        int length = -1;
        for (String line : text.split("\r\n")) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
        }
        if (length < 0 || length > 4096) throw new AssertionError("invalid fixture body length");
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(body, offset, length - offset);
            if (count < 0) throw new AssertionError("truncated fixture body");
            offset += count;
        }
        if (!value.equals(new com.gaeul.allin.json.JSONObject(new String(body, StandardCharsets.UTF_8)).optString(field, "missing")))
            throw new AssertionError("CatPaw request does not reference expected session");
    }

    private static void reply(Socket socket, String json) throws Exception {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(body);
        socket.getOutputStream().flush();
    }
}
