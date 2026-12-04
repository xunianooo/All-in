package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONArray;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.UnknownHostException;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Exercises Cline usage and inference through NetworkPolicy.openHttp with a synthetic HTTPS handler. */
public final class ClineUsageLayersHttpTest {
    static String[] body = new String[3];
    static int[] status = new int[3];
    static IOException[] failure = new IOException[3];
    static int opened, closed;
    static void check(boolean b, String message) { if (!b) throw new AssertionError(message); }
    static class Fixture extends HttpURLConnection {
        final int part;
        Fixture(URL url) { super(url); String p=url.getPath(); part=p.endsWith("/balance") ? 1 : p.endsWith("/usage-limits") ? 2 : 0; opened++; }
        public void connect() {}
        public void disconnect() { closed++; }
        public boolean usingProxy() { return false; }
        public int getResponseCode() throws IOException { if (failure[part] != null) throw failure[part]; return status[part]; }
        public InputStream getInputStream() { return new ByteArrayInputStream(body[part].getBytes(StandardCharsets.UTF_8)); }
    }
    static void reset() {
        body = new String[]{"{\"id\":\"fixture\"}", "{\"balance\":0}", "{\"limits\":[]}"};
        status = new int[]{200,200,200}; failure = new IOException[3];
    }
    static JSONObject run() throws Exception {
        int beforeOpen=opened, beforeClose=closed;
        JSONObject out=ClineAuth.fetchUsage("test-token", false);
        check(opened-beforeOpen==closed-beforeClose, "all connections closed");
        return out;
    }
    static JSONObject section(JSONObject o, String key) throws Exception { return o.getJSONObject("sections").getJSONObject(key); }
    static void unknown(JSONObject o, String key) throws Exception {
        check(!o.optBoolean("complete") && o.has("unread"), key+" incomplete and unread");
        check("unknown".equals(section(o,key).optString("status")), key+" unknown");
        check(o.isNull("affectsInference") && "unknown".equals(o.optString("inferenceStatus")), "no inference assertion");
    }
    private enum Inference { STOP_ON_SEND, DEADLINE_ON_READ, SUCCESS }
    private static final String MODEL = "cline-pass/deepseek-v4.1-flash";
    private static volatile Inference mode;
    private static volatile InferenceConnection inference;

    private static final class InferenceConnection extends HttpURLConnection {
        final Inference scenario;
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final CountDownLatch blocked = new CountDownLatch(1), disconnected = new CountDownLatch(1);
        volatile int connectBudget, readBudget, headersBudget;

        InferenceConnection(URL url, Inference scenario) { super(url); this.scenario = scenario; }
        @Override public void connect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { disconnected.countDown(); }

        private void waitForDisconnect() throws IOException {
            blocked.countDown();
            try {
                check(disconnected.await(8, TimeUnit.SECONDS), "gateway must disconnect blocked transport");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            throw new IOException("fixture disconnected");
        }

        @Override public OutputStream getOutputStream() throws IOException {
            check(!getInstanceFollowRedirects() && "POST".equals(getRequestMethod()), "Cline POST with redirects disabled");
            check(("Bearer " + VendorPolicyGatewayHttpTest.KEY).equals(getRequestProperty("Authorization")), "Cline bearer");
            check("text/event-stream, application/json".equals(getRequestProperty("Accept")), "Cline Accept header");
            connectBudget = getConnectTimeout();
            readBudget = getReadTimeout();
            if (scenario == Inference.STOP_ON_SEND) waitForDisconnect();
            return sent;
        }

        @Override public int getResponseCode() {
            headersBudget = getReadTimeout();
            check(new JSONObject(new String(sent.toByteArray(), StandardCharsets.UTF_8)).optBoolean("stream"), "stream POST delivered");
            return 200;
        }

        @Override public String getHeaderField(String name) {
            return "Content-Type".equalsIgnoreCase(name) ? "text/event-stream" : null;
        }

        @Override public InputStream getInputStream() {
            if (scenario == Inference.SUCCESS) {
                return new ByteArrayInputStream(VendorPolicyGatewayHttpTest.SSE.getBytes(StandardCharsets.UTF_8));
            }
            return new InputStream() {
                @Override public int read() throws IOException { waitForDisconnect(); return -1; }
            };
        }
    }

    private static URLConnection openFixture(URL url) throws IOException {
        if (mode == null) return new Fixture(url);
        if (!"api.cline.bot".equals(url.getHost()) || !"/api/v1/chat/completions".equals(url.getPath())) {
            throw new IOException("Unexpected synthetic inference URL");
        }
        check(inference == null, "single Cline attempt");
        InferenceConnection connection = new InferenceConnection(url, mode);
        inference = connection;
        return connection;
    }

