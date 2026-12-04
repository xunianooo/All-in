package com.gaeul.allin;

import android.content.Context;
import android.content.ContextWrapper;
import android.os.SystemClock;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Exercises the production routes against a TCP peer on the same Android device. */
final class ResponsesClineRuntime {
    private static final String KEY = "android-responses-cline-fixture";
    private static final String CLINE_MODEL = "cline-pass/deepseek-v4.1-flash";
    private static final String RESPONSE_EVENTS = ": heartbeat\r\n\r\n"
            + "event: response.output_text.delta\r\ndata: {\"type\":\"response.output_text.delta\",\r\n"
            + ": between data fields\r\ndata: \"delta\":\"android-multiline\"}\r\n\r\n"
            + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\r\n\r\n";
    private static final String CHAT_EVENT = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"android-cline\"}}]}\n\n";

    private enum Case { MULTILINE, USAGE_AFTER_CONVERSION_FAILURE, CLINE_DEADLINE, CLINE_GATEWAY_ERROR }

    static String run(Context target) throws Exception {
        exercise(target, Case.MULTILINE);
        exercise(target, Case.USAGE_AFTER_CONVERSION_FAILURE);
        long deadlineMs = exercise(target, Case.CLINE_DEADLINE);
        exercise(target, Case.CLINE_GATEWAY_ERROR);
        return "ANDROID_RESPONSES_CLINE_PASS multiline Responses completed; Cline peer closed in " + deadlineMs + " ms\n"
                + "ANDROID_RESPONSES_USAGE_PASS upstream 200, conversion 502, exactly 11 reported tokens\n"
                + "ANDROID_CLINE_GATEWAY_ERROR_PASS upstream/client 503, one Cline request, zero backup requests";
    }

