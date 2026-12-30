package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 第二批借鉴（P1-1 / P1-2 / P2）综合验证与防退化回归：
 *  1) ContextLimitRetry：replyLeft 解析、Guard 上限/thinking 联动约束、仅重放一次、余量不足时保留原 400；
 *  2) CopilotOpaqueStore：GitHub Copilot 流式/非流式 reasoning_opaque 提取与落盘，跨重启及 Gemini 4 同族共享，
 *     以及客户端自传保留、跨模型/跨账号/非 Copilot 零误注入；
 *  3) P2 兼容补丁：400/422 invalid_model 故障切换、聊天组过滤 WorkBuddy 图像/视频模型但直连仍本地 400、
 *     Anthropic 内联 system 拒绝折叠及非 Anthropic 客户端 prefill 自动续接与防误改约束。
 */
public final class Batch2CompatibilityAndRetryHttpTest {
    private static int checks;

    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private interface UpstreamHandler {
        void handle(Socket client, String requestLine, String headers, String body) throws Exception;
    }

    private static final class LoopbackHttp implements AutoCloseable {
        final ServerSocket socket;
        final Thread thread;
        final UpstreamHandler handler;
        volatile Throwable error;

        LoopbackHttp(UpstreamHandler handler) throws Exception {
            this.handler = handler;
            this.socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.socket.setSoTimeout(500);
            this.thread = new Thread(this::serve, "batch2-loopback");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() { return socket.getLocalPort(); }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    client.setSoTimeout(10000);
                    InputStream in = client.getInputStream();
                    ByteArrayOutputStream hBuf = new ByteArrayOutputStream();
                    int state = 0, b;
                    while (state < 4 && (b = in.read()) != -1) {
                        hBuf.write(b);
                        if (b == '\r' && (state == 0 || state == 2)) state++;
                        else if (b == '\n' && (state == 1 || state == 3)) state++;
                        else state = (b == '\r') ? 1 : 0;
                    }
                    String headers = hBuf.toString("UTF-8");
                    if (headers.isEmpty()) continue;
                    String[] lines = headers.split("\r\n");
                    String requestLine = lines.length > 0 ? lines[0] : "";
                    int len = 0;
                    for (String line : lines) {
                        int col = line.indexOf(':');
                        if (col > 0 && "content-length".equalsIgnoreCase(line.substring(0, col).trim())) {
                            len = Integer.parseInt(line.substring(col + 1).trim());
                        }
                    }
                    byte[] bodyBytes = new byte[len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(bodyBytes, off, len - off);
                        if (n < 0) break;
                        off += n;
                    }
                    handler.handle(client, requestLine, headers, new String(bodyBytes, 0, off, StandardCharsets.UTF_8));
                } catch (IOException timeoutOrClosed) {
                    // 正常等待或关闭
                } catch (Throwable t) {
                    error = t;
                }
            }
        }

        @Override
        public void close() throws Exception {
            socket.close();
            thread.join(2000);
            if (error != null) throw new AssertionError("Loopback handler failed", error);
        }
    }

    private static void writeHttp(Socket client, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(status == 200 ? " OK" : " Error").append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(bytes.length).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        OutputStream out = client.getOutputStream();
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static void verifyReplyLeftUnitsAndBounds() {
        check(ContextLimitRetry.replyLeft(
                "This model's maximum context length is 1000000 tokens. However, you requested 1100000 tokens (706784 in the messages, 393216 in the completion).")
                == 293216, "OpenAI/DeepSeek replyLeft");
        check(ContextLimitRetry.replyLeft(
                "This model's maximum context length is 32768 tokens. However, you requested 32000 output tokens and your prompt contains at least 769 input tokens, for a total of at least 32769 tokens.")
                == 31999, "vLLM replyLeft");
        check(ContextLimitRetry.replyLeft(
                "This endpoint's maximum context length is 1048576 tokens. However, you requested about 1050086 tokens (101187 of text input, 5181 of tool input, 943718 in the output).")
                == 942208, "OpenRouter text+tool replyLeft");
        check(ContextLimitRetry.replyLeft(
                "This endpoint's maximum context length is 200000 tokens. However, you requested about 210000 tokens (10000 of text input, 4000 of image input, 196000 in the output).")
                == 186000, "OpenRouter image+text replyLeft");
        check(ContextLimitRetry.replyLeft(
                "input length and `max_tokens` exceed context limit: 970000 + 64000 > 1000000, decrease input length or `max_tokens` and try again")
                == 30000, "Anthropic input+max_tokens replyLeft");
        check(ContextLimitRetry.replyLeft(
                "This model's maximum context length is 131072 tokens. However, you requested 140000 tokens (140000 in the messages, 0 in the completion).")
                == 0, "Prompt overflow leaves 0");
        check(ContextLimitRetry.replyLeft("Invalid max_tokens value, the valid range of max_tokens is [1, 8192]")
                == 0, "Range error is not context window remainder");

        // Guard 边界检查：禁止突破 guard.maxOutputTokens，且余量不足 8192 不重试
        ContextGuard.Config guard = new ContextGuard.Config();
        guard.enabled = true;
        guard.maxOutputTokens = 16000;
        JSONObject req = new JSONObject().put("max_tokens", 32000)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        JSONObject cappedByGuard = ContextLimitRetry.capChatPayload(req,
                "This model's maximum context length is 1000000 tokens. However, you requested 1100000 tokens (706784 in the messages, 393216 in the completion).",
                guard);
        check(cappedByGuard != null && cappedByGuard.getInt("max_tokens") == 16000,
                "capChatPayload respects ContextGuard maxOutputTokens ceiling");

        JSONObject alreadyAtGuard = new JSONObject().put("max_tokens", 16000)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        check(ContextLimitRetry.capChatPayload(alreadyAtGuard,
                "maximum context length is 1000000 tokens. However, you requested 1100000 tokens (706784 in the messages, 393216 in the completion).",
                guard) == null, "never retry when current limit already <= targetCap");

        check(ContextLimitRetry.capChatPayload(req,
                "maximum context length is 1000000 tokens. However, you requested 1100000 tokens (996000 in the messages, 393216 in the completion).",
                null) == null, "room < 8192 refuses to retry");

        // Anthropic thinking.budget_tokens 联动收紧与超小限额移除
        JSONObject anthThinking = new JSONObject()
                .put("max_tokens", 64000)
                .put("thinking", new JSONObject().put("type", "enabled").put("budget_tokens", 50000))
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        JSONObject anthCapped = ContextLimitRetry.capAnthropicPayload(anthThinking,
                "input length and max_tokens exceed context limit: 970000 + 64000 > 1000000", null);
        check(anthCapped != null && anthCapped.getInt("max_tokens") == 30000
                        && anthCapped.getJSONObject("thinking").getInt("budget_tokens") == 29999,
                "Anthropic cap clamps thinking.budget_tokens to targetCap-1");

        ContextGuard.Config tinyGuard = new ContextGuard.Config();
        tinyGuard.enabled = true;
        tinyGuard.maxOutputTokens = 1000;
        JSONObject anthRemovedThinking = ContextLimitRetry.capAnthropicPayload(anthThinking,
                "input length and max_tokens exceed context limit: 970000 + 64000 > 1000000", tinyGuard);
        check(anthRemovedThinking != null && anthRemovedThinking.getInt("max_tokens") == 1000
                        && !anthRemovedThinking.has("thinking"),
                "Anthropic cap <= 1024 removes thinking to keep valid compatibility");
    }

    private static void verifyHttpReplyLeftLoopback() throws Exception {
        final int[] promptTokens = new int[]{706784};
        final int window = 1000000;
        final java.util.concurrent.atomic.AtomicBoolean truncatedError = new java.util.concurrent.atomic.AtomicBoolean();
        final List<Integer> askedChat = Collections.synchronizedList(new ArrayList<Integer>());
        final List<Integer> askedAnth = Collections.synchronizedList(new ArrayList<Integer>());

        try (LoopbackHttp upstream = new LoopbackHttp((client, line, headers, body) -> {
            JSONObject req = new JSONObject(body);
            if (line.contains("/messages")) {
                int maxTok = req.optInt("max_tokens", 0);
                askedAnth.add(maxTok);
                if (promptTokens[0] + maxTok > window) {
                    writeHttp(client, 400, "application/json",
                            new JSONObject().put("type", "error").put("error", new JSONObject()
                                    .put("type", "invalid_request_error")
                                    .put("message", "input length and max_tokens exceed context limit: "
                                            + promptTokens[0] + " + " + maxTok + " > " + window)).toString());
                    return;
                }
                writeHttp(client, 200, "application/json",
                        new JSONObject().put("id", "msg_1").put("type", "message").put("role", "assistant")
                                .put("stop_reason", "end_turn")
                                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", "anth-ok")))
                                .toString());
                return;
            }
            int ask = req.has("max_completion_tokens") ? req.optInt("max_completion_tokens", -1) : req.optInt("max_tokens", -1);
            askedChat.add(ask);
            if (ask < 0 || promptTokens[0] + ask > window) {
                String error = new JSONObject().put("error", new JSONObject()
                        .put("message", "This model's maximum context length is " + window
                                + " tokens. However, you requested " + (promptTokens[0] + Math.max(0, ask))
                                + " tokens (" + promptTokens[0] + " in the messages, " + Math.max(0, ask) + " in the completion)."))
                        .toString();
                if (truncatedError.get()) {
                    byte[] data = error.getBytes(StandardCharsets.UTF_8);
                    String header = "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: "
                            + (data.length + 4) + "\r\nConnection: close\r\n\r\n";
                    OutputStream output = client.getOutputStream();
                    output.write(header.getBytes(StandardCharsets.UTF_8));
                    output.write(data);
                    output.flush();
                } else {
                    writeHttp(client, 400, "application/json", error);
                }
                return;
            }
            if (req.optBoolean("stream", false)) {
                byte[] sse = ("data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n"
                        + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                String h = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: " + sse.length + "\r\nConnection: close\r\n\r\n";
                OutputStream os = client.getOutputStream();
                os.write(h.getBytes(StandardCharsets.UTF_8));
                os.write(sse);
                os.flush();
                return;
            }
            writeHttp(client, 200, "application/json",
                    "{\"id\":\"c1\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"chat-ok\"},\"finish_reason\":\"stop\"}]}");
        })) {
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray()
                            .put(new JSONObject().put("id", "ds").put("protocol", "openai")
                                    .put("baseUrl", "http://127.0.0.1:" + upstream.port() + "/v1")
                                    .put("keys", new JSONArray().put("k-ds"))
                                    .put("models", new JSONArray().put("ds-chat")))
                            .put(new JSONObject().put("id", "anthup").put("protocol", "anthropic")
                                    .put("baseUrl", "http://127.0.0.1:" + upstream.port() + "/v1")
                                    .put("keys", new JSONArray().put("k-anth"))
                                    .put("models", new JSONArray().put("claude-up"))));

            GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
            try {
                // 1. Chat (max_completion_tokens) 超出窗口，单次退让为 293216 成功
                NanoHTTPD.Response r1 = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "ds/ds-chat").put("stream", true).put("max_completion_tokens", 393216)
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(r1.getStatus().getRequestStatus() == 200, "Chat replyLeft retry returns 200: " + r1.getStatus().getRequestStatus());
                String b1 = Audit53RegressionTest.body(r1);
                check(b1.contains("ok") && "[393216, 293216]".equals(askedChat.toString()),
                        "Chat asked twice with lowered limit: " + askedChat + " body=" + b1);
                askedChat.clear();

                // 2. Responses -> Chat 转换也受益于单次退让
                NanoHTTPD.Response r2 = Audit53RegressionTest.request(gw, "/v1/responses", "POST",
                        new JSONObject().put("model", "ds/ds-chat").put("max_output_tokens", 393216).put("input", "hi").toString());
                check(r2.getStatus().getRequestStatus() == 200, "Responses->Chat replyLeft retry returns 200: " + r2.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r2);
                check("[393216, 293216]".equals(askedChat.toString()),
                        "Responses->Chat asked with capped completion limit: " + askedChat);
                askedChat.clear();

                // 3. Anthropic 直传：thinking.budget_tokens 与 max_tokens 同步收敛并一次重放通过
                promptTokens[0] = 970000;
                NanoHTTPD.Response r3 = Audit53RegressionTest.request(gw, "/v1/messages", "POST",
                        new JSONObject().put("model", "anthup/claude-up").put("max_tokens", 64000)
                                .put("thinking", new JSONObject().put("type", "enabled").put("budget_tokens", 48000))
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(r3.getStatus().getRequestStatus() == 200, "Anthropic replyLeft retry returns 200: " + r3.getStatus().getRequestStatus());
                Audit53RegressionTest.body(r3);
                check("[64000, 30000]".equals(askedAnth.toString()),
                        "Anthropic asked twice with 30000 cap: " + askedAnth);
                askedAnth.clear();

                // 4. 负向对照：窗口只剩 4000 (< 8192)，绝不重放，原样 400 返给客户端触发压缩
                promptTokens[0] = 996000;
                NanoHTTPD.Response r4 = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "ds/ds-chat").put("max_tokens", 393216)
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(r4.getStatus().getRequestStatus() == 400, "Too small remainder preserves 400: " + r4.getStatus().getRequestStatus());
                String b4 = Audit53RegressionTest.body(r4);
                check(b4.contains("maximum context length") && "[393216]".equals(askedChat.toString()),
                        "Too small remainder sent once only: " + askedChat);
                askedChat.clear();
                promptTokens[0] = 706784;
                truncatedError.set(true);
                NanoHTTPD.Response r5 = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "ds/ds-chat").put("max_tokens", 393216)
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
                check(r5.getStatus().getRequestStatus() == 400 && Audit53RegressionTest.body(r5).contains("truncated")
                        && "[393216]".equals(askedChat.toString()),
                        "A parseable JSON prefix of an incomplete rejection never authorizes a second send");
            } finally {
                gw.stop();
            }
        }
    }

    private static HttpURLConnection copilotMockConnection(
            String url, final List<String> sentBodies, final boolean[] secondTurnResult) throws IOException {
        return new HttpURLConnection(new URL(url)) {
            final ByteArrayOutputStream reqOut = new ByteArrayOutputStream();
            JSONObject parsedReq;

            @Override public void connect() { }
            @Override public void disconnect() { }
            @Override public boolean usingProxy() { return false; }
            @Override public OutputStream getOutputStream() { return reqOut; }

            private void ensureParsed() {
                if (parsedReq == null) {
                    String s = new String(reqOut.toByteArray(), StandardCharsets.UTF_8);
                    sentBodies.add(s);
                    parsedReq = new JSONObject(s);
                }
            }

            @Override public int getResponseCode() {
                ensureParsed();
                return 200;
            }

            @Override public String getContentType() {
                ensureParsed();
                return parsedReq.optBoolean("stream", false) ? "text/event-stream" : "application/json";
            }

            @Override public InputStream getInputStream() {
                ensureParsed();
                boolean stream = parsedReq.optBoolean("stream", false);
                String model = parsedReq.optString("model", "gemini-4-hydrogen");
                String raw = parsedReq.toString();
                boolean second = raw.contains("\"tool\"") || raw.contains("\"tool_call_id\"");
                if (second) secondTurnResult[0] = true;
                String seal = "SYNTHETIC_OPAQUE_SEAL_B64_TEST";
                if (!stream) {
                    String resp = second
                            ? "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"Sunny in both.\"}}],\"id\":\"h2\",\"model\":\"" + model + "\"}"
                            : "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"reasoning_opaque\":\"" + seal + "\",\"tool_calls\":[{\"id\":\"call_alpha\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}},{\"id\":\"call_beta\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Tokyo\\\"}\"}}]}}],\"id\":\"h1\",\"model\":\"" + model + "\"}";
                    return new ByteArrayInputStream(resp.getBytes(StandardCharsets.UTF_8));
                }
                String sse = second
                        ? "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Sunny in both.\"}}],\"id\":\"h2\",\"model\":\"" + model + "\"}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"delta\":{}}],\"id\":\"h2\",\"model\":\"" + model + "\"}\n\n"
                        + "data: [DONE]\n\n"
                        : "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null,\"reasoning_opaque\":\"" + seal + "\",\"tool_calls\":[{\"index\":0,\"id\":\"call_alpha\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}]}}],\"id\":\"h1\",\"model\":\"" + model + "\"}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"index\":1,\"id\":\"call_beta\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"Tokyo\\\"}\"}}]}}],\"id\":\"h1\",\"model\":\"" + model + "\"}\n\n"
                        + "data: {\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"delta\":{}}],\"id\":\"h1\",\"model\":\"" + model + "\"}\n\n"
                        + "data: [DONE]\n\n";
                return new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8));
            }

            @Override public InputStream getErrorStream() { return null; }
        };
    }

    private static String opaqueOnAssistantToolTurn(String bodyJson) {
        JSONArray msgs = new JSONObject(bodyJson).optJSONArray("messages");
        for (int i = 0; msgs != null && i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m != null && "assistant".equals(m.optString("role")) && m.optJSONArray("tool_calls") != null) {
                return m.optString("reasoning_opaque", "");
            }
        }
        return "";
    }

    private static JSONObject secondTurnChatReq(String model, String ownOpaque, boolean stream) {
        JSONObject assistant = new JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                .put("tool_calls", new JSONArray()
                        .put(new JSONObject().put("id", "call_alpha").put("type", "function")
                                .put("function", new JSONObject().put("name", "get_weather").put("arguments", "{\"city\":\"Paris\"}")))
                        .put(new JSONObject().put("id", "call_beta").put("type", "function")
                                .put("function", new JSONObject().put("name", "get_weather").put("arguments", "{\"city\":\"Tokyo\"}"))));
        if (ownOpaque != null) assistant.put("reasoning_opaque", ownOpaque);
        return new JSONObject().put("model", model).put("stream", stream)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "weather?"))
                        .put(assistant)
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_alpha").put("content", "sunny"))
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_beta").put("content", "sunny")));
    }

    private static NanoHTTPD.Response copilotRequest(GatewayServer gateway, String path, String method, String body) throws Exception {
        return copilotRequest(gateway, path, method, body, "audit-conversation");
    }

    private static NanoHTTPD.Response copilotRequest(GatewayServer gateway, String path, String method, String body, String conversation) throws Exception {
        NanoHTTPD.IHTTPSession request = Audit53RegressionTest.session(path, method, body, "127.0.0.1", Collections.emptyMap());
        request.getHeaders().put("authorization", "Bearer SYNTHETIC_AUTH");
        request.getHeaders().put("x-session-id", conversation);
        return gateway.serve(request);
    }

    private static void verifyCopilotOpaqueEndToEnd(Path tempDir) throws Exception {
        long futureExp = System.currentTimeMillis() + 3600_000L;
        for (boolean stream : new boolean[]{false, true}) {
            Path subDir = Files.createDirectories(tempDir.resolve("copilot-" + (stream ? "stream" : "whole")));
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "github-copilot").put("protocol", "copilot")
                            .put("baseUrl", "https://api.githubcopilot.com")
                            .put("models", new JSONArray().put("gemini-4-hydrogen").put("gemini-4-carbon").put("gpt-4o"))
                            .put("accounts", new JSONArray()
                                    .put(new JSONObject().put("id", "acc-1").put("login", "alice").put("enabled", true)
                                            .put("access", "ghu_tok_1").put("token", "ghu_tok_1").put("refresh", "gho_ref_1").put("expires", futureExp)))));

            final List<String> sent = Collections.synchronizedList(new ArrayList<String>());
            final boolean[] sawSecond = new boolean[1];
            GatewayServer gw1 = RoutingSetupOfflineTest.server(cfg);
            RoutingAuditOfflineTest.file(gw1, subDir.resolve("config.json").toFile());
            gw1.setVendorConnectionsForTests(u -> copilotMockConnection(u, sent, sawSecond));
            try {
                NanoHTTPD.Response first = copilotRequest(gw1, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "github-copilot/gemini-4-hydrogen").put("stream", stream)
                                .put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                                        .put("function", new JSONObject().put("name", "get_weather")
                                                .put("parameters", new JSONObject().put("type", "object")))))
                                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "weather?"))).toString());
                check(first.getStatus().getRequestStatus() == 200, "Copilot turn 1 200 stream=" + stream);
                String firstOut = Audit53RegressionTest.body(first);
                check(firstOut.contains("call_alpha"), "Turn 1 returns tool call id stream=" + stream);
            } finally {
                gw1.stop();
            }

            // 模拟进程重启：新建 GatewayServer 指向同一配置目录，验证磁盘持久化与跨 Gemini 4 同族共享
            GatewayServer gw2 = RoutingSetupOfflineTest.server(cfg);
            RoutingAuditOfflineTest.file(gw2, subDir.resolve("config.json").toFile());
            gw2.setVendorConnectionsForTests(u -> copilotMockConnection(u, sent, sawSecond));
            try {
                NanoHTTPD.Response second = copilotRequest(gw2, "/v1/chat/completions", "POST",
                        secondTurnChatReq("github-copilot/gemini-4-carbon", null, stream).toString());
                check(second.getStatus().getRequestStatus() == 200, "Copilot turn 2 200 stream=" + stream);
                Audit53RegressionTest.body(second);
                check("SYNTHETIC_OPAQUE_SEAL_B64_TEST".equals(opaqueOnAssistantToolTurn(sent.get(sent.size() - 1))),
                        "Restored reasoning_opaque across restart & gemini-4 tier stream=" + stream);
                for (String different : new String[]{"different-conversation", ""}) {
                    Audit53RegressionTest.body(copilotRequest(gw2, "/v1/chat/completions", "POST",
                            secondTurnChatReq("github-copilot/gemini-4-carbon", null, stream).toString(), different));
                    check(opaqueOnAssistantToolTurn(sent.get(sent.size() - 1)).isEmpty(),
                            "Separate or unscoped client conversation cannot use this stored seal");
                }

                // 负向边界 1：客户端自带 reasoning_opaque 时绝不覆盖
                Audit53RegressionTest.body(copilotRequest(gw2, "/v1/chat/completions", "POST",
                        secondTurnChatReq("github-copilot/gemini-4-hydrogen", "client-provided-opaque", stream).toString()));
                check("client-provided-opaque".equals(opaqueOnAssistantToolTurn(sent.get(sent.size() - 1))),
                        "Client own reasoning_opaque preserved stream=" + stream);

                // 负向边界 2：非 Gemini 4 模型（gpt-4o）不得拿到 Gemini 4 的 opaque
                Audit53RegressionTest.body(copilotRequest(gw2, "/v1/chat/completions", "POST",
                        secondTurnChatReq("github-copilot/gpt-4o", null, stream).toString()));
                check("".equals(opaqueOnAssistantToolTurn(sent.get(sent.size() - 1))),
                        "Different model gpt-4o never receives gemini-4 opaque stream=" + stream);
            } finally {
                gw2.stop();
            }

            // 负向边界 3：切换 Copilot 账号不得串用原账号 opaque
            JSONObject cfgOtherAcc = new JSONObject(cfg.toString());
            cfgOtherAcc.getJSONArray("providers").getJSONObject(0).put("accounts", new JSONArray()
                    .put(new JSONObject().put("id", "acc-2").put("login", "bob").put("enabled", true)
                            .put("access", "ghu_tok_2").put("token", "ghu_tok_2").put("refresh", "gho_ref_2").put("expires", futureExp)));
            GatewayServer gw3 = RoutingSetupOfflineTest.server(cfgOtherAcc);
            RoutingAuditOfflineTest.file(gw3, subDir.resolve("config.json").toFile());
            gw3.setVendorConnectionsForTests(u -> copilotMockConnection(u, sent, sawSecond));
            try {
                NanoHTTPD.Response rOther = copilotRequest(gw3, "/v1/chat/completions", "POST",
                        secondTurnChatReq("github-copilot/gemini-4-hydrogen", null, stream).toString());
                String rOtherBody = Audit53RegressionTest.body(rOther);
                String actualOtherOpaque = opaqueOnAssistantToolTurn(sent.get(sent.size() - 1));
                String opaqueJson = Files.exists(subDir.resolve("copilot-opaque.json"))
                        ? new String(Files.readAllBytes(subDir.resolve("copilot-opaque.json")), StandardCharsets.UTF_8) : "<none>";
                check(rOther.getStatus().getRequestStatus() == 200 && "".equals(actualOtherOpaque),
                        "Different Copilot account never receives acc-1 opaque stream=" + stream
                                + " status=" + rOther.getStatus().getRequestStatus()
                                + " actualOpaque=" + actualOtherOpaque
                                + " sentCount=" + sent.size()
                                + " disk=" + opaqueJson
                                + " req=" + sent.get(sent.size() - 1));
            } finally {
                gw3.stop();
            }
        }

        // /v1/messages -> github-copilot 同样能采集并回填 reasoning_opaque；且非 Copilot 提供商绝不受影响
        Path anthDir = Files.createDirectories(tempDir.resolve("copilot-anth"));
        JSONObject mixedCfg = new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("providers", new JSONArray()
                        .put(new JSONObject().put("id", "github-copilot").put("protocol", "copilot")
                                .put("baseUrl", "https://api.githubcopilot.com")
                                .put("models", new JSONArray().put("gemini-4-hydrogen"))
                                .put("accounts", new JSONArray()
                                        .put(new JSONObject().put("id", "acc-m").put("enabled", true)
                                                .put("access", "ghu_tok_m").put("token", "ghu_tok_m").put("refresh", "gho_ref_m").put("expires", futureExp))))
                        .put(new JSONObject().put("id", "plainoa").put("protocol", "openai")
                                .put("baseUrl", "https://plainoa.example.invalid/v1")
                                .put("keys", new JSONArray().put("pk-1"))
                                .put("models", new JSONArray().put("gemini-4-hydrogen"))));
        final List<String> anthSent = Collections.synchronizedList(new ArrayList<String>());
        final boolean[] sawSecond = new boolean[1];
        GatewayServer gwAnth = RoutingSetupOfflineTest.server(mixedCfg);
        RoutingAuditOfflineTest.file(gwAnth, anthDir.resolve("config.json").toFile());
        gwAnth.setVendorConnectionsForTests(u -> copilotMockConnection(u, anthSent, sawSecond));
        try {
            NanoHTTPD.Response t1 = copilotRequest(gwAnth, "/v1/messages", "POST",
                    new JSONObject().put("model", "github-copilot/gemini-4-hydrogen").put("max_tokens", 256).put("stream", true)
                            .put("tools", new JSONArray().put(new JSONObject().put("name", "get_weather")
                                    .put("input_schema", new JSONObject().put("type", "object"))))
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "weather?"))).toString());
            check(t1.getStatus().getRequestStatus() == 200, "Messages->Copilot turn 1 200");
            Audit53RegressionTest.body(t1);

            NanoHTTPD.Response t2 = copilotRequest(gwAnth, "/v1/messages", "POST",
                    new JSONObject().put("model", "github-copilot/gemini-4-hydrogen").put("max_tokens", 256).put("stream", true)
                            .put("tools", new JSONArray().put(new JSONObject().put("name", "get_weather")
                                    .put("input_schema", new JSONObject().put("type", "object"))))
                            .put("messages", new JSONArray()
                                    .put(new JSONObject().put("role", "user").put("content", "weather?"))
                                    .put(new JSONObject().put("role", "assistant").put("content", new JSONArray()
                                            .put(new JSONObject().put("type", "tool_use").put("id", "call_alpha")
                                                    .put("name", "get_weather").put("input", new JSONObject().put("city", "Paris")))))
                                    .put(new JSONObject().put("role", "user").put("content", new JSONArray()
                                            .put(new JSONObject().put("type", "tool_result").put("tool_use_id", "call_alpha").put("content", "sunny"))))).toString());
            check(t2.getStatus().getRequestStatus() == 200, "Messages->Copilot turn 2 200");
            Audit53RegressionTest.body(t2);
            check("SYNTHETIC_OPAQUE_SEAL_B64_TEST".equals(opaqueOnAssistantToolTurn(anthSent.get(anthSent.size() - 1))),
                    "Messages->Copilot restores opaque");

            // 非 Copilot 提供商（plainoa）相同 call_alpha 不注入任何 reasoning_opaque
            Audit53RegressionTest.body(copilotRequest(gwAnth, "/v1/chat/completions", "POST",
                    secondTurnChatReq("plainoa/gemini-4-hydrogen", null, false).toString()));
            check("".equals(opaqueOnAssistantToolTurn(anthSent.get(anthSent.size() - 1))),
                    "Non-Copilot provider never receives Copilot opaque");
        } finally {
            gwAnth.stop();
        }

        // 单元测试：1) SSE 中后续帧带更新的 reasoning_opaque 时覆盖旧值且仅在 EOF/close 时落盘一次；2) 总字节预算淘汰防止突破 8 MiB 重载上限
        java.io.File sseOpaqueFile = tempDir.resolve("copilot-opaque-sse-unit.json").toFile();
        CopilotOpaqueStore sseStore = new CopilotOpaqueStore(sseOpaqueFile);
        String multiSealSse =
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_opaque\":\"SEAL_V1\",\"tool_calls\":[{\"index\":0,\"id\":\"call_u1\"}]}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_opaque\":\"SEAL_V2\",\"tool_calls\":[{\"index\":1,\"id\":\"call_u2\"}]}}]}\n\n"
                + "data: [DONE]\n\n";
        java.io.InputStream tapped = sseStore.tapSseStream(
                new java.io.ByteArrayInputStream(multiSealSse.getBytes(StandardCharsets.UTF_8)),
                "acc-unit", "gemini-4-hydrogen");
        byte[] firstChunk = new byte[128];
        int firstRead = tapped.read(firstChunk);
        check(firstRead > 0 && !sseOpaqueFile.exists(),
                "tapSseStream avoids synchronous disk writes mid-stream before EOF/close");
        byte[] drain = new byte[512];
        while (tapped.read(drain) >= 0) { /* drain to EOF */ }
        tapped.close();
        check(sseOpaqueFile.exists(), "tapSseStream persisted once on EOF/close");
        CopilotOpaqueStore reloaded = new CopilotOpaqueStore(sseOpaqueFile);
        check("SEAL_V2".equals(reloaded.get("acc-unit", "gemini-4-carbon", "call_u1"))
                        && "SEAL_V2".equals(reloaded.get("acc-unit", "gemini-4-carbon", "call_u2")),
                "Later reasoning_opaque in SSE stream updated both earlier and later tool_call ids");

        java.io.File budgetFile = tempDir.resolve("copilot-opaque-budget.json").toFile();
        CopilotOpaqueStore budgetStore = new CopilotOpaqueStore(budgetFile);
        char[] bigChars = new char[900 * 1024];
        java.util.Arrays.fill(bigChars, 'S');
        String bigSeal = new String(bigChars);
        for (int i = 0; i < 8; i++) {
            budgetStore.putInMemory("acc-budget", "gemini-4-hydrogen", "call_b" + i, bigSeal + i);
        }
        budgetStore.flush();
        check(budgetFile.length() < CopilotOpaqueStore.MAX_LOAD_BYTES,
                "Byte budget keeps persisted opaque store below 8 MiB reload cap: " + budgetFile.length());
        CopilotOpaqueStore budgetReloaded = new CopilotOpaqueStore(budgetFile);
        check(budgetReloaded.get("acc-budget", "gemini-4-hydrogen", "call_b0") == null
                        && (bigSeal + 7).equals(budgetReloaded.get("acc-budget", "gemini-4-hydrogen", "call_b7")),
                "Budget eviction dropped oldest seals while preserving newest across restart");

        // LRU 512 上限纯单测
        CopilotOpaqueStore lru = new CopilotOpaqueStore(null);
        for (int i = 0; i < CopilotOpaqueStore.MAX_ENTRIES + 20; i++) {
            lru.put("acct", "gemini-4-hydrogen", "call_" + i, "seal_" + i);
        }
        check(lru.get("acct", "gemini-4-carbon", "call_0") == null, "LRU evicts oldest beyond 512 entries");
        check(("seal_" + (CopilotOpaqueStore.MAX_ENTRIES + 19)).equals(
                lru.get("acct", "gemini-4-carbon", "call_" + (CopilotOpaqueStore.MAX_ENTRIES + 19))),
                "LRU keeps recent entries and shares Gemini 4 family");
    }

    private static void verifyInvalidModelFailoverAndGroupMediaIsolation() throws Exception {
        Method retryable = GatewayServer.class.getDeclaredMethod("retryable", int.class, String.class);
        retryable.setAccessible(true);
        for (String okFailover : new String[]{
                "{\"error\":{\"code\":\"invalid_model\",\"message\":\"Bad model\"}}",
                "{\"error\":{\"code\":\"model_not_found\",\"message\":\"nope\"}}",
                "Unknown model foo-1",
                "The model does not exist",
                "模型不存在",
                "不认识的模型"}) {
            check((Boolean) retryable.invoke(null, 400, okFailover), "retryable(400) accepts: " + okFailover);
            check((Boolean) retryable.invoke(null, 422, okFailover), "retryable(422) accepts: " + okFailover);
        }
        // 防误判：非模型缺失的 400 不应误触发换路，context overflow 仍保持 false
        for (String noFailover : new String[]{
                "tool_call_id does not exist",
                "Invalid temperature value",
                "This model's maximum context length is 8192 tokens."}) {
            check(!(Boolean) retryable.invoke(null, 400, noFailover), "retryable(400) rejects: " + noFailover);
        }

        // HTTP 测试：1) 组内第一个成员报 400 invalid_model 自动切换至第二个；2) 组内含 WorkBuddy 图像模型时不挡死聊天路由，直连仍本地 400
        final AtomicInteger wbChatCalls = new AtomicInteger();
        final AtomicInteger goodChatCalls = new AtomicInteger();
        final AtomicInteger badModelCalls = new AtomicInteger();

        JSONObject cfg = new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                .put("privacy", new JSONObject().put("enabled", false))
                .put("routing", new JSONObject().put("groupsEnabled", true))
                .put("failover", new JSONObject().put("enabled", true).put("maxTargets", 4).put("maxAttempts", 4))
                .put("providers", new JSONArray()
                        .put(new JSONObject().put("id", "badp").put("protocol", "openai")
                                .put("baseUrl", "https://badp.example.invalid/v1")
                                .put("keys", new JSONArray().put("k-bad"))
                                .put("models", new JSONArray().put("ghost-model")))
                        .put(new JSONObject().put("id", "goodp").put("protocol", "openai")
                                .put("baseUrl", "https://goodp.example.invalid/v1")
                                .put("keys", new JSONArray().put("k-good"))
                                .put("models", new JSONArray().put("real-chat")))
                        .put(new JSONObject().put("id", "workbuddy").put("protocol", "openai")
                                .put("models", new JSONArray().put("hunyuan-image-alpha").put("glm-5"))
                                .put("accounts", new JSONArray().put(new JSONObject().put("id", "wb1").put("uid", "u1")
                                        .put("token", "wb-tok").put("enabled", true)))))
                .put("groups", new JSONArray()
                        .put(new JSONObject().put("id", "invalid-fallback").put("strategy", "order")
                                .put("targets", new JSONArray().put("badp/ghost-model").put("goodp/real-chat")))
                        .put(new JSONObject().put("id", "media-mixed").put("strategy", "order")
                                .put("targets", new JSONArray().put("workbuddy/hunyuan-image-alpha").put("goodp/real-chat")))
                        .put(new JSONObject().put("id", "media-only").put("strategy", "order")
                                .put("targets", new JSONArray().put("workbuddy/hunyuan-image-alpha"))));

        GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
        gw.setVendorConnectionsForTests(u -> {
            if (u.contains("badp.example.invalid")) badModelCalls.incrementAndGet();
            else if (u.contains("copilot.tencent.com") || u.contains("www.workbuddy.cn")) wbChatCalls.incrementAndGet();
            else goodChatCalls.incrementAndGet();
            return new HttpURLConnection(new URL(u)) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                @Override public void connect() { }
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public OutputStream getOutputStream() { return out; }
                @Override public int getResponseCode() {
                    if (u.contains("badp.example.invalid")) return 400;
                    if (u.contains("copilot.tencent.com") || u.contains("www.workbuddy.cn")) return 500;
                    return 200;
                }
                @Override public String getContentType() { return "application/json"; }
                @Override public InputStream getInputStream() {
                    return new ByteArrayInputStream("{\"id\":\"ok\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"good-answer\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8));
                }
                @Override public InputStream getErrorStream() {
                    return new ByteArrayInputStream("{\"error\":{\"code\":\"invalid_model\",\"message\":\"The model does not exist\"}}".getBytes(StandardCharsets.UTF_8));
                }
            };
        });
        try {
            // A. invalid_model 故障切换
            NanoHTTPD.Response inv = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                    new JSONObject().put("model", "group/invalid-fallback")
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
            check(inv.getStatus().getRequestStatus() == 200, "invalid_model failed over to goodp: " + inv.getStatus().getRequestStatus());
            String invBody = Audit53RegressionTest.body(inv);
            check(invBody.contains("good-answer")
                    && badModelCalls.get() == 1 && goodChatCalls.get() == 1,
                    "badp tried once, fell over to goodp once: bad=" + badModelCalls.get() + " good=" + goodChatCalls.get() + " body=" + invBody);

            // B. 混有图像模型的聊天组自动跳过 hunyuan-image-alpha，直达 goodp
            goodChatCalls.set(0);
            NanoHTTPD.Response mixed = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                    new JSONObject().put("model", "group/media-mixed")
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
            check(mixed.getStatus().getRequestStatus() == 200, "media-mixed group routes to goodp: " + mixed.getStatus().getRequestStatus());
            check(Audit53RegressionTest.body(mixed).contains("good-answer") && wbChatCalls.get() == 0 && goodChatCalls.get() == 1,
                    "group skipped WorkBuddy image model without hitting stopFallback");

            // C. 防误伤对照：直接点名或全媒体组在聊天端点仍本地 400 拒绝且 0 外发
            goodChatCalls.set(0);
            NanoHTTPD.Response directImg = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                    new JSONObject().put("model", "workbuddy/hunyuan-image-alpha")
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
            check(directImg.getStatus().getRequestStatus() == 400, "Direct WorkBuddy image model on chat still 400");
            check(Audit53RegressionTest.body(directImg).contains("/v1/images/generations"), "Direct rejection message intact");

            NanoHTTPD.Response onlyMedia = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                    new JSONObject().put("model", "group/media-only")
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString());
            check(onlyMedia.getStatus().getRequestStatus() == 400, "Media-only group falls back to clear 400");
            Audit53RegressionTest.body(onlyMedia);
            check(wbChatCalls.get() == 0 && goodChatCalls.get() == 0, "Local image rejections never send upstream");
        } finally {
            gw.stop();
        }
    }

    private static void verifySystemCollapseAndPrefillCompat() throws Exception {
        // 1. AnthropicShapesPolicy 精确折叠与防误伤
        JSONObject withInlineSystem = new JSONObject()
                .put("model", "claude-sonnet-4-6")
                .put("max_tokens", 128)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "hello"))
                        .put(new JSONObject().put("role", "system").put("content", "Use concise answers."))
                        .put(new JSONObject().put("role", "user").put("content", "ok?")));
        JSONObject collapsed = AnthropicShapesPolicy.collapseSystemOnRefusal(
                withInlineSystem, 400, "{\"type\":\"error\",\"error\":{\"message\":\"Invalid input at messages.1.role\"}}");
        check(collapsed != null
                        && "Use concise answers.".equals(collapsed.optString("system"))
                        && collapsed.getJSONArray("messages").length() == 2,
                "Collapses inline system role at indexed refusal into top-level system");

        check(AnthropicShapesPolicy.collapseSystemOnRefusal(
                withInlineSystem, 400, "Invalid input at messages.0.content") == null,
                "Does not collapse when refused index is user role");
        check(AnthropicShapesPolicy.collapseSystemOnRefusal(
                new JSONObject().put("messages", new JSONArray().put(new JSONObject().put("role", "system").put("content", "only"))),
                400, "Invalid input at messages.0.role") == null,
                "Refuses to leave messages array empty");

        // 2. PrefillCompat 单测 + HTTP 环回测试（区分 Chat/Responses vs 原生 /v1/messages）
        JSONObject chatCompact = new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", "Compacting the conversation above into a summary."))
                        .put(new JSONObject().put("role", "user").put("content", "go"))
                        .put(new JSONObject().put("role", "assistant").put("content", "Summary:")));
        JSONObject withCompact = PrefillCompat.appendContinueIfMessagesRefused(
                chatCompact, 400, "Model does not support assistant message prefill", false);
        check(withCompact != null && PrefillCompat.COMPACT_TEXT.equals(
                        withCompact.getJSONArray("messages").getJSONObject(3).getString("content")),
                "Compacting system prompt uses compact continuation text");

        JSONObject toolEnd = new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
                                .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1")))));
        check(PrefillCompat.appendContinueIfMessagesRefused(
                toolEnd, 400, "does not support assistant message prefill", false) == null,
                "Never appends Continue after assistant tool_calls turn");

        final List<JSONObject> seenChatBodies = Collections.synchronizedList(new ArrayList<JSONObject>());
        final List<JSONObject> seenAnthBodies = Collections.synchronizedList(new ArrayList<JSONObject>());
        try (LoopbackHttp upstream = new LoopbackHttp((client, line, headers, body) -> {
            JSONObject req = new JSONObject(body);
            boolean anth = line.contains("/messages");
            if (anth) seenAnthBodies.add(req);
            else seenChatBodies.add(req);
            JSONArray msgs = req.optJSONArray("messages");
            JSONObject last = msgs == null || msgs.length() == 0 ? null : msgs.optJSONObject(msgs.length() - 1);
            if (last != null && "assistant".equals(last.optString("role"))) {
                writeHttp(client, 400, "application/json",
                        "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"This model does not support assistant message prefill\"}}");
                return;
            }
            if (anth) {
                writeHttp(client, 200, "application/json",
                        "{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"stop_reason\":\"end_turn\",\"content\":[{\"type\":\"text\",\"text\":\"OK\"}]}");
            } else {
                writeHttp(client, 200, "application/json",
                        "{\"id\":\"c1\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}");
            }
        })) {
            JSONObject cfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYNTHETIC_AUTH"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray()
                            .put(new JSONObject().put("id", "noprefill-chat").put("protocol", "openai")
                                    .put("baseUrl", "http://127.0.0.1:" + upstream.port() + "/v1")
                                    .put("keys", new JSONArray().put("k1"))
                                    .put("models", new JSONArray().put("m1")))
                            .put(new JSONObject().put("id", "noprefill-anth").put("protocol", "anthropic")
                                    .put("baseUrl", "http://127.0.0.1:" + upstream.port() + "/v1")
                                    .put("keys", new JSONArray().put("k2"))
                                    .put("models", new JSONArray().put("m2"))));

            GatewayServer gw = RoutingSetupOfflineTest.server(cfg);
            try {
                // Chat 客户端尾轮 assistant prefill 被拒绝 -> 自动补 Continue. 单次重试通过
                NanoHTTPD.Response chatOk = Audit53RegressionTest.request(gw, "/v1/chat/completions", "POST",
                        new JSONObject().put("model", "noprefill-chat/m1")
                                .put("messages", new JSONArray()
                                        .put(new JSONObject().put("role", "user").put("content", "Reply OK"))
                                        .put(new JSONObject().put("role", "assistant").put("content", "O"))).toString());
                check(chatOk.getStatus().getRequestStatus() == 200 && Audit53RegressionTest.body(chatOk).contains("OK"),
                        "Chat prefill refusal recovered via Continue. retry");
                check(seenChatBodies.size() == 2, "Chat prefill retried once: " + seenChatBodies.size());

                // 防误伤对照：原生 /v1/messages 客户端自己发的 assistant prefill，原样返回 400 不自动改写
                NanoHTTPD.Response anthRaw = Audit53RegressionTest.request(gw, "/v1/messages", "POST",
                        new JSONObject().put("model", "noprefill-anth/m2").put("max_tokens", 128)
                                .put("messages", new JSONArray()
                                        .put(new JSONObject().put("role", "user").put("content", "Reply OK"))
                                        .put(new JSONObject().put("role", "assistant").put("content", "O"))).toString());
                check(anthRaw.getStatus().getRequestStatus() == 400, "Native Anthropic prefill keeps upstream 400");
                check(Audit53RegressionTest.body(anthRaw).contains("prefill") && seenAnthBodies.size() == 1,
                        "Native Anthropic client prefill sent once and kept error");
            } finally {
                gw.stop();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path tempDir = Files.createTempDirectory("batch2-verify-");
        try {
            verifyReplyLeftUnitsAndBounds();
            verifyHttpReplyLeftLoopback();
            verifyCopilotOpaqueEndToEnd(tempDir);
            verifyInvalidModelFailoverAndGroupMediaIsolation();
            verifySystemCollapseAndPrefillCompat();
            System.out.println("Batch2CompatibilityAndRetryHttpTest PASS checks=" + checks);
        } finally {
            try (Stream<Path> walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                });
            }
        }
    }
}