    private static void inference(Inference scenario) throws Exception {
        int budget = scenario == Inference.DEADLINE_ON_READ ? 2000 : 5000;
        JSONObject provider = VendorPolicyGatewayHttpTest.provider("cline", "openai", "https://api.cline.bot/api/v1", MODEL)
                .put("type", "subscription");
        JSONObject config = VendorPolicyGatewayHttpTest.config(provider);
        config.getJSONObject("failover").put("requestBudgetMs", budget);
        inference = null;
        mode = scenario;
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (VendorPolicyGatewayHttpTest.Gateway fixture = new VendorPolicyGatewayHttpTest.Gateway(config, null, false)) {
            fixture.gateway.setVendorConnectionsForTests(null);
            Future<VendorPolicyGatewayHttpTest.Result> pending = worker.submit(() -> VendorPolicyGatewayHttpTest.post(
                    fixture, "/v1/chat/completions", VendorPolicyGatewayHttpTest.body("cline/" + MODEL, true)));
            if (scenario != Inference.SUCCESS) {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (inference == null && !pending.isDone() && System.nanoTime() < until) Thread.sleep(10);
                check(inference != null && inference.blocked.await(4, TimeUnit.SECONDS), "fixture reached blocking I/O: " + scenario);
                if (scenario == Inference.STOP_ON_SEND) fixture.gateway.stop();
                check(inference.disconnected.await(4, TimeUnit.SECONDS), "connection cancelled: " + scenario);
            }
            VendorPolicyGatewayHttpTest.Result result = pending.get(4, TimeUnit.SECONDS);
            check(inference != null, "ordinary Cline HTTPS transport opened");
            check(inference.connectBudget > 0 && inference.connectBudget <= budget, "remaining connect budget");
            check(inference.readBudget > 0 && inference.readBudget <= budget, "remaining read budget");
            if (scenario == Inference.STOP_ON_SEND) {
                check(result.status >= 400 && inference.sent.size() == 0, "stop prevents request body send");
            } else {
                check(inference.headersBudget > 0 && inference.headersBudget <= inference.readBudget, "remaining response budget");
                if (scenario == Inference.SUCCESS) {
                    check(result.status == 200 && result.body.contains("hello") && result.body.contains("[DONE]"), "Cline stream completes");
                    check(inference.disconnected.await(4, TimeUnit.SECONDS), "successful stream closes upstream");
                } else {
                    check(!result.body.contains("[DONE]"), "deadline does not report stream success");
                }
            }
        } finally {
            if (inference != null) inference.disconnect();
            worker.shutdownNow();
            mode = null;
        }
    }

    private enum RoutingCase {
        WRITE_TIMEOUT(0), NO_HTTP_STATUS(-1), PRE_SEND(0), RATE_LIMIT(429),
        INTERNAL_ERROR(500), BAD_GATEWAY(502), UNAVAILABLE(503), GATEWAY_TIMEOUT(504);

        final int status;
        RoutingCase(int status) { this.status = status; }
    }

    private static void routing(RoutingCase scenario, boolean probe) throws Exception {
        JSONObject cline = VendorPolicyGatewayHttpTest.provider("cline", "openai", "https://api.cline.bot/api/v1", MODEL)
                .put("type", "subscription");
        JSONObject config = VendorPolicyGatewayHttpTest.config(cline);
        config.getJSONArray("providers").put(VendorPolicyGatewayHttpTest.provider(
                "backup", "openai", "https://fixture.invalid/backup", "model"));
        config.put("groups", new JSONArray().put(new JSONObject().put("id", "g").put("strategy", "order")
                .put("targets", new JSONArray().put("cline/" + MODEL).put("backup/model"))));
        final int[] opens = {0};
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        try (VendorPolicyGatewayHttpTest.Upstream backup = new VendorPolicyGatewayHttpTest.Upstream(
                     (request, count) -> new VendorPolicyGatewayHttpTest.Reply(200, "application/json", VendorPolicyGatewayHttpTest.CHAT));
             VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(config, backup, false)) {
            gateway.gateway.setVendorConnectionsForTests(value -> {
                URL url = new URL(value);
                if (!"api.cline.bot".equals(url.getHost())) {
                    check("fixture.invalid".equals(url.getHost()), "unexpected backup host");
                    return NetworkPolicy.openHttp("http://127.0.0.1:" + backup.server.getLocalPort() + url.getFile());
                }
                opens[0]++;
                if (scenario == RoutingCase.PRE_SEND) throw new UnknownHostException("synthetic pre-send failure");
                return new HttpURLConnection(url) {
                    @Override public void connect() { }
                    @Override public void disconnect() { }
                    @Override public boolean usingProxy() { return false; }
                    @Override public OutputStream getOutputStream() { return sent; }
                    @Override public int getResponseCode() throws IOException {
                        check(sent.size() > 0, "Cline body sent before response");
                        if (scenario == RoutingCase.WRITE_TIMEOUT) throw new SocketTimeoutException("synthetic response timeout");
                        return scenario.status;
                    }
                    @Override public InputStream getErrorStream() {
                        // An ambiguous 5xx must never be normalized to a replayable 429 by its body.
                        return new ByteArrayInputStream("{\"error\":{\"message\":\"rate limit\"}}".getBytes(StandardCharsets.UTF_8));
                    }
                    @Override public String getHeaderField(String name) {
                        return "Content-Type".equalsIgnoreCase(name) ? "application/json" : null;
                    }
                };
            });
            String path = probe ? "/api/test-model" : "/v1/chat/completions";
            JSONObject request = probe ? new JSONObject().put("model", "group/g") : VendorPolicyGatewayHttpTest.body("group/g", false);
            VendorPolicyGatewayHttpTest.Result result = probe ? managementProbe(gateway, path, request)
                    : VendorPolicyGatewayHttpTest.post(gateway, path, request);
            check(opens[0] == 1, "one Cline attempt: " + scenario + " probe=" + probe + " opens=" + opens[0] + " HTTP=" + result.status + " " + result.body);
            if (scenario == RoutingCase.WRITE_TIMEOUT || scenario == RoutingCase.NO_HTTP_STATUS || scenario.status >= 500) {
                check(sent.size() > 0 && backup.requests.isEmpty(), "sent Cline request never reaches backup: " + scenario + " " + result.body);
                if (probe) {
                    JSONObject response = new JSONObject(result.body);
                    check(!response.optBoolean("ok") && response.optBoolean("executionUnknown"), "probe reports unknown execution: " + response);
                } else {
                    int expectedStatus = scenario.status <= 0 ? 502 : scenario.status;
                    check(result.status == expectedStatus && result.body.contains("execution outcome unknown"),
                            "ordinary route preserves the status and reports unknown execution: " + result.body);
                }
            } else {
                check(backup.requests.size() == 1, "safe failure reaches backup: " + scenario + " " + result.body);
                if (scenario == RoutingCase.PRE_SEND) check(sent.size() == 0, "pre-send failure has no body");
                if (probe) check(new JSONObject(result.body).optBoolean("ok"), "probe fallback succeeds: " + result.body);
                else check(result.status == 200 && result.body.contains("ok"), "ordinary fallback succeeds: " + result.body);
            }
        }
    }