    private static long exercise(Context target, Case scenario) throws Exception {
        boolean gatewayError = scenario == Case.CLINE_GATEWAY_ERROR;
        boolean responses = scenario == Case.MULTILINE || scenario == Case.USAGE_AFTER_CONVERSION_FAILURE;
        boolean stream = scenario == Case.MULTILINE || scenario == Case.CLINE_DEADLINE;
        File root = File.createTempFile("responses-cline-", ".fixture", target.getFilesDir());
        check(root.delete() && root.mkdir(), "isolated files directory");
        Context context = new ContextWrapper(target) {
            @Override public File getFilesDir() { return root; }
            @Override public Context getApplicationContext() { return this; }
        };
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (ServerSocket upstream = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            upstream.setSoTimeout(6000);
            String provider = responses ? "runtime-responses" : "cline";
            String model = responses ? "fixture-model" : CLINE_MODEL;
            String base = responses ? "http://127.0.0.1:" + upstream.getLocalPort() + "/v1" : "https://api.cline.bot/api/v1";
            JSONObject config = new JSONObject().put("schemaVersion", 4)
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", KEY))
                    .put("resilience", new JSONObject().put("heartbeat", false).put("patienceMillis", 0))
                    .put("failover", new JSONObject().put("enabled", true).put("requestBudgetMs", 2500))
                    .put("providers", new JSONArray().put(new JSONObject().put("id", provider)
                            .put("type", "subscription").put("protocol", responses ? "responses" : "openai")
                            .put("enabled", true).put("keys", new JSONArray().put(KEY))
                            .put("models", new JSONArray().put(model)).put("baseUrl", base)));
            if (gatewayError) {
                config.put("routing", new JSONObject().put("groupsEnabled", true));
                config.getJSONArray("providers").put(new JSONObject().put("id", "fixture-backup")
                        .put("type", "subscription").put("protocol", "openai").put("enabled", true)
                        .put("keys", new JSONArray().put(KEY)).put("models", new JSONArray().put("backup"))
                        .put("baseUrl", "http://127.0.0.1:" + upstream.getLocalPort() + "/backup"));
                config.put("groups", new JSONArray().put(new JSONObject().put("id", "cline-test").put("strategy", "order")
                        .put("targets", new JSONArray().put(provider + "/" + model).put("fixture-backup/backup"))));
            }
            AtomicConfigFile.write(new File(root, "config.json"), config.toString());
            GatewayServer gateway = new GatewayServer(context, GatewayServer.ListenPlan.damaged(0));
            // Both paths use Android's real HttpURLConnection against the loopback peer.
            gateway.setVendorConnectionsForTests(url -> {
                URL requested = new URL(url);
                return (HttpURLConnection) new URL("http://127.0.0.1:" + upstream.getLocalPort()
                        + requested.getFile()).openConnection(Proxy.NO_PROXY);
            });
            try {
                gateway.start(10000, true);
                String requestedModel = gatewayError ? "group/cline-test" : provider + "/" + model;
                int expectedStatus = gatewayError ? 503 : stream ? 200 : 502;
                Future<String> client = workers.submit(() -> request(gateway.getListeningPort(), requestedModel, stream, expectedStatus));
                long elapsed = 0;
                try (Socket peer = upstream.accept()) {
                    peer.setSoTimeout(5500);
                    BufferedInputStream input = new BufferedInputStream(peer.getInputStream());
                    String expected = responses ? "/v1/responses" : "/api/v1/chat/completions";
                    check(line(input).startsWith("POST " + expected + " "), "unexpected upstream route");
                    int length = 0;
                    for (String header; !(header = line(input)).isEmpty();)
                        if (header.toLowerCase(Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(header.substring(15).trim());
                    check(length > 0 && length < 65536, "upstream request length");
                    byte[] body = new byte[length];
                    new DataInputStream(input).readFully(body);
                    check(new JSONObject(new String(body, StandardCharsets.UTF_8)).optBoolean("stream") == stream, "upstream stream flag");
                    OutputStream out = peer.getOutputStream();
                    String contentType = stream ? "text/event-stream" : "application/json";
                    out.write(bytes("HTTP/1.1 " + (gatewayError ? "503 Service Unavailable" : "200 OK")
                            + "\r\nContent-Type: " + contentType + "\r\nConnection: close\r\n\r\n"));
                    if (gatewayError) out.write(bytes("{\"error\":{\"message\":\"rate limit\"}}"));
                    else if (stream) out.write(bytes(responses ? RESPONSE_EVENTS : CHAT_EVENT));
                    else out.write(bytes("{\"object\":\"response\",\"status\":\"completed\",\"output\":[{\"type\":\"image_generation_call\"}],"
                            + "\"usage\":{\"input_tokens\":8,\"output_tokens\":3}}"));
                    out.flush();
                    if (responses || gatewayError) peer.shutdownOutput();
                    else {
                        long start = SystemClock.elapsedRealtime();
                        check(input.read() == -1, "Cline peer remained connected after request deadline");
                        elapsed = SystemClock.elapsedRealtime() - start;
                    }
                }
                String reply = client.get(8, TimeUnit.SECONDS);
                if (gatewayError) {
                    check(reply.contains("execution outcome unknown"), "client must receive the unknown-execution error");
                    upstream.setSoTimeout(350);
                    try (Socket unexpected = upstream.accept()) {
                        throw new AssertionError("Cline 503 sent an additional upstream request");
                    } catch (java.net.SocketTimeoutException expected) { }
                } else if (!stream) {
                    check(new JSONObject(reply).has("error"), "client must receive the conversion error");
                    UsageLedger.flushPending();
                    JSONArray rows = UsageLedger.recentRequests(8, false, provider);
                    int attempts = 0;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.getJSONObject(i);
                        if (row.optInt("attempt") < 1) continue;
                        attempts++;
                        check(row.optInt("upstreamStatus") == 200 && row.optInt("statusCode") == 502
                                && row.optInt("totalTokens") == 11 && "known".equals(row.optString("usageSource"))
                                && "failed".equals(row.optString("conversionStatus")), "Android usage and conversion attribution");
                    }
                    check(attempts == 1, "Android ledger must contain exactly one attempt");
                } else if (responses) {
                    check(reply.contains("android-multiline") && reply.contains("data: [DONE]")
                            && reply.indexOf("[DONE]") == reply.lastIndexOf("[DONE]"), "incomplete converted Responses stream");
                } else check(!reply.contains("[DONE]"), "Cline cancellation looked like a successful completion");
                return elapsed;
            } finally { gateway.stop(); }
        } finally { workers.shutdownNow(); }
    }

    private static String request(int port, String model, boolean stream, int expectedStatus) throws Exception {
        HttpURLConnection client = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/v1/chat/completions").openConnection(Proxy.NO_PROXY);
        try {
            client.setConnectTimeout(4000);
            client.setReadTimeout(8000);
            client.setRequestMethod("POST");
            client.setDoOutput(true);
            client.setRequestProperty("Content-Type", "application/json");
            client.setRequestProperty("Accept-Encoding", "identity");
            client.setRequestProperty("Authorization", "Bearer " + KEY);
            byte[] payload = bytes(new JSONObject().put("model", model).put("stream", stream).put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "user").put("content", "fixture"))).toString());
            client.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = client.getOutputStream()) { out.write(payload); }
            int status = client.getResponseCode();
            check(status == expectedStatus, "gateway HTTP status: " + status);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream in = stream ? client.getInputStream() : client.getErrorStream()) {
                byte[] block = new byte[1024];
                for (int n; (n = in.read(block)) != -1;) {
                    check(data.size() + n <= 32768, "fixture response too large");
                    data.write(block, 0, n);
                }
            }
            return data.toString("UTF-8");
        } finally { client.disconnect(); }
    }

    private static String line(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b; (b = input.read()) >= 0;) {
            if (b == '\n') return line.toString("UTF-8").trim();
            if (line.size() >= 8192) throw new IOException("fixture header too long");
            line.write(b);
        }
        throw new IOException("truncated fixture header");
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
