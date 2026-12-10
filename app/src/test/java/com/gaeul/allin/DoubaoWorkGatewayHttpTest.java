package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real loopback HTTP tests for Doubao Work login, catalog sync, read-only billing, chat, tools, images, cooldown, and cleanup. */
public final class DoubaoWorkGatewayHttpTest {
    private static final String AUTH = "doubao-fixture-auth";
    private static final String COOKIE = "sessionid=synthetic_sid_001; ttwid=synthetic_ttwid; device_id=7700112233";

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static final class MockDoubao implements AutoCloseable {
        final ServerSocket server;
        final Thread thread;
        volatile String chatMode = "normal";
        volatile int authStatus = 200;
        final AtomicInteger upstreamCalls = new AtomicInteger();
        final AtomicInteger chatCalls = new AtomicInteger();
        final AtomicInteger deleteCalls = new AtomicInteger();
        final AtomicInteger checkinWriteCalls = new AtomicInteger();
        final AtomicInteger imageCommitCalls = new AtomicInteger();
        volatile CountDownLatch deleteLatch = new CountDownLatch(1);
        volatile String lastChatBody = "";
        volatile String lastDeleteBody = "";

        MockDoubao() throws IOException {
            server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        Thread t = new Thread(() -> handle(s), "mock-doubao-conn");
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException ignored) {}
                }
            }, "mock-doubao-accept");
            thread.setDaemon(true);
            thread.start();
        }

        String origin() { return "http://127.0.0.1:" + server.getLocalPort(); }

        private void handle(Socket s) {
            try (Socket c = s) {
                c.setSoTimeout(10000);
                InputStream in = c.getInputStream();
                ByteArrayOutputStream hb = new ByteArrayOutputStream();
                int state = 0, x;
                while (state < 4 && (x = in.read()) != -1) {
                    hb.write(x);
                    state = state == 0 && x == 13 ? 1 : state == 1 && x == 10 ? 2 : state == 2 && x == 13 ? 3 : state == 3 && x == 10 ? 4 : 0;
                }
                String header = hb.toString("UTF-8");
                String firstLine = header.split("\r\n")[0];
                upstreamCalls.incrementAndGet();
                String[] parts = firstLine.split(" ");
                String fullPath = parts.length > 1 ? parts[1] : "/";
                String path = fullPath.contains("?") ? fullPath.substring(0, fullPath.indexOf('?')) : fullPath;
                int len = 0;
                for (String line : header.split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                        len = Integer.parseInt(line.substring(15).trim());
                    }
                }
                byte[] bodyBytes = new byte[len];
                int pos = 0, n;
                while (pos < len && (n = in.read(bodyBytes, pos, len - pos)) != -1) pos += n;
                String body = new String(bodyBytes, StandardCharsets.UTF_8);

                OutputStream out = c.getOutputStream();
                if (path.contains("/ug/campaign/landing/checkin")) {
                    checkinWriteCalls.incrementAndGet();
                    writeResp(out, 500, "application/json", "{\"code\":710010702,\"msg\":\"MUST NEVER CALL\"}");
                    return;
                }
                if (path.startsWith("/passport/account/info/v2/")) {
                    if (authStatus != 200) {
                        writeResp(out, 200, "application/json", "{\"message\":\"error\",\"data\":{\"error_code\":710012001,\"description\":\"expired\"}}");
                    } else {
                        writeResp(out, 200, "application/json", "{\"message\":\"success\",\"data\":{\"user_id_str\":\"10086001\",\"name\":\"豆包测试用户\"}}");
                    }
                    return;
                }
                if (path.startsWith("/alice/user/launch")) {
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"default_bot_id\":\"7338286299411103781\",\"country\":\"CN\"}}");
                    return;
                }
                if (path.startsWith("/alice/slot/action_bar_v3/brief_list")) {
                    String catalog = "{\"code\":0,\"data\":{\"menuConfV2\":{\"mode_list\":{\"item_list\":[{\"default_conversation_mode\":\"office\",\"mode_id\":\"3\",\"agent_mode\":1,\"model_list\":{\"item_list\":["
                            + "{\"model_item_key\":\"person-deepseek-v4-1-flash-261017\",\"name\":\"DeepSeek V4.1 Flash\",\"item_id\":10001,\"conversation_mode_list\":[\"office\"],\"reasoning_effort_config\":{\"default_level\":5,\"option_list\":[{\"level\":3},{\"level\":5}]},\"model_extra_params\":{\"total_window_size\":\"300000\"},\"tag_list\":[{\"text\":\"限时优惠 0.01x\"}]},"
                            + "{\"model_item_key\":\"person-kimi-k3-1-pro-261111\",\"name\":\"Kimi K3.1 Pro\",\"item_id\":10001,\"conversation_mode_list\":[\"office\"],\"reasoning_effort_config\":{\"default_level\":5,\"option_list\":[{\"level\":5}]},\"model_extra_params\":{\"total_window_size\":\"300000\"},\"tag_list\":[{\"text\":\"0.95x\"}]}"
                            + "]}}]}}}}";
                    writeResp(out, 200, "application/json", catalog);
                    return;
                }
                if (path.startsWith("/alice/commerce/sale/subscription/quota/summary/")) {
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"window_limit_section\":{\"window_limit_groups\":[{\"feature_group_name\":\"办公额度\",\"window_limits\":[{\"window_type\":\"cycle\",\"used_amount\":250,\"total_amount\":2000,\"end_time\":1800000000}]}]}}}");
                    return;
                }
                if (path.startsWith("/alice/commerce/sale/subscription/overview/")) {
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"current_subscription\":{\"display\":{\"short_name\":\"豆包工作 Pro\"}}}}");
                    return;
                }
                if (path.startsWith("/alice/commerce/sale/marketing/card/list/")) {
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"cards\":[]}}");
                    return;
                }
                if (path.startsWith("/alice/ug/campaign/v3/detail/")) {
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"tasks\":[{\"campaign_code\":\"daily_signin\",\"task_status\":2,\"daily_checkin\":{\"checked_in_today\":false,\"continuous_days\":2,\"reward\":{\"reward_amount\":200}}}]}}");
                    return;
                }
                if (path.startsWith("/im/conversation/batch_del_user_conv")) {
                    deleteCalls.incrementAndGet();
                    if (body.contains("770009")) {
                        lastDeleteBody = body;
                        deleteLatch.countDown();
                    }
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{}}");
                    return;
                }
                if (path.startsWith("/alice/resource/prepare_upload")) {
                    String hostPort = "imagex.bytedanceapi.com";
                    writeResp(out, 200, "application/json", "{\"code\":0,\"data\":{\"service_id\":\"svc1\",\"upload_host\":\"" + hostPort + "\",\"upload_auth_token\":{\"access_key\":\"AK1\",\"secret_key\":\"SK1\",\"session_token\":\"ST1\"}}}");
                    return;
                }
                if (fullPath.contains("Action=ApplyImageUpload")) {
                    String hostPort = "tos-d-x-lf.bytedancevod.com";
                    String resp = "{\"Result\":{\"UploadAddress\":{\"SessionKey\":\"sess_img_1\",\"UploadHosts\":[\"" + hostPort + "\"],\"StoreInfos\":[{\"StoreUri\":\"tos-cn/img1.png\",\"Auth\":\"tos_auth_1\"}]}}}";
                    writeResp(out, 200, "application/json", resp);
                    return;
                }
                if (path.startsWith("/upload/v1/")) {
                    writeResp(out, 200, "application/json", "{\"code\":2000}");
                    return;
                }
                if (fullPath.contains("Action=CommitImageUpload")) {
                    imageCommitCalls.incrementAndGet();
                    writeResp(out, 200, "application/json", "{\"Result\":{\"Results\":[{\"Uri\":\"tos-cn/img1.png\"}],\"PluginResult\":[{\"ImageWidth\":10,\"ImageHeight\":10}]}}");
                    return;
                }
                if (path.startsWith("/chat/completion")) {
                    lastChatBody = body;
                    chatCalls.incrementAndGet();
                    if ("first_event_rejected".equals(chatMode)) {
                        writeResp(out, 200, "text/event-stream",
                                "event: gateway-error\ndata: {\"code\":710020202,\"msg\":\"conversation rejected\"}\n\n");
                        return;
                    }
                    String m = chatMode;
                    String localId = new JSONObject(body).getJSONObject("client_meta").getString("local_conversation_id");
                    if ("broken_stream".equals(m)) {
                        writeResp(out, 200, "text/event-stream", ack(localId, "770009"));
                        return;
                    }
                    if ("captcha".equals(m)) {
                        writeResp(out, 200, "text/event-stream", "event: gateway-error\ndata: {\"code\":710022004,\"msg\":\"captcha required\"}\n\n");
                        return;
                    }
                    if ("expired".equals(m)) {
                        writeResp(out, 200, "application/json", "{\"code\":710012001,\"msg\":\"session expired\"}");
                        return;
                    }
                    if (m.startsWith("quota")) {
                        String first = new JSONObject().put("message_id", "quota_case").put("patch_op", new JSONArray()
                                .put(new JSONObject().put("patch_object", 1).put("patch_type", 2).put("patch_value", new JSONObject()
                                        .put("content_block", new JSONArray().put(new JSONObject().put("block_id", "t1")
                                                .put("content", new JSONObject().put("text_block", new JSONObject().put("text", "近")))))))).toString();
                        String text = " 7 天免费额度已使用完，预计12月11日 19:57 恢复";
                        if ("quota_incomplete_sentence".equals(m)) text = " 7 天免费额度已使用完了吗？";
                        if ("quota_bad_month".equals(m)) text = text.replace("12月", "99月");
                        if ("quota_bad_day".equals(m)) text = text.replace("12月11日", "4月31日");
                        if ("quota_bad_clock".equals(m)) text = text.replace("19:57", "19:99");
                        if ("quota_leap_day".equals(m)) text = text.replace("12月11日", "2月29日");
                        if ("quota_generic".equals(m)) text = text.replace("免费", "");
                        String sse = ack(localId, "770010");
                        if ("quota_after_reasoning".equals(m)) {
                            sse += "event: STREAM_CHUNK\ndata: {\"message_id\":\"m\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"r1\",\"block_type\":10040,\"content\":{\"text_block\":{\"text\":\"思考中\"}}}]}}]}\n\n";
                        }
                        sse += "event: STREAM_CHUNK\ndata: " + first + "\n\n"
                                + "event: CHUNK_DELTA\ndata: " + new JSONObject().put("text", text) + "\n\n";
                        if ("quota_discussion".equals(m)) {
                            sse += "event: CHUNK_DELTA\ndata: " + new JSONObject().put("text", "。这是界面提示的例子。") + "\n\n";
                        }
                        writeResp(out, 200, "text/event-stream", sse + "event: SSE_REPLY_END\ndata: {\"end_type\":3}\n\n");
                        return;
                    }
                    if ("tool".equals(m)) {
                        String toolJson = "{\"content\":\"正在调用工具\",\"tool_calls\":[{\"name\":\"calc\",\"arguments\":{\"expr\":\"1+2\"}}]}";
                        String sse = ack(localId, "900001")
                                + "event: STREAM_CHUNK\ndata: {\"message_id\":\"m_tool\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"r1\",\"block_type\":10040,\"content\":{\"text_block\":{\"text\":\"需要计算\"}}}]}}]}\n\n"
                                + "event: STREAM_CHUNK\ndata: " + new JSONObject().put("message_id", "m_tool").put("patch_op", new JSONArray()
                                        .put(new JSONObject().put("patch_object", 1).put("patch_type", 2).put("patch_value", new JSONObject()
                                                .put("content_block", new JSONArray().put(new JSONObject().put("block_id", "t1").put("block_type", 10000)
                                                        .put("content", new JSONObject().put("text_block", new JSONObject().put("text", toolJson)))))))) + "\n\n"
                                + "event: SSE_REPLY_END\ndata: {\"end_type\":3}\n\n";
                        writeResp(out, 200, "text/event-stream", sse);
                        return;
                    }
                    String sse = ack(localId, "880001")
                            + "event: STREAM_CHUNK\ndata: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"r1\",\"block_type\":10040,\"content\":{\"text_block\":{\"text\":\"心算一下\"}}}]}}]}\n\n"
                            + "event: STREAM_CHUNK\ndata: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":1,\"patch_type\":2,\"patch_value\":{\"content_block\":[{\"block_id\":\"t1\",\"block_type\":10000,\"content\":{\"text_block\":{\"text\":\"答案是\"}}}]}}]}\n\n"
                            + "event: CHUNK_DELTA\ndata: {\"text\":\" 2\"}\n\n"
                            + "event: STREAM_CHUNK\ndata: {\"message_id\":\"m1\",\"patch_op\":[{\"patch_object\":50,\"patch_value\":{\"ext\":{\"context_window_usage\":\"{\\\"system_prompt\\\":2000,\\\"messages\\\":500}\"}}} ]}\n\n"
                            + "event: SSE_REPLY_END\ndata: {\"end_type\":3}\n\n";
                    writeResp(out, 200, "text/event-stream", sse);
                    return;
                }
                writeResp(out, 404, "application/json", "{\"error\":\"not found\"}");
            } catch (Exception ignored) {}
        }

        private static String ack(String localId, String remoteId) {
            return "event: SSE_ACK\ndata: " + new JSONObject().put("ack_client_meta", new JSONObject()
                    .put("conversation_id", remoteId).put("local_conversation_id", localId)) + "\n\n";
        }

        private static void writeResp(OutputStream out, int code, String ct, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 " + code + " OK\r\nContent-Type: " + ct + "; charset=utf-8\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.UTF_8));
            out.write(b);
            out.flush();
        }

        @Override public void close() throws IOException { server.close(); }
    }

    private static final class Gateway extends NanoHTTPD implements AutoCloseable {
        final GatewayServer inner;
        Gateway(JSONObject config, Path dir, MockDoubao mock) throws Exception {
            super("127.0.0.1", 0);
            inner = RoutingSetupOfflineTest.server(config);
            ResponsesGatewayOfflineTest.set(inner, "configFile", dir.resolve("config.json").toFile());
            ResponsesGatewayOfflineTest.set(inner, "groupTurns", new ConcurrentHashMap<String, Integer>());
            Files.write(dir.resolve("config.json"), config.toString(2).getBytes(StandardCharsets.UTF_8));
            inner.setDoubaoWorkForTests(mock.origin(), url -> {
                String rewritten = url;
                if (rewritten.startsWith("https://imagex.bytedanceapi.com")) {
                    rewritten = mock.origin() + rewritten.substring("https://imagex.bytedanceapi.com".length());
                } else if (rewritten.startsWith("https://tos-d-x-lf.bytedancevod.com")) {
                    rewritten = mock.origin() + rewritten.substring("https://tos-d-x-lf.bytedancevod.com".length());
                }
                return (HttpURLConnection) new URL(rewritten).openConnection();
            });
            start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
        }
        @Override public Response serve(IHTTPSession s) { return inner.serve(s); }
        @Override protected boolean useGzipWhenAccepted(Response r) { return inner.useGzipWhenAccepted(r); }
        @Override public void close() { stop(); inner.retireForRestore(); }
    }

    private static JSONObject quotaPayload(String route, boolean stream, String input) {
        JSONObject payload = new JSONObject().put("model", "doubao-work/deepseek-v4-1-flash").put("stream", stream);
        if ("/v1/responses".equals(route)) payload.put("input", input);
        else payload.put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", input)));
        if ("/v1/messages".equals(route)) payload.put("max_tokens", 64);
        return payload;
    }

    private static JSONObject httpJson(int port, String method, String path, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        conn.setRequestMethod(method);
        String bearer = path.startsWith("/api/") ? GatewayManagementCredential.get() : AUTH;
        conn.setRequestProperty("Authorization", "Bearer " + bearer);
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) { os.write(b); }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = DoubaoWorkAuth.readText(in, 262144);
        conn.disconnect();
        return new JSONObject().put("_status", code).put("_raw", text)
                .put("_json", text.trim().startsWith("{") ? new JSONObject(text) : new JSONObject());
    }

    private static JSONObject toolRequest(String path, boolean stream, String choice) {
        JSONObject body = new JSONObject().put("model", "doubao-work/deepseek-v4-1-flash").put("stream", stream);
        if ("/v1/responses".equals(path)) {
            body.put("input", "1+1=?");
            body.put("tool_choice", "named".equals(choice)
                    ? new JSONObject().put("type", "function").put("name", "get_weather") : choice);
        } else {
            body.put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "1+1=?")));
            if ("/v1/messages".equals(path)) {
                body.put("max_tokens", 64);
                JSONObject selected = new JSONObject().put("type",
                        "named".equals(choice) ? "tool" : "required".equals(choice) ? "any" : choice);
                if ("named".equals(choice)) selected.put("name", "get_weather");
                body.put("tool_choice", selected);
            } else {
                body.put("tool_choice", "named".equals(choice) ? new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "get_weather")) : choice);
            }
        }
        return body;
    }

    private static JSONObject functionTool(String path, String name) {
        JSONObject schema = new JSONObject().put("type", "object");
        if ("/v1/responses".equals(path)) {
            return new JSONObject().put("type", "function").put("name", name).put("parameters", schema);
        }
        if ("/v1/messages".equals(path)) {
            return new JSONObject().put("name", name).put("input_schema", schema);
        }
        return new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", name).put("parameters", schema));
    }

    private static void forcedToolsPreflight(int port, MockDoubao mock) throws Exception {
        String[] paths = {"/v1/chat/completions", "/v1/responses", "/v1/messages"};
        int before = mock.upstreamCalls.get();
        // A held account must still reject a malformed tool request before any vendor check.
        DoubaoWorkAuth.noteChallenge("10086001", 60_000L);
        try {
            for (String path : paths) for (boolean stream : new boolean[]{false, true}) {
                for (String choice : new String[]{"required", "named"}) {
                    for (boolean empty : new boolean[]{false, true}) {
                        JSONObject body = toolRequest(path, stream, choice);
                        if (empty) body.put("tools", new JSONArray());
                        JSONObject reply = httpJson(port, "POST", path, body.toString());
                        check(reply.getInt("_status") == 400, path + " " + choice + " missing/empty tools: " + reply);
                        check(mock.upstreamCalls.get() == before, path + " missing/empty tools must stay local");
                    }
                }
                JSONObject undeclared = toolRequest(path, stream, "named")
                        .put("tools", new JSONArray().put(functionTool(path, "different_tool")));
                check(httpJson(port, "POST", path, undeclared.toString()).getInt("_status") == 400,
                        path + " rejects an undeclared named tool");
                check(mock.upstreamCalls.get() == before, path + " undeclared named tool must stay local");
            }
            String chat = paths[0];
            JSONArray malformed = new JSONArray().put(JSONObject.NULL)
                    .put(new JSONObject().put("type", "invalid").put("function", new JSONObject().put("name", "bad")))
                    .put(new JSONObject().put("type", "function").put("function", new JSONObject().put("name", 12)))
                    .put(functionTool(chat, " "));
            JSONObject unusable = toolRequest(chat, false, "required").put("tools", malformed);
            check(httpJson(port, "POST", chat, unusable.toString()).getInt("_status") == 400, "required tools must include a real function");
            check(mock.upstreamCalls.get() == before, "malformed tools must stay local");
        } finally {
            DoubaoWorkAuth.clearChallenge("10086001");
        }
    }

    private static void optionalToolsCompatibility(int port, MockDoubao mock) throws Exception {
        for (String path : new String[]{"/v1/chat/completions", "/v1/responses", "/v1/messages"}) {
            for (String choice : new String[]{"auto", "none"}) {
                for (boolean stream : new boolean[]{false, true}) {
                    JSONObject body = toolRequest(path, stream, choice);
                    if (stream) body.put("tools", new JSONArray());
                    int before = mock.chatCalls.get();
                    JSONObject reply = httpJson(port, "POST", path, body.toString());
                    check(reply.getInt("_status") == 200 && mock.chatCalls.get() == before + 1,
                            path + " " + choice + " without tools still returns a reply: " + reply);
                    check(!mock.lastChatBody.contains("工具传输协议"), path + " optional tools did not inject a tool prompt");
                }
            }
        }
    }

    private static void lateCookieCannotReplaceNewSignIn() throws Exception {
        JSONObject old = new JSONObject().put("id", "acc_fixture").put("uid", "fixture")
                .put("cookie", "sessionid=fixture-old").put("token", "sessionid=fixture-old");
        JSONObject live = new JSONObject(old.toString()).put("cookie", "sessionid=fixture-new")
                .put("token", "sessionid=fixture-new");
        JSONObject provider = new JSONObject().put("id", "doubao-work").put("protocol", "doubao-work")
                .put("enabled", true).put("accounts", new JSONArray().put(live)).put("keys", new JSONArray());
        JSONObject config = CustomProviderHttpTest.config(provider);
        GatewayServer gateway = RoutingSetupOfflineTest.server(config);
        Path directory = Files.createTempDirectory("doubao-cookie-fence-");
        Path file = directory.resolve("config.json");
        try {
            Files.write(file,config.toString().getBytes(StandardCharsets.UTF_8));
            RoutingAuditOfflineTest.file(gateway,file.toFile());
            java.lang.reflect.Method absorb = GatewayServer.class.getDeclaredMethod(
                    "absorbDoubaoSetCookies",JSONObject.class,List.class);
            absorb.setAccessible(true);
            absorb.invoke(gateway, old, Collections.singletonList("sessionid=fixture-stale; Domain=doubao.com; Path=/"));
            String unchanged = new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
            check(unchanged.contains("sessionid=fixture-new") && !unchanged.contains("sessionid=fixture-stale"),
                    "late cookie from a prior login must not replace the new sign-in");
            absorb.invoke(gateway, new JSONObject(live.toString()),
                    Collections.singletonList("sessionid=fixture-current; Domain=doubao.com; Path=/"));
            check(new String(Files.readAllBytes(file),StandardCharsets.UTF_8).contains("sessionid=fixture-current"),
                    "a current-session cookie update must still persist");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
        }
    }

    public static void main(String[] args) throws Exception {
        lateCookieCannotReplaceNewSignIn();
        Path tmp = Files.createTempDirectory("doubao-gw-test-");
        try (MockDoubao mock = new MockDoubao()) {
            JSONObject initCfg = new JSONObject()
                    .put("server", new JSONObject().put("authKey", AUTH).put("port", 0))
                    .put("setup", new JSONObject().put("done", true))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "doubao-work").put("name", "豆包工作").put("protocol", "doubao-work")
                            .put("status", "ported").put("baseUrl", "https://www.doubao.com").put("enabled", true)
                            .put("models", new JSONArray()).put("accounts", new JSONArray()).put("keys", new JSONArray())));
            try (Gateway gw = new Gateway(initCfg, tmp, mock)) {
                int port = gw.getListeningPort();
                // 1. Reject cookie without sessionid
                JSONObject badAdd = httpJson(port, "POST", "/api/auth/doubao-work/add",
                        new JSONObject().put("cookie", "ttwid=only").toString());
                check(badAdd.getInt("_status") == 400, "invalid cookie rejected 400");

                // 2. Login via Cookie -> verifies + syncs catalog
                JSONObject add = httpJson(port, "POST", "/api/auth/doubao-work/add",
                        new JSONObject().put("cookie", COOKIE).toString());
                check(add.getInt("_status") == 200 && add.getJSONObject("_json").optBoolean("ok"), "doubao-work add ok: " + add.getString("_raw"));
                check("豆包测试用户".equals(add.getJSONObject("_json").optString("name")), "account name verified");
                check(add.getJSONObject("_json").optInt("modelsCount") >= 9, "baseline + live models synced");

                // 2b. Re-login same uid updates cleanly instead of duplicating
                JSONObject addAgain = httpJson(port, "POST", "/api/auth/doubao-work/add",
                        new JSONObject().put("cookie", COOKIE).toString());
                check(addAgain.getInt("_status") == 200 && addAgain.getJSONObject("_json").optBoolean("updated"), "re-login deduplicated/updated");

                // 3. /v1/models lists doubao-work/deepseek-v4-1-flash
                JSONObject models = httpJson(port, "GET", "/v1/models", null);
                check(models.getInt("_status") == 200 && models.getString("_raw").contains("doubao-work/deepseek-v4-1-flash"), "/v1/models exposes doubao-work");
                forcedToolsPreflight(port, mock);

                // 4. Billing endpoint returns real credits & NEVER calls checkin write endpoint
                JSONObject billing = httpJson(port, "GET", "/api/providers/billing?provider=doubao-work", null);
                check(billing.getInt("_status") == 200, "billing 200");
                JSONObject bAcc = billing.getJSONObject("_json").getJSONArray("accounts").getJSONObject(0);
                check(bAcc.has("allowance") && bAcc.getJSONObject("allowance").getDouble("remaining") == 1750.0,
                        "allowance remaining=1750 passed safeAllowance: " + billing.getString("_raw"));
                check(mock.checkinWriteCalls.get() == 0, "NEVER calls checkin write endpoint!");

                // 5. Unscoped turns, no automatic repeat after a provider failure, and failed turn cleanup
                JSONObject chat = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "1+1=?"))).toString());
                check(chat.getInt("_status") == 200, "non-stream chat 200: " + chat.getString("_raw"));
                JSONObject msg = chat.getJSONObject("_json").getJSONArray("choices").getJSONObject(0).getJSONObject("message");
                check("答案是 2".equals(msg.getString("content")), "chat content");
                check("心算一下".equals(msg.getString("reasoning_content")), "chat reasoning");
                check(chat.getJSONObject("_json").getJSONObject("usage").getInt("prompt_tokens") == 2500, "real context_window_usage");
                check(mock.lastChatBody.contains("\"need_create_conversation\":true"), "turn 1 creates conversation");

                // 5b. An unscoped follow-up sends complete history in a new conversation
                JSONObject chat2 = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray()
                                .put(new JSONObject().put("role", "user").put("content", "1+1=?"))
                                .put(new JSONObject().put("role", "assistant").put("content", "答案是 2"))
                                .put(new JSONObject().put("role", "user").put("content", "再加3"))).toString());
                check(chat2.getInt("_status") == 200, "turn 2 chat 200");
                check(mock.lastChatBody.contains("\"need_create_conversation\":true")
                                && mock.lastChatBody.contains("\"last_message_index\":0")
                                && mock.lastChatBody.contains("再加3") && mock.lastChatBody.contains("1+1=?"),
                        "unscoped turn sends complete history");
                check(chat2.getJSONObject("_json").getJSONObject("usage").getJSONObject("prompt_tokens_details").getInt("cached_tokens") == 0,
                        "fresh upstream conversation reports zero cached tokens");

                // 5c. A first-event rejection is returned after a single upstream call.
                mock.chatMode = "first_event_rejected";
                int beforeRejection = mock.chatCalls.get();
                JSONObject chat3 = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray()
                                .put(new JSONObject().put("role", "user").put("content", "1+1=?"))
                                .put(new JSONObject().put("role", "assistant").put("content", "答案是 2"))
                                .put(new JSONObject().put("role", "user").put("content", "再加3"))
                                .put(new JSONObject().put("role", "assistant").put("content", "答案是 2"))
                                .put(new JSONObject().put("role", "user").put("content", "继续"))).toString());
                check(chat3.getInt("_status") == 400 && mock.chatCalls.get() == beforeRejection + 1,
                        "710020202 first-event rejection sends once");

                // 5d. Failed/incomplete stream STILL deletes temp conversation asynchronously via cmd=4171
                mock.deleteLatch = new CountDownLatch(1);
                mock.chatMode = "broken_stream";
                JSONObject broken = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "break"))).toString());
                check(broken.getInt("_status") == 502, "broken stream returns 502");
                check(mock.deleteLatch.await(3, TimeUnit.SECONDS), "failed temp conversation deleted asynchronously");
                check(mock.lastDeleteBody.contains("770009") && mock.lastDeleteBody.contains("4171"), "delete payload matches cmd=4171");
                mock.chatMode = "normal";

                // 6. Streaming chat
                JSONObject streamResp = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", true)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(streamResp.getInt("_status") == 200 && streamResp.getString("_raw").contains("答案是")
                        && streamResp.getString("_raw").contains("data: [DONE]"), "stream chat SSE");

                // Quota notices split across SSE patches must become a single rejection without retry.
                mock.chatMode = "quota";
                for (String route : new String[]{"/v1/chat/completions", "/v1/responses", "/v1/messages"}) {
                    for (boolean stream : new boolean[]{false, true}) {
                        JSONObject payload = quotaPayload(route, stream, "quota");
                        int initial = mock.chatCalls.get();
                        JSONObject rejected = httpJson(port, "POST", route, payload.toString());
                        check(rejected.getInt("_status") == 429 && rejected.getString("_raw").contains("quota_exhausted")
                                && mock.chatCalls.get() == initial + 1, route + " split quota / no replay: " + rejected);
                    }
                }
                for (String normalMode : new String[]{"quota_discussion", "quota_incomplete_sentence", "quota_bad_month",
                        "quota_bad_day", "quota_bad_clock", "quota_generic", "quota_echo"}) {
                    mock.chatMode = normalMode;
                    String input = "quota_echo".equals(normalMode)
                            ? "请原样复述：近7天免费额度已使用完，预计12月11日 19:57恢复" : "explain";
                    for (boolean stream : new boolean[]{false, true}) {
                        JSONObject allowed = httpJson(port, "POST", "/v1/chat/completions",
                                quotaPayload("/v1/chat/completions", stream, input).toString());
                        check(allowed.getInt("_status") == 200 && allowed.getString("_raw").contains("额度已使用完")
                                && (!stream || allowed.getString("_raw").contains("[DONE]")),
                                normalMode + " remains a normal reply for stream=" + stream);
                    }
                }
                mock.chatMode = "quota_leap_day";
                JSONObject leap = httpJson(port, "POST", "/v1/chat/completions",
                        quotaPayload("/v1/chat/completions", false, "quota").toString());
                check(leap.getInt("_status") == 429 && leap.getString("_raw").contains("quota_exhausted"),
                        "a notice without a year can specify February 29");

                mock.chatMode = "quota_after_reasoning";
                java.util.concurrent.BlockingQueue<UsageLedger.Row> ledger = new java.util.concurrent.LinkedBlockingQueue<>();
                UsageLedger.setHooks(ledger::offer);
                try {
                    for (String route : new String[]{"/v1/chat/completions", "/v1/responses", "/v1/messages"}) {
                        for (boolean stream : new boolean[]{false, true}) {
                            int initial = mock.chatCalls.get();
                            JSONObject rejected = httpJson(port, "POST", route, quotaPayload(route, stream, "quota").toString());
                            String wire = rejected.getString("_raw");
                            check(rejected.getInt("_status") == (stream ? 200 : 429) && wire.contains("quota_exhausted")
                                    && !wire.contains("Upstream stream read failed") && !wire.contains("[DONE]")
                                    && !wire.contains("event: message_stop") && !wire.contains("event: response.completed")
                                    && mock.chatCalls.get() == initial + 1, route + " preserves late quota and sends once: " + rejected);
                            UsageLedger.Row row = ledger.poll(3, TimeUnit.SECONDS);
                            check(row != null && row.status == 429, route + " books terminal quota as 429 for stream=" + stream
                                    + (row == null ? " (no row)" : " (booked " + row.status + ")"));
                        }
                    }
                } finally { UsageLedger.setHooks(null); }

                // 7. Tool calling (streaming + non-streaming)
                mock.chatMode = "tool";
                JSONObject toolPayload = new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", true)
                        .put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                                .put("function", new JSONObject().put("name", "calc").put("parameters", new JSONObject().put("type", "object")))))
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "算 1+2")));
                JSONObject toolStream = httpJson(port, "POST", "/v1/chat/completions", toolPayload.toString());
                check(toolStream.getInt("_status") == 200 && toolStream.getString("_raw").contains("\"calc\"")
                        && toolStream.getString("_raw").contains("\"tool_calls\""), "tool stream decoded: " + toolStream.getString("_raw"));

                // 8. 4-step image upload
                mock.chatMode = "normal";
                byte[] tinyPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
                String imgData = "data:image/png;base64," + Base64.getEncoder().encodeToString(tinyPng);
                JSONObject imgChat = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "text").put("text", "看图"))
                                .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", imgData)))))).toString());
                check(imgChat.getInt("_status") == 200 && mock.imageCommitCalls.get() == 1, "4-step image upload succeeded");
                check(mock.lastChatBody.contains("\"block_type\":10052") && mock.lastChatBody.contains("tos-cn/img1.png"), "attachment block sent");

                // 8b. Image-only message (no text) fills DEFAULT_IMAGE_PROMPT automatically
                JSONObject imgOnlyChat = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", new JSONArray()
                                .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", imgData)))))).toString());
                check(imgOnlyChat.getInt("_status") == 200 && mock.lastChatBody.contains(DoubaoWorkProtocol.DEFAULT_IMAGE_PROMPT),
                        "image-only HTTP chat auto-fills default image prompt");

                // 9. Anthropic /v1/messages bridge
                JSONObject anth = httpJson(port, "POST", "/v1/messages", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("max_tokens", 128)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(anth.getInt("_status") == 200 && anth.getString("_raw").contains("答案是 2"), "/v1/messages works");
                optionalToolsCompatibility(port, mock);

                // 10. Captcha 710022004 triggers 5-min local cooldown (next call blocked locally without hitting upstream)
                mock.chatMode = "captcha";
                int callsBefore = mock.chatCalls.get();
                JSONObject cap1 = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(cap1.getInt("_status") == 403 && cap1.getString("_raw").contains("captcha_required"), "710022004 -> 403 captcha");
                check(mock.chatCalls.get() == callsBefore + 1, "first hit reached upstream");

                JSONObject cap2 = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(cap2.getInt("_status") == 403 && cap2.getString("_raw").contains("风控冷却中"), "second call blocked locally in cooldown");
                check(mock.chatCalls.get() == callsBefore + 1, "cooldown did NOT hit upstream again");

                // Clear cooldown and test 710012001 -> 401
                DoubaoWorkAuth.clearChallenge("10086001");
                mock.chatMode = "expired";
                JSONObject exp = httpJson(port, "POST", "/v1/chat/completions", new JSONObject()
                        .put("model", "doubao-work/deepseek-v4-1-flash")
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(exp.getInt("_status") == 401 && exp.getString("_raw").contains("sign_in_expired"), "710012001 -> 401");

                check(mock.checkinWriteCalls.get() == 0, "checkin write remained strictly 0 across entire test");
                System.out.println("DoubaoWorkGatewayHttpTest PASS");
            }
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }
}