    private static VendorPolicyGatewayHttpTest.Result managementProbe(VendorPolicyGatewayHttpTest.Gateway gateway,
            String path, JSONObject body) throws Exception {
        URL url = new URL("http://127.0.0.1:" + gateway.getListeningPort() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("X-All-In-Management", GatewayManagementCredential.get());
            try (OutputStream out = conn.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            VendorPolicyGatewayHttpTest.Result result = new VendorPolicyGatewayHttpTest.Result();
            result.status = conn.getResponseCode();
            try (InputStream in = result.status < 400 ? conn.getInputStream() : conn.getErrorStream()) {
                result.body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return result;
        } finally { conn.disconnect(); }
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            protected URLConnection openConnection(URL url) throws IOException { return openFixture(url); }
            protected URLConnection openConnection(URL url, Proxy proxy) throws IOException { return openFixture(url); }
        });
        reset(); JSONObject o=run();
        check(o.optBoolean("ok") && o.optBoolean("complete") && !o.optBoolean("partial"), "complete real zero");
        check(o.has("balanceUSD") && o.getDouble("balanceUSD")==0 && o.getJSONArray("limits").length()==0, "zero/empty are explicit");
        for (String invalid : new String[]{"{}", "{\"error\":\"denied\"}", "{\"success\":false,\"id\":\"x\"}", "not-json"}) {
            reset(); body[0]=invalid; o=run(); unknown(o,"identity"); check(!o.optBoolean("ok"), "invalid identity");
        }
        for (int code : new int[]{401,403,429,503}) {
            reset(); status[0]=code; o=run(); unknown(o,"identity");
            check(section(o,"identity").optInt("httpStatus")==code, "HTTP retained");
            check("ok".equals(section(o,"limits").optString("status")) && o.optBoolean("partial"), "other successful part retained");
        }
        for (int part=1; part<=2; part++) for (String invalid : new String[]{"{}", "not-json", "{\"error\":\"bad\"}"}) {
            reset(); body[part]=invalid; o=run(); unknown(o,part==1 ? "balance" : "limits");
            check(o.optBoolean("ok") && o.optBoolean("partial"), "identity preserved");
            if (part==1) check(!o.has("balanceUSD"), "missing balance never zero");
            else check(!o.has("limits"), "missing limits never empty");
        }
        reset(); body[2]="{\"limits\":[{\"type\":\"week\"}]}"; o=run(); unknown(o,"limits"); check(!o.has("limits"),"missing percent never zero");
        reset(); body[2]="{\"limits\":[{\"type\":\"week\",\"percentUsed\":0},{\"type\":\"day\"}]}"; o=run(); unknown(o,"limits"); check(o.getJSONArray("limits").length()==1,"valid window retained");
        reset(); status[2]=404; o=run(); unknown(o,"limits"); check(section(o,"limits").optInt("httpStatus")==404,"unsupported endpoint unknown");
        IOException[] errors={new UnknownHostException(),new SSLException("test"),new SocketTimeoutException()};
        String[] kinds={"dns","tls","timeout"};
        for(int i=0;i<errors.length;i++) { reset(); failure[0]=errors[i]; o=run(); unknown(o,"identity"); check(kinds[i].equals(section(o,"identity").optString("errorKind")),"transport kind "+kinds[i]); }
        for (Inference scenario : Inference.values()) inference(scenario);
        for (RoutingCase scenario : RoutingCase.values()) { routing(scenario, false); routing(scenario, true); }
    }
}
