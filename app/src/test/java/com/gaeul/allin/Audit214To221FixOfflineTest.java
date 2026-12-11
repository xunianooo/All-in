package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.AllInRawHeaderInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Locks every P0 and key P1 defect discovered in the v1.3.0-test (214) -> 222 pre-release audit.
 */
public final class Audit214To221FixOfflineTest {
    private static int checks;

    private static void ok(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAILED [" + checks + "]: " + msg);
    }

    private static void testP0_1AndP1_10RootKeepAliveContracts() {
        String bootSvc = RootKeepAlive.buildBootModuleServiceScript("com.gaeul.allin", "/data/user/0/com.gaeul.allin/files");
        ok(bootSvc.contains(RootKeepAlive.ROOT_SCRIPT_DIR + "/root_keepalive_watchdog.sh"),
                "P1-10 boot module executes watchdog from root-owned /data/adb/allin-keepalive dir");
        ok(!bootSvc.contains("SCRIPT=\"$FILES_DIR/root_keepalive_watchdog.sh\""),
                "P1-10 boot module never executes script from app-writable filesDir");
        ok(bootSvc.contains("am startservice -n \"$PKG/.GatewayService\""),
                "P1-10 boot module includes API 24-25 am startservice fallback");
        ok(bootSvc.contains("nohup /system/bin/sh"), "P1-10 boot module includes nohup fallback");

        String wdScript = RootKeepAlive.buildWatchdogScript("com.gaeul.allin", 10181, "/data/user/0/com.gaeul.allin/files");
        ok(wdScript.contains("''|0*|*[!0-9]*) printf '0\\n'")
                && wdScript.contains("printf '%s000\\n' \"$S\"") && !wdScript.contains("$((S * 1000))"),
                "Root watchdog now_ms emits JSON-safe milliseconds without 32-bit arithmetic");

        ok(RootKeepAlive.parseLiveWatchdogPid("ok\nWPID=4321\n") == 4321, "P1-10 parses live WPID");
        ok(RootKeepAlive.parseLiveWatchdogPid("WPID=0\n") == 0, "P1-10 rejects zero WPID");
        ok(RootKeepAlive.parseLiveWatchdogPid("WPID=abc\n") == 0, "P1-10 rejects non-numeric WPID");
        ok(RootKeepAlive.parseLiveWatchdogPid("no pid here") == 0, "P1-10 rejects missing WPID");
    }

    private static void testP0_4ZstdWindowLogCap() throws Exception {
        ok(IngressBody.ZSTD_MAX_WINDOW_LOG == 23, "P0-4 zstd windowLog cap is RFC 8878 23 (8 MiB)");
        // Craft a minimal valid-magic zstd frame header declaring windowLog=27 (128 MiB native ring buffer):
        // Magic LE: 28 B5 2F FD
        // FHD = 0x00 (Single_Segment_Flag=0, so Window_Descriptor byte follows)
        // Window_Descriptor = ((27 - 10) << 3) | 0 = 17 << 3 = 0x88 (exponent=17 -> windowLog=27 -> 128 MiB)
        // Block header = last_block=1, raw block, size=0 -> 01 00 00
        byte[] maliciousWindow27 = new byte[]{
                (byte) 0x28, (byte) 0xB5, (byte) 0x2F, (byte) 0xFD,
                0x00, (byte) 0x88,
                0x01, 0x00, 0x00
        };
        Map<String, String> headers = new HashMap<>();
        headers.put("content-length", Integer.toString(maliciousWindow27.length));
        headers.put("content-encoding", "zstd");
        long usedBefore = IngressMemoryBudget.usedBytes();
        IngressBody.Result res = IngressBody.read(new ByteArrayInputStream(maliciousWindow27), headers,
                "POST", 1024 * 1024, null, 10_000L);
        ok(!res.ok() && res.status == 400,
                "P0-4 rejects oversized zstd windowLog=27 frame before 128 MiB C-heap allocation; got status=" + res.status + " msg=" + res.message);
        ok(IngressMemoryBudget.usedBytes() == usedBefore, "P0-4 rejected zstd releases 100% memory budget");
    }

    private static void testP0_5AndP1_7WorkBuddyErrorBodyAndRebase() throws Exception {
        // 1) Pure structured code 11153 without English phrase "must end with a user message"
        JSONObject cfg = WorkBuddyCompatibilityGatewayHttpTest.config();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            JSONArray msgs = r.body.getJSONArray("messages");
            boolean hasAssistantBetween = false;
            for (int i = 1; i + 1 < msgs.length(); i++) {
                if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                        && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                        && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                    hasAssistantBetween = true;
                    break;
                }
            }
            if (!hasAssistantBetween) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(cfg, u, false)) {
            JSONObject req = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                    .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "user").put("content", "start"))
                            .put(new JSONObject().put("role", "assistant").put("content", "")
                                    .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1").put("type", "function")
                                            .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                            .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "ok"))
                            .put(new JSONObject().put("role", "user").put("content", "next")));
            DeepSeekHarnessGatewayHttpTest.Result res = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", req);
            ok(res.status == 200 && u.requests.size() == 2,
                    "P0-5 matches structured code 11153 from error.body even when msg lacks English phrase; status=" + res.status + " sends=" + u.requests.size());
        }

        // 2) Pure structured internal_code 11159 without English phrase "thinking_signature_invalid"
        String toolSse = "data: {\"id\":\"chatcmpl-p05\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"r\",\"extra_fields\":{\"reasoning_detail\":{\"content_signature\":\"sig_p05\",\"text\":\"r\"}},\"tool_calls\":[{\"index\":0,\"id\":\"call_p05\",\"type\":\"function\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-p05\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        final AtomicInteger sawExtra = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            if (n == 1) return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", toolSse);
            JSONArray msgs = r.body.getJSONArray("messages");
            boolean hasExtra = false;
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m != null && "assistant".equals(m.optString("role")) && m.has("extra_fields")) hasExtra = true;
            }
            if (hasExtra) {
                sawExtra.incrementAndGet();
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"error\":{\"internal_code\":11159,\"message\":\"bad param\"}}");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(cfg, u, false)) {
            JSONArray tools = new JSONArray().put(new JSONObject().put("type", "function")
                    .put("function", new JSONObject().put("name", "ping")
                            .put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject()))));
            JSONObject t1 = new JSONObject().put("model", "workbuddy/m").put("stream", false).put("tools", tools)
                    .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
            ok(postWithSession(g.getListeningPort(), t1, "sess-p05").status == 200, "P0-5 turn 1 cached");
            JSONObject t2 = new JSONObject().put("model", "workbuddy/m").put("stream", false).put("tools", tools)
                    .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "user").put("content", "hi"))
                            .put(new JSONObject().put("role", "assistant").put("content", "")
                                    .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_p05").put("type", "function")
                                            .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                            .put(new JSONObject().put("role", "tool").put("tool_call_id", "call_p05").put("content", "ok")));
            DeepSeekHarnessGatewayHttpTest.Result r2 = postWithSession(g.getListeningPort(), t2, "sess-p05");
            ok(r2.status == 200 && sawExtra.get() == 1 && u.requests.size() == 3,
                    "P0-5 matches structured internal_code 11159 from error.body; status=" + r2.status + " sawExtra=" + sawExtra.get());
        }

        // 3) P1-7 Session.rebase prevents compat.next from re-introducing stripped extra_fields
        JSONObject withBadSig = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "You are an AI agent powered by test"))
                .put(new JSONObject().put("role", "assistant").put("content", "")
                        .put("extra_fields", new JSONObject().put("sig", "dirty"))));
        WorkBuddyRefusalPolicy.Session sess = new WorkBuddyRefusalPolicy.Cache().start("workbuddy", "s", withBadSig);
        JSONObject stripped = sess.initial();
        stripped.getJSONArray("messages").getJSONObject(1).remove("extra_fields");
        sess.rebase(stripped);
        JSONObject next = sess.next(400, "unapproved channel");
        ok(next != null && !next.getJSONArray("messages").getJSONObject(1).has("extra_fields"),
                "P1-7 compat.rebase keeps stripped extra_fields removed during subsequent 11128 rewrite");
    }

    private static DeepSeekHarnessGatewayHttpTest.Result postWithSession(int port, JSONObject body, String sid) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer fixture-auth");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("X-Session-ID", sid);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (java.io.OutputStream out = c.getOutputStream()) { out.write(bytes); }
        DeepSeekHarnessGatewayHttpTest.Result r = new DeepSeekHarnessGatewayHttpTest.Result();
        r.status = c.getResponseCode();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (in != null) try (InputStream src = in) {
            byte[] buf = new byte[4096];
            for (int n; (n = src.read(buf)) != -1; ) bo.write(buf, 0, n);
        }
        r.body = bo.toString("UTF-8");
        c.disconnect();
        return r;
    }

    private static void testP0_6AndP1_8CatPawStreamFlush() throws Exception {
        JSONArray tools = new JSONArray().put(new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", "lookup")
                        .put("parameters", new JSONObject().put("type", "object")
                                .put("properties", new JSONObject().put("q", new JSONObject().put("type", "string")))
                                .put("required", new JSONArray().put("q")))));
        CatPawToolBridge.ObjectMemo memo = new CatPawToolBridge.ObjectMemo();

        // P1-8: '{' without trailing newline waits instead of swallowing inline example text prematurely
        String partialInline = "前文\n{\"tool_calls\":[{\"name\":\"lookup\",\"arguments\":{\"q\":\"a\"}}]}";
        CatPawToolBridge.StreamStepResult step1 = CatPawToolBridge.streamStep(partialInline, 0, tools, "auto", memo, false);
        ok("前文\n".equals(step1.emit) && step1.calls.length() == 0,
                "P1-8 waits for newline after closing brace before deciding standalone tool call");
        String withTrailingText = partialInline + " 这是示例\n";
        CatPawToolBridge.StreamStepResult step2 = CatPawToolBridge.streamStep(withTrailingText, step1.next, tools, "auto", memo, false);
        ok(step2.calls.length() == 0 && step2.emit.contains("这是示例"),
                "P1-8 emits inline example as prose once trailing text arrives");

        // P0-6: unclosed '{' or fence at stream end must be flushed verbatim, never silently dropped
        CatPawToolBridge.ObjectMemo memo2 = new CatPawToolBridge.ObjectMemo();
        String unclosedBrace = "正常回复。\n{提示：未闭合的花括号正文\n第二行正文";
        CatPawToolBridge.StreamStepResult mid = CatPawToolBridge.streamStep(unclosedBrace, 0, tools, "auto", memo2, false);
        ok("正常回复。\n".equals(mid.emit), "P0-6 holds unclosed brace while streaming");
        CatPawToolBridge.StreamStepResult flushed = CatPawToolBridge.streamStep(unclosedBrace + "\n", mid.next, tools, "auto", memo2, true);
        ok(flushed.emit.contains("{提示：未闭合的花括号正文") && flushed.emit.contains("第二行正文"),
                "P0-6 finalFlush preserves unclosed brace tail prose instead of swallowing it; got: " + flushed.emit);

        CatPawToolBridge.ObjectMemo memo3 = new CatPawToolBridge.ObjectMemo();
        String unclosedFence = "前言\n```json\n{\"partial\": 1";
        CatPawToolBridge.StreamStepResult midF = CatPawToolBridge.streamStep(unclosedFence, 0, tools, "auto", memo3, false);
        CatPawToolBridge.StreamStepResult flushedF = CatPawToolBridge.streamStep(unclosedFence + "\n", midF.next, tools, "auto", memo3, true);
        ok(flushedF.emit.contains("```json") && flushedF.emit.contains("\"partial\""),
                "P0-6 finalFlush preserves unclosed fence tail prose; got: " + flushedF.emit);
    }

    private static void testP0_7DoubaoWorkScrubbing() {
        JSONObject acc = new JSONObject().put("cookie", "sessionid_ss=secret_ss_val_9999; odin_tt=odin_secret_8888; msToken=ms_val_7777");
        String leaked = "err cookie=\"sessionid_ss=secret_ss_val_9999\" {\"token\": \"json_secret_tok_1234\", \"sessionid_ss\": \"other_ss_val_5555\"} jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1MSJ9.sig_xyz_123456";
        String scrubbed = DoubaoWorkAuth.scrubSecrets(leaked, acc);
        ok(!scrubbed.contains("secret_ss_val_9999"), "P0-7 scrubs sessionid_ss exact cookie value");
        ok(!scrubbed.contains("other_ss_val_5555"), "P0-7 scrubs sessionid_ss JSON quoted value");
        ok(!scrubbed.contains("json_secret_tok_1234"), "P0-7 scrubs JSON quoted token value");
        ok(!scrubbed.contains("eyJhbGciOiJIUzI1NiJ9"), "P0-7 scrubs bare JWT");
        String jsonScrubbed = DoubaoWorkAuth.scrubSecrets(
                "{\"error\":{\"metadata\":{\"authorization\":\"sec_123456\",\"sessionid_ss\":\"sess_999999\"}}}", null);
        JSONObject parsedScrubbed = new JSONObject(jsonScrubbed);
        JSONObject meta = parsedScrubbed.getJSONObject("error").getJSONObject("metadata");
        ok("[REDACTED]".equals(meta.getString("authorization")) && "[REDACTED]".equals(meta.getString("sessionid_ss")),
                "P0-7 JSON quoted key/value scrubbing preserves valid JSON");
    }

    private static void testP0_8AndP1_5CustomCacheRebound() throws Exception {
        Method absorbUsage = GatewayServer.class.getDeclaredMethod("absorbUsage", UsageLedger.Row.class, JSONObject.class);
        absorbUsage.setAccessible(true);

        CustomMessagesCacheAccounting acc = new CustomMessagesCacheAccounting();
        String k1 = CustomMessagesCacheAccounting.key("custom-1", "https://proxy-a.example/v1/messages", "claude-4");
        String k2 = CustomMessagesCacheAccounting.key("custom-1", "https://proxy-b.example/v1/messages", "claude-4");
        ok(!k1.equals(k2), "P1-5 CustomMessagesCacheAccounting key isolates different baseUrls");

        // Case A: message_start + message_delta both carry inflated input_tokens
        UsageLedger.Row rowA = new UsageLedger.Row();
        rowA.prov = "custom-1";
        rowA.customAnthropicCacheAccounting = acc;
        rowA.customAnthropicCacheKey = k1;
        rowA.customAnthropicPromptEstimate = 9800L;
        absorbUsage.invoke(null, rowA, new JSONObject().put("input_tokens", 10000).put("cache_read_input_tokens", 9500).put("output_tokens", 1));
        ok(rowA.in == 500 && rowA.cacheInputTokens == 10000L && "estimated".equals(rowA.usageSource),
                "P0-8 message_start adjusts inflated input to 500 and marks usageSource=estimated when both dims known; got in=" + rowA.in + " src=" + rowA.usageSource);
        absorbUsage.invoke(null, rowA, new JSONObject().put("input_tokens", 10000).put("cache_read_input_tokens", 9500).put("output_tokens", 80));
        ok(rowA.in == 500 && rowA.out == 80 && rowA.cacheInputTokens == 10000L,
                "P0-8 message_delta re-adjusts instead of rebounding back to 10000; got in=" + rowA.in + " denom=" + rowA.cacheInputTokens);
        // Pure output delta (no input_tokens) must NOT double-subtract r.in
        absorbUsage.invoke(null, rowA, new JSONObject().put("output_tokens", 120));
        ok(rowA.in == 500 && rowA.out == 120, "P0-8 pure output delta never double-subtracts r.in; got in=" + rowA.in);

        // Case B: split usage (message_start has input_tokens only; message_delta has cache_read_input_tokens only)
        UsageLedger.Row rowB = new UsageLedger.Row();
        rowB.prov = "custom-1";
        rowB.customAnthropicCacheAccounting = acc;
        rowB.customAnthropicCacheKey = k1;
        rowB.customAnthropicPromptEstimate = 9800L;
        absorbUsage.invoke(null, rowB, new JSONObject().put("input_tokens", 10000));
        ok("partial".equals(rowB.usageSource), "224: missing output keeps usageSource=partial");
        absorbUsage.invoke(null, rowB, new JSONObject().put("output_tokens", 40).put("cache_read_input_tokens", 9500));
        ok(rowB.in == 500 && rowB.cacheInputTokens == 10000L && "estimated".equals(rowB.usageSource),
                "P0-8 split cache_read arriving in message_delta adjusts inflated input and marks estimated; got in=" + rowB.in + " src=" + rowB.usageSource);

        // Case C: message_start with input+cache_read (NO output_tokens yet) must stay "partial", and recover to "known" if message_delta reports standard split input
        UsageLedger.Row rowC = new UsageLedger.Row();
        rowC.prov = "custom-1";
        rowC.customAnthropicCacheAccounting = new CustomMessagesCacheAccounting();
        rowC.customAnthropicCacheKey = k1;
        rowC.customAnthropicPromptEstimate = 9800L;
        absorbUsage.invoke(null, rowC, new JSONObject().put("input_tokens", 10000).put("cache_read_input_tokens", 9500));
        ok(rowC.in == 500 && "partial".equals(rowC.usageSource),
                "224: heuristic adjustment without output_tokens preserves usageSource=partial; got " + rowC.usageSource);
        absorbUsage.invoke(null, rowC, new JSONObject().put("input_tokens", 500).put("output_tokens", 80).put("cache_read_input_tokens", 9500));
        ok(rowC.in == 500 && rowC.out == 80 && "known".equals(rowC.usageSource),
                "224: standard split message_delta recovers usageSource to known; got " + rowC.usageSource);
    }

    private static void testP1_1ChunkedCloseAndBodyView() throws Exception {
        // 1) Malformed chunked body marks stream closed and mustCloseConnection=true
        String badChunked = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\nZZZZ\r\n";
        ByteArrayOutputStream respOut = new ByteArrayOutputStream();
        try (AllInRawHeaderInputStream in = new AllInRawHeaderInputStream(
                new ByteArrayInputStream(badChunked.getBytes(StandardCharsets.US_ASCII)), respOut)) {
            Method readParsed = AllInRawHeaderInputStream.class.getDeclaredMethod("readParsedHeader");
            readParsed.setAccessible(true);
            Object parsed = readParsed.invoke(in);
            ok(parsed != null, "P1-1 parsed chunked header");
            boolean threw = false;
            try {
                byte[] buf = new byte[64];
                while (in.read(buf) != -1) { /* drain until error */ }
            } catch (java.io.IOException expected) {
                threw = true;
            }
            Method mustClose = AllInRawHeaderInputStream.class.getDeclaredMethod("mustCloseConnection");
            mustClose.setAccessible(true);
            ok(threw && Boolean.TRUE.equals(mustClose.invoke(in)),
                    "P1-1 malformed chunked body forces mustCloseConnection=true");
        }

        // 2) currentBodyView never reads past Content-Length into next pipelined header
        String pipelined = "POST /a HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\n\r\nhi"
                + "GET /b HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n";
        try (AllInRawHeaderInputStream in = new AllInRawHeaderInputStream(
                new ByteArrayInputStream(pipelined.getBytes(StandardCharsets.US_ASCII)), respOut)) {
            Method readParsed = AllInRawHeaderInputStream.class.getDeclaredMethod("readParsedHeader");
            readParsed.setAccessible(true);
            Method bodyViewM = AllInRawHeaderInputStream.class.getDeclaredMethod("currentBodyView");
            bodyViewM.setAccessible(true);
            ok(readParsed.invoke(in) != null, "P1-1 first pipelined header parsed");
            InputStream bv = (InputStream) bodyViewM.invoke(in);
            byte[] b = new byte[16];
            int n1 = bv.read(b);
            int n2 = bv.read(b);
            ok(n1 == 2 && "hi".equals(new String(b, 0, 2, StandardCharsets.US_ASCII)) && n2 == -1,
                    "P1-1 currentBodyView returns EOF after body without touching next header");
            Object second = readParsed.invoke(in);
            ok(second != null, "P1-1 second pipelined header remains intact");
        }
    }

    private static void testP1_2BoundedSseConcurrentClose() throws Exception {
        long baseline = BoundedSseReader.activeBytes();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        java.util.concurrent.atomic.AtomicReference<Throwable> unexpected = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 64; i++) sb.append("data: payload-line-").append(i).append('\n');
            final String sample = sb.toString();
            for (int round = 0; round < 100; round++) {
                final BoundedSseReader reader = new BoundedSseReader(new StringReader(sample));
                final CountDownLatch go = new CountDownLatch(1);
                Future<?> f1 = pool.submit(() -> {
                    try {
                        go.await();
                        while (reader.readLine() != null) { /* spin */ }
                    } catch (java.io.IOException expected) {
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                });
                Future<?> f2 = pool.submit(() -> {
                    try {
                        go.await();
                        reader.close();
                    } catch (Throwable t) {
                        unexpected.compareAndSet(null, t);
                    }
                });
                go.countDown();
                f1.get();
                f2.get();
                reader.close();
            }
        } finally {
            pool.shutdownNow();
        }
        ok(unexpected.get() == null, "P1-2 concurrent close threw unexpected non-IO error: " + unexpected.get());
        long after = BoundedSseReader.activeBytes();
        ok(after == baseline && after >= 0L,
                "P1-2 concurrent BoundedSseReader close/read neither leaks nor underflows ACTIVE; baseline=" + baseline + " after=" + after);
    }

    private static void testP1_4AccountRoutingZeroShortWindow() {
        long now = 1_800_000_000_000L;
        AccountRoutingPolicy policy = new AccountRoutingPolicy();
        JSONObject exhaustedShort = new JSONObject()
                .put("kind", "allowance").put("scope", "account").put("unit", "percent").put("observedAt", now)
                .put("windows", new JSONArray()
                        .put(new JSONObject().put("name", "seven_day").put("remainingPercent", 60.0).put("resetAt", now + 48 * 3600_000L))
                        .put(new JSONObject().put("name", "five_hour").put("remainingPercent", 0.0).put("resetAt", now + 2 * 3600_000L)));
        double p = AccountRoutingPolicy.pressure(exhaustedShort, "m", now);
        ok(p < 0.0, "P1-4 exhausted 5h short window (0%) returns -1 pressure instead of 0.0; got " + p);
    }

    private static void testP1_5OutputCapMemoryStoresRawStated() {
        ContextLimitRetry.OutputCapMemory mem = new ContextLimitRetry.OutputCapMemory();
        ContextGuard.Config lowGuard = ContextGuard.Config.fromJson(new JSONObject().put("enabled", true).put("maxOutputTokens", 2048));
        JSONObject payload = new JSONObject().put("model", "m").put("max_tokens", 16384)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        String err = "{\"error\":{\"message\":\"max_tokens must be <= 4096\"}}";
        JSONObject retried = ContextLimitRetry.capChatPayload(payload, err, lowGuard, mem, "scope-p15");
        ok(retried != null && retried.getInt("max_tokens") == 2048, "P1-5 immediate retry still obeys active lowGuard=2048");
        ok(mem.get("scope-p15", System.currentTimeMillis()) == 4096,
                "P1-5 OutputCapMemory remembers raw upstream stated cap 4096, not guard-clamped 2048");
    }

    private static void testP1_12QoderChinesePunctuationWindow() throws Exception {
        Method safeAllowance = GatewayServer.class.getDeclaredMethod("safeAllowance", String.class, JSONObject.class);
        safeAllowance.setAccessible(true);
        JSONObject raw = new JSONObject().put("kind", "allowance").put("scope", "account").put("unit", "credits")
                .put("windows", new JSONArray().put(new JSONObject()
                        .put("name", "专项资源包（SOTA·限时，100%）").put("unit", "credits").put("remaining", 50).put("total", 100).put("aside", true)));
        JSONObject cleaned = (JSONObject) safeAllowance.invoke(null, "qoder_cn", raw);
        ok(cleaned != null && cleaned.getJSONArray("windows").length() == 1,
                "P1-12 safeAllowance retains Qoder Chinese window names with full-width punctuation");
    }

    private static void testBuild223BodyLimitAndBudgetConsistency() throws Exception {
        // 1) Monotonicity & reachability of IngressBody.effectiveLimit
        long lowBudget = 10L * 1024L * 1024L;
        long highBudget = 42L * 1024L * 1024L;
        ok(IngressBody.effectiveLimit(0L) == IngressBody.DEFAULT_LIMIT, "223: 0 uses DEFAULT_LIMIT");
        ok(IngressBody.effectiveLimit(1L) == IngressBody.MIN_LIMIT, "223: tiny positive clamps to MIN_LIMIT, never jumps to 32 MiB");
        ok(IngressBody.effectiveLimit(65536L) == 65536, "223: exact MIN_LIMIT preserved");
        ok(IngressBody.effectiveLimit(1048576L) == 1048576, "223: small positive config honored");
        ok(IngressBody.effectiveLimit(0L, lowBudget) == (int) lowBudget, "223: low-heap default clamped to budgetMax");
        ok(IngressBody.effectiveLimit(Long.MAX_VALUE, highBudget) == (int) highBudget, "223: oversized clamped to reachable budgetMax");
        long[] samples = new long[]{1L, 1024L, 65536L, 262144L, 1048576L, 16L * 1048576L, 32L * 1048576L, 64L * 1048576L, 256L * 1048576L};
        int prev = 0;
        for (long s : samples) {
            int cur = IngressBody.effectiveLimit(s, highBudget);
            ok(cur >= prev && cur <= highBudget, "223: effectiveLimit monotonic and <= budgetMax at " + s);
            prev = cur;
        }

        // 2) GatewayServer.bodyLimitBytes reads "guard" (not nonexistent "contextGuard") and honors server.maxBodyBytes
        Method bodyLimitBytes = GatewayServer.class.getDeclaredMethod("bodyLimitBytes");
        bodyLimitBytes.setAccessible(true);
        long budgetMax = IngressMemoryBudget.maxSingleBodyBytes();
        GatewayServer gSmallServer = RoutingSetupOfflineTest.server(new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "k").put("maxBodyBytes", 262144)));
        try {
            int got = (Integer) bodyLimitBytes.invoke(gSmallServer);
            ok(got == 262144, "223: server.maxBodyBytes=256KiB lowers ingress limit; got " + got);
        } finally { gSmallServer.stop(); }

        GatewayServer gSmallGuard = RoutingSetupOfflineTest.server(new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "k"))
                .put("guard", new JSONObject().put("enabled", true).put("maxBodyBytes", 1048576)));
        try {
            int got = (Integer) bodyLimitBytes.invoke(gSmallGuard);
            ok(got == IngressBody.effectiveLimit(0L, budgetMax),
                    "223: small guard.maxBodyBytes leaves ingress at default so ContextGuard can trim; got " + got);
        } finally { gSmallGuard.stop(); }

        GatewayServer gLargeGuard = RoutingSetupOfflineTest.server(new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "k"))
                .put("guard", new JSONObject().put("enabled", true).put("maxBodyBytes", 40 * 1024 * 1024)));
        try {
            int got = (Integer) bodyLimitBytes.invoke(gLargeGuard);
            ok(got == IngressBody.effectiveLimit(40L * 1024L * 1024L, budgetMax),
                    "223: large guard.maxBodyBytes (real 'guard' key) expands ingress up to budgetMax; got " + got);
        } finally { gLargeGuard.stop(); }
    }

    private static void testBuild223WorkBuddyAfterToolsScopeAndTtl() {
        WorkBuddyRefusalPolicy.AfterToolsMemory mem = new WorkBuddyRefusalPolicy.AfterToolsMemory();
        long t0 = 1_900_000_000_000L;
        mem.remember("workbuddy", "acc-A", "glm-5", t0);
        ok(mem.remembered("workbuddy", "acc-A", "glm-5", t0 + 1000L), "223: AfterToolsMemory hits same account within TTL");
        ok(!mem.remembered("workbuddy", "acc-B", "glm-5", t0 + 1000L), "223: AfterToolsMemory isolates different accounts");
        ok(!mem.remembered("workbuddy", "acc-A", "glm-5", t0 + WorkBuddyRefusalPolicy.AfterToolsMemory.TTL_MS + 1L),
                "223: AfterToolsMemory expires after TTL");
        mem.remember("workbuddy", "acc-A", "glm-5", t0);
        mem.clear();
        ok(mem.size() == 0, "223: AfterToolsMemory clear empties cache");
    }

    private static void testBuild223AntigravityDisabledHardSkipAndClear() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-ag-hard-skip-");
        try {
            final java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
            AntigravityAuth.Transport wire = (url, host, port, connect, read) -> {
                opens.incrementAndGet();
                byte[] b = "{\"error\":{\"code\":403,\"status\":\"PERMISSION_DENIED\",\"message\":\"Gemini Code Assist has been disabled in this account for violation of Terms of Service.\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                byte[] h = ("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: " + b.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                return new AntigravityAuth.Link() {
                    public InputStream in() { return new java.io.SequenceInputStream(new ByteArrayInputStream(h), new ByteArrayInputStream(b)); }
                    public java.io.OutputStream out() { return new ByteArrayOutputStream(); }
                    public void close() { }
                };
            };
            JSONObject acc = new JSONObject().put("id", "ag-tos-1").put("email", "tos@example.invalid")
                    .put("access", "SYN_ACC").put("token", "SYN_ACC").put("refresh", "SYN_REF").put("enabled", true)
                    .put("project", "syn-proj").put("expires", System.currentTimeMillis() + 3600000L);
            JSONObject meta = new JSONObject().put("variantMetadata", new JSONObject().put("gemini-3.8-flash", new JSONObject()
                    .put("modelEnum", "MODEL_PLACEHOLDER_SYNTHETIC").put("modelProvider", "MODEL_PROVIDER_GOOGLE")));
            JSONObject prov = new JSONObject().put("id", "antigravity").put("protocol", "antigravity")
                    .put("models", new JSONArray().put("gemini-3.8-flash"))
                    .put("modelMeta", new JSONObject().put("gemini-3.8-flash", meta))
                    .put("accounts", new JSONArray().put(acc));
            GatewayServer g = RoutingSetupOfflineTest.server(new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "SYN_KEY"))
                    .put("providers", new JSONArray().put(prov))
                    .put("privacy", new JSONObject().put("enabled", false)));
            RoutingAuditOfflineTest.file(g, dir.resolve("config.json").toFile());
            g.setAntigravityTransportForTests(wire);
            try {
                // Mark disabled directly via store
                g.accountRestStore().markDisabled("antigravity", "ag-tos-1", "Google", "ToS disabled", System.currentTimeMillis());
                JSONObject chatReq = new JSONObject().put("model", "antigravity/gemini-3.8-flash")
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
                fi.iki.elonen.NanoHTTPD.Response blocked = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatReq.toString());
                String blockedBody = Audit53RegressionTest.body(blocked);
                ok(blocked.getStatus().getRequestStatus() == 403 && opens.get() == 0 && blockedBody.contains("antigravity_account_disabled"),
                        "223: single ToS-disabled Antigravity account hard-blocked locally without hitting Google; status=" + blocked.getStatus() + " opens=" + opens.get());

                // Clear via management endpoint, then request reaches upstream again
                fi.iki.elonen.NanoHTTPD.Response cleared = Audit53RegressionTest.request(
                        g, "/api/account-ops/antigravity/clear-disabled", "POST",
                        new JSONObject().put("accountId", "ag-tos-1").toString());
                ok(cleared.getStatus().getRequestStatus() == 200 && new JSONObject(Audit53RegressionTest.body(cleared)).optBoolean("cleared", false),
                        "223: clear-disabled API removes ToS disabled state");

                fi.iki.elonen.NanoHTTPD.Response resumed = Audit53RegressionTest.request(g, "/v1/chat/completions", "POST", chatReq.toString());
                Audit53RegressionTest.body(resumed);
                ok(opens.get() == 1, "223: cleared Antigravity account resumes routing to upstream; opens=" + opens.get());
            } finally { g.stop(); }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild224SelfAuditFixes() throws Exception {
        // 1) ContextGuard.Config.fromJson 32-bit int overflow protection
        ContextGuard.Config ov1 = ContextGuard.Config.fromJson(new JSONObject().put("maxBodyBytes", 2148532224L));
        ContextGuard.Config ov2 = ContextGuard.Config.fromJson(new JSONObject().put("maxBodyBytes", 4296015872L));
        ok(ov1.maxBodyBytes == IngressBody.MAX_LIMIT && ov2.maxBodyBytes == IngressBody.MAX_LIMIT,
                "224: ContextGuard.fromJson clamps >Integer.MAX_VALUE to MAX_LIMIT instead of wrapping; got " + ov1.maxBodyBytes + "/" + ov2.maxBodyBytes);

        // 2) bodyLimitBytes ignores guard.maxBodyBytes when guard.enabled == false; accepts double; /api/status exposes ingressMaxBodyBytes
        Method bodyLimitBytes = GatewayServer.class.getDeclaredMethod("bodyLimitBytes");
        bodyLimitBytes.setAccessible(true);
        long budgetMax = IngressMemoryBudget.maxSingleBodyBytes();
        GatewayServer gDisabledGuard = RoutingSetupOfflineTest.server(new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "k"))
                .put("guard", new JSONObject().put("enabled", false).put("maxBodyBytes", 40 * 1024 * 1024)));
        try {
            int got = (Integer) bodyLimitBytes.invoke(gDisabledGuard);
            ok(got == IngressBody.effectiveLimit(0L, budgetMax),
                    "224: disabled guard does not expand ingress limit; got " + got);
            fi.iki.elonen.NanoHTTPD.Response stResp = Audit53RegressionTest.request(gDisabledGuard, "/api/status", "GET", "");
            JSONObject stGuard = new JSONObject(Audit53RegressionTest.body(stResp)).getJSONObject("guard");
            ok(stGuard.optInt("ingressMaxBodyBytes", -1) == got,
                    "224: /api/status exposes guard.ingressMaxBodyBytes");
        } finally { gDisabledGuard.stop(); }

        // 3) IngressBody.effectiveLimit(configured, tinyBudget) never exceeds tinyBudget
        ok(IngressBody.effectiveLimit(0L, 4096L) == 4096, "224: effectiveLimit respects budgetMax < MIN_LIMIT");

        // 4) ProviderAllowance.fromQoder marks dedicated:true ONLY on dedicatedResourcePackages (not regular aside pools)
        JSONObject qoderRaw = new JSONObject()
                .put("displayMode", "qoder")
                .put("qoderUsage", new JSONObject()
                        .put("userQuota", new JSONObject().put("total", 1000).put("used", 200))
                        .put("addOnQuota", new JSONObject().put("total", 500).put("used", 100))
                        .put("dedicatedResourcePackages", new JSONArray()
                                .put(new JSONObject().put("name", "SOTA专项").put("total", 600).put("used", 100))));
        JSONObject parsedQoder = ProviderAllowance.fromQoder(qoderRaw, System.currentTimeMillis());
        Method safeAllowance = GatewayServer.class.getDeclaredMethod("safeAllowance", String.class, JSONObject.class);
        safeAllowance.setAccessible(true);
        JSONObject safeQoder = (JSONObject) safeAllowance.invoke(null, "qoder_cn", parsedQoder);
        JSONArray qWins = safeQoder.getJSONArray("windows");
        int dedicatedCount = 0;
        for (int i = 0; i < qWins.length(); i++) {
            JSONObject w = qWins.getJSONObject(i);
            if (w.optBoolean("dedicated", false)) {
                dedicatedCount++;
                ok("SOTA专项".equals(w.optString("name")), "224: dedicated flag only on dedicated package");
            }
        }
        ok(dedicatedCount == 1, "224: regular aside pools never marked dedicated; count=" + dedicatedCount);

        // 5) AccountRestStore.clearProvider clears all Antigravity disabled records
        AccountRestStore rs = new AccountRestStore();
        long now = System.currentTimeMillis();
        rs.markDisabled("antigravity", "a1", "Google", "ToS", now);
        rs.markDisabled("antigravity", "a2", "Google", "ToS", now);
        ok(rs.clearProvider("antigravity") == 2 && !rs.isDisabled("antigravity", "a1", now) && !rs.isDisabled("antigravity", "a2", now),
                "224: AccountRestStore.clearProvider removes all entries for provider");

        // 6) Routing group with all ToS-disabled Antigravity: /api/test-model reports antigravity_account_disabled & failover=false prevents cross-provider drift
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-ag-group-224-");
        try {
            JSONObject agAcc = new JSONObject().put("id", "ag-g1").put("email", "g1@example.invalid")
                    .put("access", "ACC").put("token", "ACC").put("refresh", "REF").put("enabled", true)
                    .put("project", "p").put("expires", now + 3600000L);
            JSONObject agProv = new JSONObject().put("id", "antigravity").put("protocol", "antigravity")
                    .put("models", new JSONArray().put("gemini-3.8-flash"))
                    .put("accounts", new JSONArray().put(agAcc));
            JSONObject grp = new JSONObject().put("id", "ag-only").put("name", "AG Only").put("enabled", true)
                    .put("targets", new JSONArray().put("antigravity/gemini-3.8-flash"));
            GatewayServer g = RoutingSetupOfflineTest.server(new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "K"))
                    .put("failover", new JSONObject().put("enabled", false))
                    .put("routing", new JSONObject().put("groupsEnabled", true))
                    .put("providers", new JSONArray().put(agProv))
                    .put("groups", new JSONArray().put(grp))
                    .put("privacy", new JSONObject().put("enabled", false)));
            RoutingAuditOfflineTest.file(g, dir.resolve("config.json").toFile());
            try {
                g.accountRestStore().markDisabled("antigravity", "ag-g1", "Google", "ToS", now);
                fi.iki.elonen.NanoHTTPD.Response probeResp = Audit53RegressionTest.request(
                        g, "/api/test-model", "POST", new JSONObject().put("model", "group/ag-only").toString());
                JSONObject pr = new JSONObject(Audit53RegressionTest.body(probeResp));
                ok(!pr.optBoolean("ok", true) && pr.optInt("statusCode") == 403
                        && "antigravity_account_disabled".equals(pr.optString("reason"))
                        && "account".equals(pr.optString("failureLayer")),
                        "224: group probe of all-disabled Antigravity reports antigravity_account_disabled instead of route_rejected: " + pr);
            } finally { g.stop(); }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild225CrossAuditFixes() throws Exception {
        // 1) A-002 & A-018: AccountRestStore clearWithStatus + epoch anti-stale-403 + reconcileAntigravity
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-225-cross-");
        try {
            AccountRestStore memStore = new AccountRestStore();
            long ep0 = memStore.currentEpoch();
            AccountRestStore.ClearResult missingClear = memStore.clearWithStatus("antigravity", "none");
            ok(!missingClear.existed && missingClear.persisted, "225 A-002 clearWithStatus non-existent reports persisted=true");
            long ep1 = memStore.currentEpoch();
            ok(ep1 > ep0, "225 A-018 clearWithStatus bumps epoch");
            long now = System.currentTimeMillis();
            boolean staleIgnored = memStore.markDisabled("antigravity", "none", "Google", "ToS", now, ep0);
            ok(!staleIgnored && !memStore.isDisabled("antigravity", "none", now),
                    "225 A-018 late 403 from pre-clear epoch ignored");
            boolean freshRecorded = memStore.markDisabled("antigravity", "none", "Google", "ToS", now, ep1);
            ok(freshRecorded && memStore.isDisabled("antigravity", "none", now),
                    "225 A-018 post-clear 403 recorded normally");

            java.io.File readOnlyParent = dir.resolve("blocked_file_as_dir").toFile();
            java.nio.file.Files.write(readOnlyParent.toPath(), new byte[]{1});
            AccountRestStore failDisk = new AccountRestStore();
            failDisk.markDisabled("antigravity", "ag-fail", "Google", "ToS", now);
            java.lang.reflect.Field fileF = AccountRestStore.class.getDeclaredField("file");
            fileF.setAccessible(true);
            fileF.set(failDisk, new java.io.File(readOnlyParent, "account_rests.json"));
            AccountRestStore.ClearResult failedClear = failDisk.clearWithStatus("antigravity", "ag-fail");
            ok(failedClear.existed && !failedClear.persisted && failDisk.isDisabled("antigravity", "ag-fail", now),
                    "225 A-002 failed persist rolls back memory clear and reports persisted=false");

            AccountRestStore recStore = new AccountRestStore();
            recStore.markDisabled("antigravity", "kept-same", "Google", "ToS", now);
            recStore.markDisabled("antigravity", "changed", "Google", "ToS", now);
            recStore.markDisabled("antigravity", "deleted", "Google", "ToS", now);
            JSONObject beforeRec = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                    .put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "kept-same").put("token", "t1"))
                            .put(new JSONObject().put("id", "changed").put("token", "t2"))
                            .put(new JSONObject().put("id", "deleted").put("token", "t3")))));
            JSONObject afterRec = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                    .put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "kept-same").put("token", "t1"))
                            .put(new JSONObject().put("id", "changed").put("token", "t2-new")))));
            AccountRestStore.reconcileAntigravity(recStore, beforeRec, afterRec);
            ok(recStore.isDisabled("antigravity", "kept-same", now)
                            && !recStore.isDisabled("antigravity", "changed", now)
                            && !recStore.isDisabled("antigravity", "deleted", now),
                    "225 A-018 reconcileAntigravity keeps unchanged and clears modified/deleted");

            // 2) A-004: WorkBuddy 400/11153 candidate rejected by ContextGuard MUST NOT pollute AfterToolsMemory
            JSONObject wbCfg = WorkBuddyCompatibilityGatewayHttpTest.config();
            wbCfg.put("guard", new JSONObject().put("enabled", true).put("maxBodyBytes", 480));
            final AtomicInteger wbTurnCount = new AtomicInteger();
            final AtomicInteger wbAutoInserted = new AtomicInteger();
            try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
                wbTurnCount.incrementAndGet();
                JSONArray msgs = r.body.getJSONArray("messages");
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wbAutoInserted.incrementAndGet();
                    }
                }
                if (n == 1) {
                    return new VendorPolicyGatewayHttpTest.Reply(400, "application/json", "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
                }
                return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
            }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(wbCfg, u, false)) {
                JSONObject hugeUserNext = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                        .put("messages", new JSONArray()
                                .put(new JSONObject().put("role", "user").put("content", "start"))
                                .put(new JSONObject().put("role", "assistant").put("content", "")
                                        .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1").put("type", "function")
                                                .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                                .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "ok"))
                                .put(new JSONObject().put("role", "user").put("content", "next-" + String.join("", Collections.nCopies(160, "a")))));
                DeepSeekHarnessGatewayHttpTest.Result r1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", hugeUserNext);
                ok(r1.status == 400 && wbTurnCount.get() == 1, "225 A-004 guard-rejected 11153 stops cleanly");
                JSONObject normalNext = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                        .put("messages", new JSONArray()
                                .put(new JSONObject().put("role", "user").put("content", "s"))
                                .put(new JSONObject().put("role", "assistant").put("content", "")
                                        .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c2").put("type", "function")
                                                .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                                .put(new JSONObject().put("role", "tool").put("tool_call_id", "c2").put("content", "ok"))
                                .put(new JSONObject().put("role", "user").put("content", "hi")));
                DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", normalNext);
                ok(r2.status == 200 && wbAutoInserted.get() == 0,
                        "225 A-004 failed guard fit did not pre-apply AfterToolsMemory to next request");
            }

            // 3) A-007 & A-019: ZCode non-2xx 1005 registers cooldown across JWT rotations via stableAccount
            VendorPolicyGatewayHttpTest.Upstream fakeZCode = new VendorPolicyGatewayHttpTest.Upstream((r, n) ->
                    new VendorPolicyGatewayHttpTest.Reply(429, "application/json", "{\"code\":1005,\"msg\":\"model quota reached\"}"));
            ZCodeGift.setFixtureBase("http://127.0.0.1:" + fakeZCode.server.getLocalPort());
            try {
                JSONObject giftReq = new JSONObject().put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
                ZCodeGift.Stream zs = ZCodeGift.openStream("jwt-rot-1", "dev-1", "zai", "glm-5.3-flash", giftReq, "s1", 5000, false, null, null, "stable-uid-225");
                if (zs.is != null) try { zs.is.close(); } catch (java.io.IOException ignored) { }
                if (zs.conn != null) zs.conn.disconnect();
                ok(zs.status == 429 && "1005".equals(zs.businessCode), "225 A-007 non-2xx 1005 recognized: status=" + zs.status);
                ok(ZCodeGift.modelQuotaHoldMillis("jwt-rot-2", "dev-2", "glm-5.3-flash", "stable-uid-225") > 0L,
                        "225 A-019 stableAccount keeps ZCode model quota cooldown after JWT rotation");
            } finally {
                ZCodeGift.setFixtureBase(null);
                fakeZCode.close();
            }

            // 4) A-008: Qoder standalone dedicatedResourcePackages + special punctuation title + expired package skip
            JSONObject qRawOnlyDed = new JSONObject().put("displayMode", "qoder").put("qoderUsage", new JSONObject()
                    .put("dedicatedResourcePackages", new JSONArray()
                            .put(new JSONObject().put("resourcePackageName", "已过期包").put("remaining", 999).put("total", 999)
                                    .put("expiresAt", now - 60_000L))
                            .put(new JSONObject().put("displayLabels", new JSONObject().put("en", "【Promo!】 ~Quest~"))
                                    .put("remaining", 250).put("total", 500).put("expiresAt", now + 86_400_000L))));
            JSONObject qDedParsed = ProviderAllowance.fromQoder(qRawOnlyDed, now);
            ok(qDedParsed != null && !qDedParsed.has("remaining") && qDedParsed.getJSONArray("windows").length() == 1,
                    "225 A-008 parses standalone dedicated package and filters expired one: " + qDedParsed);
            Method safeAllowanceM = GatewayServer.class.getDeclaredMethod("safeAllowance", String.class, JSONObject.class);
            safeAllowanceM.setAccessible(true);
            JSONObject qSafe = (JSONObject) safeAllowanceM.invoke(null, "qoder_cn", qDedParsed);
            ok(qSafe != null && qSafe.getJSONArray("windows").length() == 1
                    && qSafe.getJSONArray("windows").getJSONObject(0).optBoolean("dedicated", false),
                    "225 A-008 safeAllowance preserves sanitized dedicated title instead of dropping: " + qSafe);

            // 5) A-009: ContextGuard.parseSaturatedLong rejects 64-bit wraparound & BigDecimal exponent OOM
            ok(ContextGuard.parseSaturatedLong(new java.math.BigInteger("9223372036854775808"), -1L) == Long.MAX_VALUE,
                    "225 A-009 BigInteger 2^63 saturates to MAX_VALUE without wrapping negative");
            ok(ContextGuard.parseSaturatedLong(new java.math.BigInteger("18446744073709551616"), -1L) == Long.MAX_VALUE,
                    "225 A-009 BigInteger 2^64 saturates to MAX_VALUE without wrapping zero");
            ok(ContextGuard.parseSaturatedLong(new java.math.BigDecimal("1e1000000"), -1L) == Long.MAX_VALUE,
                    "225 A-009 huge BigDecimal exponent saturates without expanding");
            ok(ContextGuard.parseSaturatedLong("1048576", -1L) == 1048576L
                    && ContextGuard.parseSaturatedLong("NaN", -1L) == -1L,
                    "225 A-009 numeric strings and non-numeric rejections aligned");
            ContextGuard.Config satCfg = ContextGuard.Config.fromJson(new JSONObject()
                    .put("maxBodyBytes", new java.math.BigInteger("18446744073709551616"))
                    .put("requestTimeoutSeconds", "240"));
            ok(satCfg.maxBodyBytes == IngressBody.MAX_LIMIT && satCfg.requestTimeoutSeconds == 240,
                    "225 A-009 ContextGuard.Config saturates oversized integer without wraparound");

            // 6) A-011: CooldownFeedback precheck keeps CJK & detects limit; BoundedSseReader invariant
            ok(!CooldownFeedback.limited(0, "{\"choices\":[{\"delta\":{\"content\":\"\\u4e2d\\u6587\"}}]}"),
                    "225 A-011 CooldownFeedback precheck ignores normal escaped CJK frame");
            ok(!CooldownFeedback.limited(0, "[DONE]"), "225 A-011 CooldownFeedback precheck ignores [DONE]");
            ok(CooldownFeedback.limited(0, "{\"error\":{\"type\":\"user_model_rate_limited\"}}"),
                    "225 A-011 CooldownFeedback still detects rate_limit error");
            ok((long) BoundedSseReader.MAX_EVENT_CHARS * BoundedSseReader.BYTES_PER_CHAR <= BoundedSseReader.MAX_ACTIVE_BYTES,
                    "225 A-011 single max event fits inside MAX_ACTIVE_BYTES");

            // 7) A-016: IngressMemoryBudget Lease.shrinkTo + IngressBody rejects leading space & bad trailer
            IngressMemoryBudget.Lease lease = IngressMemoryBudget.acquire(4 * 1024 * 1024L);
            ok(lease != null && IngressMemoryBudget.usedBytes() == 4 * 1024 * 1024L, "225 A-016 lease acquired");
            lease.shrinkTo(1024 * 1024L);
            ok(IngressMemoryBudget.usedBytes() == 1024 * 1024L, "225 A-016 shrinkTo returns excess reservation");
            lease.close();
            ok(IngressMemoryBudget.usedBytes() == 0L, "225 A-016 lease closed cleanly");
            Map<String, String> teHdrs = new HashMap<>();
            teHdrs.put("transfer-encoding", "chunked");
            IngressBody.Result badChunkLead = IngressBody.read(
                    new ByteArrayInputStream(" 1\r\na\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)), teHdrs, "POST", 65536);
            ok(!badChunkLead.ok() && badChunkLead.status == 400, "225 A-030 IngressBody rejects leading space in chunk size");
            IngressBody.Result badTrailer = IngressBody.read(
                    new ByteArrayInputStream("1\r\na\r\n0\r\nBad Trailer\r\n\r\n".getBytes(StandardCharsets.US_ASCII)), teHdrs, "POST", 65536);
            ok(!badTrailer.ok() && badTrailer.status == 400, "225 A-030 IngressBody rejects malformed chunk trailer");

            // 8) A-023: ContextLimitRetry clause scoping + deferred 2xx learn + credential isolation
            ok(ContextLimitRetry.statedOutputCap(
                    "Invalid max_tokens value and please keep messages concise; temperature maximum allowed is 512.", 4096) == 0,
                    "225 A-023 ignores numeric upper bound belonging to another parameter clause");
            ok(ContextLimitRetry.statedOutputCap("max_tokens maximum allowed is 8192 for this model", 16384) == 8192,
                    "225 A-023 extracts same-clause upper bound for output parameter");
            String sc1 = ContextLimitRetry.outputCapScopeKey("openai", "https://api.example", "cred-A", "m1");
            String sc2 = ContextLimitRetry.outputCapScopeKey("openai", "https://api.example", "cred-B", "m1");
            ok(!sc1.equals(sc2) && sc1.startsWith("openai|"), "225 A-023 OutputCap scope key isolates distinct credentials");
            // 400/422 retry that still fails with 422 MUST NOT poison OutputCapMemory or SamplingParamCompat
            JSONObject chatRetryFailCfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "fixture-auth"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("routing", new JSONObject().put("groupsEnabled", false))
                    .put("failover", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "custom-c23").put("name", "Custom C23").put("protocol", "openai")
                            .put("enabled", true).put("baseUrl", "https://unused.invalid")
                            .put("keys", new JSONArray().put("k1"))
                            .put("models", new JSONArray().put("m1"))));
            final AtomicInteger c23Reqs = new AtomicInteger();
            try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
                c23Reqs.incrementAndGet();
                if (n == 1) {
                    return new VendorPolicyGatewayHttpTest.Reply(400, "application/json", "{\"error\":{\"message\":\"max_tokens must be at most 4096\"}}");
                }
                return new VendorPolicyGatewayHttpTest.Reply(422, "application/json", "{\"error\":{\"message\":\"max_tokens maximum allowed is 2048\"}}");
            }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(chatRetryFailCfg, u, false)) {
                JSONObject rq1 = new JSONObject().put("model", "custom-c23/m1").put("stream", false).put("max_tokens", 8192)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
                DeepSeekHarnessGatewayHttpTest.Result rr1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", rq1);
                ok(rr1.status == 422 && c23Reqs.get() == 2, "225 A-023 failed retry returns 422: status=" + rr1.status + " reqs=" + c23Reqs.get());
                DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", rq1);
                ok(u.requests.get(2).body.optInt("max_tokens") == 8192,
                        "225 A-023 failed compat retry never persisted OutputCapMemory: " + u.requests.get(2).body);
            }

            // 9) A-024: absorbUsage recalculates idempotently when subsequent delta changes or clears cache_read_input_tokens
            Method absorbUsage = GatewayServer.class.getDeclaredMethod("absorbUsage", UsageLedger.Row.class, JSONObject.class);
            absorbUsage.setAccessible(true);
            UsageLedger.Row rowD = new UsageLedger.Row();
            rowD.prov = "custom-1";
            rowD.customAnthropicCacheAccounting = new CustomMessagesCacheAccounting();
            rowD.customAnthropicCacheKey = CustomMessagesCacheAccounting.key("custom-1", "https://proxy.example/v1/messages", "claude-4");
            rowD.customAnthropicPromptEstimate = 9800L;
            absorbUsage.invoke(null, rowD, new JSONObject().put("input_tokens", 10000).put("cache_read_input_tokens", 9500));
            ok(rowD.in == 500 && rowD.customAnthropicRawIn == 10000, "225 A-024 initial delta stores raw input and adjusts r.in");
            absorbUsage.invoke(null, rowD, new JSONObject().put("output_tokens", 80).put("cache_read_input_tokens", 9000));
            ok(rowD.in == 1000 && rowD.cacheInputTokens == 10000L && "estimated".equals(rowD.usageSource),
                    "225 A-024 changed cache_read recomputes from rawIn instead of stale r.in; got in=" + rowD.in);
            absorbUsage.invoke(null, rowD, new JSONObject().put("output_tokens", 90).put("cache_read_input_tokens", 0));
            ok(rowD.in == 10000 && !rowD.customAnthropicCacheAdjusted && "known".equals(rowD.usageSource),
                    "225 A-024 cleared cache_read restores rawIn and usageSource=known; got in=" + rowD.in + " src=" + rowD.usageSource);

            // 10) A-031, A-032, A-033, A-037, A-043
            String multiBilling = "x-anthropic-billing-header: foo x-anthropic-billing-header: bar\nkeep";
            ok("keep".equals(AntigravityAuth.cloak(multiBilling).trim()),
                    "225 A-031 multi billing-header on single line stripped cleanly");
            CommercialKeyPool.Decision orgModelDec = CommercialKeyPool.classify(429, "rate_limit",
                    "organization_rate_limit exceeded for per-model bucket", false);
            ok(!orgModelDec.retryKey && orgModelDec.scope == CommercialKeyPool.Scope.PROVIDER,
                    "225 A-032 explicit organization_rate_limit takes PROVIDER precedence over KEY_MODEL");
            CommercialKeyPool.Decision capModelDec = CommercialKeyPool.classify(429, null,
                    "You have exhausted your capacity on this model. Please try later.", false);
            ok(capModelDec.retryKey && capModelDec.scope == CommercialKeyPool.Scope.KEY_MODEL,
                    "225 A-032 model capacity error keeps KEY_MODEL");

            AccountRoutingPolicy arp = new AccountRoutingPolicy();
            JSONObject zeroShort = new JSONObject().put("kind", "allowance").put("scope", "account").put("unit", "percent").put("observedAt", now)
                    .put("windows", new JSONArray()
                            .put(new JSONObject().put("name", "seven_day").put("remainingPercent", 80.0).put("resetAt", now + 48 * 3600_000L))
                            .put(new JSONObject().put("name", "five_hour").put("remainingPercent", 0.0).put("resetAt", now + 3 * 3600_000L)));
            AccountRoutingPolicy.Seat exSeat = new AccountRoutingPolicy.Seat("exhausted", "fp-1");
            arp.observe(exSeat, zeroShort, now);
            java.util.List<AccountRoutingPolicy.Seat> arpSeats = Arrays.asList(
                    exSeat,
                    new AccountRoutingPolicy.Seat("unknown", "fp-2"));
            for (int i = 0; i < 6; i++) {
                RecentUsageScheduler.Lease ls = arp.select("pace", arpSeats, "m", now);
                ok("unknown".equals(ls.target), "225 A-033 pace fallback excludes known exhausted short-window seat");
                ls.cancel();
            }

            // A-017: Antigravity sync-models skips disabled account / returns 403 when all disabled
            JSONObject agAcc1 = new JSONObject().put("id", "ag-s1").put("email", "s1@example.invalid")
                    .put("access", "ACC").put("token", "ACC").put("refresh", "REF").put("enabled", true)
                    .put("project", "p").put("expires", now + 3600000L);
            GatewayServer syncGw = RoutingSetupOfflineTest.server(new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "K"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity").put("protocol", "antigravity")
                            .put("models", new JSONArray()).put("accounts", new JSONArray().put(agAcc1)))));
            RoutingAuditOfflineTest.file(syncGw, dir.resolve("sync_config.json").toFile());
            try {
                syncGw.accountRestStore().markDisabled("antigravity", "ag-s1", "Google", "ToS", now);
                fi.iki.elonen.NanoHTTPD.Response syncResp = Audit53RegressionTest.request(
                        syncGw, "/api/auth/antigravity/sync-models", "POST", "{}");
                ok(syncResp.getStatus().getRequestStatus() == 403
                                && Audit53RegressionTest.body(syncResp).contains("antigravity_account_disabled"),
                        "225 A-017 antigravity sync-models returns 403 when all enabled accounts disabled");
            } finally {
                syncGw.stop();
            }

            // A-043: refreshValueRecordedAsSpent honors account transfer spent tag even if legacyRefreshFenceCorrupt
            String impToken = "ag-imported-rt-spent";
            String impDigest = AccountTransferProtection.digest("antigravity", impToken);
            JSONObject spentCfg = new JSONObject()
                    .put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "K"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity").put("protocol", "antigravity")
                            .put("accounts", new JSONArray().put(new JSONObject().put("id", "ag-sp1")
                                    .put("refresh", impToken)
                                    .put("transferRefreshFences", new JSONObject().put(impDigest, "spent"))))));
            java.nio.file.Path spentDir = dir.resolve("spent-a043-corrupt");
            java.nio.file.Files.createDirectories(spentDir);
            java.nio.file.Files.write(spentDir.resolve("refresh-uncertain.fence"),
                    "corrupt-legacy-line\n".getBytes(StandardCharsets.US_ASCII));
            GatewayServer spentGw = RoutingSetupOfflineTest.server(spentCfg);
            RoutingAuditOfflineTest.file(spentGw, spentDir.resolve("spent_config.json").toFile());
            try {
                Method spentM = GatewayServer.class.getDeclaredMethod("refreshValueRecordedAsSpent", String.class, String.class);
                spentM.setAccessible(true);
                ok(Boolean.TRUE.equals(spentM.invoke(spentGw, "antigravity", impToken)),
                        "225 A-043 honors portable spent tag even when local legacy fence is corrupt");
                ok(!Boolean.TRUE.equals(spentM.invoke(spentGw, "antigravity", "fresh-unspent-token")),
                        "225 A-043 corrupt fence still avoids false lock on unspent token");
            } finally {
                spentGw.stop();
            }
            // 11) A-025: Raccoon 401 -> refresh -> 500/200109 does NOT reuse stale 401 error body
            java.io.File rcCfgFile = dir.resolve("raccoon_config.json").toFile();
            JSONObject rcAcc = new JSONObject().put("id", "rc-a025").put("uid", "rc-uid")
                    .put("type", "oauth").put("source", "browser").put("enabled", true)
                    .put("access", "rc-old-tok").put("token", "rc-old-tok")
                    .put("refresh", "rc-ref-1").put("expires", now + 3600_000L);
            JSONObject rcCfg = new JSONObject().put("setup", new JSONObject().put("done", true))
                    .put("server", new JSONObject().put("authKey", "K"))
                    .put("privacy", new JSONObject().put("enabled", false))
                    .put("failover", new JSONObject().put("enabled", false))
                    .put("providers", new JSONArray().put(new JSONObject().put("id", "raccoon").put("protocol", "openai")
                            .put("enabled", true).put("baseUrl", "https://xiaohuanxiong.com/api/web/llm/v2")
                            .put("models", new JSONArray().put("m1")).put("accounts", new JSONArray().put(rcAcc))));
            GatewayServer rcGw = RoutingSetupOfflineTest.server(rcCfg);
            RoutingAuditOfflineTest.file(rcGw, rcCfgFile);
            try {
                rcGw.setRaccoonRefreshTransportForTests((p, b) -> new RaccoonRefreshService.Response(200,
                        new JSONObject().put("code", 0).put("data", new JSONObject()
                                .put("access_token", "rc-new-tok").put("refresh_token", "rc-ref-2")
                                .put("expires_in", 3600))));
                final AtomicInteger rcCalls = new AtomicInteger();
                rcGw.setVendorConnectionsForTests(u -> {
                    final int step = rcCalls.incrementAndGet();
                    final int stCode = step == 1 ? 401 : 500;
                    final byte[] pay = (step == 1
                            ? "{\"error\":{\"message\":\"stale 401 unauthorized\"}}"
                            : "{\"code\":200109,\"message\":\"restricted account\"}").getBytes(StandardCharsets.UTF_8);
                    return new java.net.HttpURLConnection(new java.net.URL(u)) {
                        @Override public void disconnect() { }
                        @Override public boolean usingProxy() { return false; }
                        @Override public void connect() { }
                        @Override public java.io.OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                        @Override public int getResponseCode() { return stCode; }
                        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(pay); }
                    };
                });
                JSONObject rcReq = new JSONObject().put("model", "raccoon/m1").put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
                fi.iki.elonen.NanoHTTPD.Response rcResp = Audit53RegressionTest.request(
                        rcGw, "/v1/chat/completions", "POST", rcReq.toString());
                String rcBody = Audit53RegressionTest.body(rcResp);
                ok(rcResp.getStatus().getRequestStatus() == 500 && rcCalls.get() == 2
                                && !rcBody.contains("stale 401") && rcBody.contains("200109"),
                        "225 A-025 401 refresh replay clears stale raccoonError and classifies 200109; body=" + rcBody);
            } finally {
                rcGw.stop();
            }

            // 12) A-037 & A-011(ResponsesBridge StringBuilder): 20 MiB image error & tool arguments materialization
            boolean caught20Mb = false;
            try {
                String hugeB64 = String.join("", Collections.nCopies((20 * 1024 * 1024) + 128, "AAAA"));
                WorkBuddyImages.buildUpstreamBody(new JSONObject()
                        .put("image", "data:image/png;base64," + hugeB64), "m", "p", true);
            } catch (WorkBuddyImages.Failure f) {
                caught20Mb = f.getMessage() != null && f.getMessage().contains("20 MiB");
            }
            ok(caught20Mb, "225 A-037 WorkBuddyImages error text reports 20 MiB limit");

            String chatToolSse = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello \",\"reasoning_content\":\"think \",\"tool_calls\":[{\"index\":0,\"id\":\"call_sb\",\"type\":\"function\",\"function\":{\"name\":\"fn\",\"arguments\":\"{\\\"a\\\":\"}}]}}]}\n\n"
                    + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world\",\"reasoning_content\":\"more\",\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"1}\"}}]}}]}\n\n"
                    + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    + "data: [DONE]\n\n";
            try (InputStream rs = ResponsesBridge.chatStreamToResponses(
                    new ByteArrayInputStream(chatToolSse.getBytes(StandardCharsets.UTF_8)), "m")) {
                ByteArrayOutputStream rbo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = rs.read(buf)) != -1; ) rbo.write(buf, 0, n);
                String sseOut = rbo.toString("UTF-8");
                ok(sseOut.contains("response.completed") && sseOut.contains("hello world")
                                && sseOut.contains("think more") && sseOut.contains("\\\"a\\\":1"),
                        "225 A-011 ResponsesBridge StringBuilder materializes text/reasoning/tool arguments accurately");
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild226ReviewFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) A225-01: compressed ingress keeps live buffer capacity within budget & zero leak on close
        byte[] rawJson = ("{\"text\":\"" + new String(new char[65536]).replace('\0', 'A') + "\"}").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzos = new java.util.zip.GZIPOutputStream(gzOut)) {
            gzos.write(rawJson);
        }
        byte[] gzBytes = gzOut.toByteArray();
        Map<String, String> gzHdrs = new HashMap<String, String>();
        gzHdrs.put("content-encoding", "gzip");
        gzHdrs.put("content-length", String.valueOf(gzBytes.length));
        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(gzBytes), gzHdrs, "POST", rawJson.length)) {
            ok(r.ok() && r.bytesRead == rawJson.length && IngressMemoryBudget.usedBytes() == IngressMemoryBudget.allocationBytes(rawJson.length),
                    "226 A225-01 gzip decode settles exact finalAllocation after buffer release: ok=" + r.ok() + " used=" + IngressMemoryBudget.usedBytes());
        }
        ok(IngressMemoryBudget.usedBytes() == 0L, "226 A225-01 zero IngressMemoryBudget leak after close");

        // 2) A225-02: statedOutputCap supports adjacent two-sentence errors while still rejecting cross-parameter numbers
        ok(ContextLimitRetry.statedOutputCap("Invalid max_tokens parameter. The maximum allowed is 8192.", 16384) == 8192,
                "226 A225-02 adjacent two-sentence English output cap extracted");
        ok(ContextLimitRetry.statedOutputCap("参数 max_tokens 无效。不能超过 4096。", 8192) == 4096,
                "226 A225-02 adjacent two-sentence Chinese output cap extracted");
        ok(ContextLimitRetry.statedOutputCap("Invalid max_tokens parameter. Temperature maximum allowed is 512.", 4096) == 0,
                "226 A225-02 cross-parameter second sentence still rejected");
        ok(ContextLimitRetry.statedOutputCap("Invalid temperature. Maximum allowed is 512.", 4096) == 0,
                "226 A225-02 non-output first sentence rejected");
        ok(ContextLimitRetry.statedOutputCap("Invalid max_tokens. Input tokens maximum allowed is 4096.", 8192) == 0,
                "227 A225-02 input_tokens second sentence rejected");

        // 3) A225-06: reconcileAntigravity preserves disabled record when only non-identity metadata changes
        AccountRestStore metaStore = new AccountRestStore();
        metaStore.markDisabled("antigravity", "ag-meta", "Google", "ToS", now);
        metaStore.markDisabled("antigravity", "ag-swap", "Google", "ToS", now);
        JSONObject beforeMeta = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-meta").put("email", "u@example.com").put("refresh", "rt-1").put("label", "Old Label").put("enabled", true))
                        .put(new JSONObject().put("id", "ag-swap").put("email", "b@example.com").put("refresh", "rt-2").put("label", "B")))));
        JSONObject afterMeta = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-meta").put("email", "u@example.com").put("refresh", "rt-1").put("label", "New Label").put("enabled", false).put("tier", "PRO"))
                        .put(new JSONObject().put("id", "ag-swap").put("email", "b@example.com").put("refresh", "rt-2-new").put("label", "B")))));
        AccountRestStore.reconcileAntigravity(metaStore, beforeMeta, afterMeta);
        ok(metaStore.isDisabled("antigravity", "ag-meta", now) && !metaStore.isDisabled("antigravity", "ag-swap", now),
                "226 A225-06 metadata-only restore preserves disabled state while credential change clears it");

        // 4) A225-07: WorkBuddy 11153 retry that still fails MUST NOT persist AfterToolsMemory
        JSONObject wbFailCfg = WorkBuddyCompatibilityGatewayHttpTest.config();
        final AtomicInteger wbReqIdx = new AtomicInteger();
        final AtomicInteger wbNextTurnSawInserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wbReqIdx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 2) {
                return new VendorPolicyGatewayHttpTest.Reply(500, "application/json",
                        "{\"error\":{\"message\":\"upstream failed during 11153 retry\"}}");
            }
            JSONArray msgs = r.body.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wbNextTurnSawInserted.incrementAndGet();
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(wbFailCfg, u, false)) {
            JSONObject reqBody = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                    .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "user").put("content", "hi"))
                            .put(new JSONObject().put("role", "assistant").put("content", "")
                                    .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1").put("type", "function")
                                            .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                            .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "res"))
                            .put(new JSONObject().put("role", "user").put("content", "next")));
            DeepSeekHarnessGatewayHttpTest.Result r1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", reqBody);
            ok(r1.status == 500 && wbReqIdx.get() == 2, "226 A225-07 failed 11153 retry returns 500: status=" + r1.status + " idx=" + wbReqIdx.get());
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", reqBody);
            ok(r2.status == 200 && wbNextTurnSawInserted.get() == 0,
                    "226 A225-07 failed 11153 retry never polluted AfterToolsMemory: inserted=" + wbNextTurnSawInserted.get());
        }

        // 5) A225-08: CommercialKeyPool model-scoped capacity stays KEY_MODEL while generic capacity stays PROVIDER
        CommercialKeyPool.Decision modelCap503 = CommercialKeyPool.classify(503, null,
                "No available capacity for model gpt-5 right now", false);
        ok(modelCap503.retryKey && modelCap503.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "226 A225-08 model-scoped 503 capacity cools KEY_MODEL without hurting sibling models");
        CommercialKeyPool.Decision namedModelCap503 = CommercialKeyPool.classify(503, null,
                "Model claude-3-7-sonnet is currently at capacity", false);
        ok(namedModelCap503.retryKey && namedModelCap503.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "227 A225-08 named-model at-capacity cools KEY_MODEL");
        CommercialKeyPool.Decision genericCap503 = CommercialKeyPool.classify(503, "capacity", "", false);
        ok(!genericCap503.retryKey && genericCap503.routeFallback && genericCap503.scope == CommercialKeyPool.Scope.PROVIDER,
                "226 A225-08 generic unscoped capacity retains PROVIDER scope");
    }

    private static byte[] chunkEncode(byte[] data) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static void testBuild228ReviewFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) A225-01: chunked gzip & chunked plain with bound >> payload shrink exact allocation & leak 0
        byte[] rawJson = ("{\"text\":\"" + new String(new char[51200]).replace('\0', 'B') + "\"}").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzos = new java.util.zip.GZIPOutputStream(gzOut)) {
            gzos.write(rawJson);
        }
        byte[] gzBytes = gzOut.toByteArray();
        Map<String, String> chunkedGzHdrs = new HashMap<String, String>();
        chunkedGzHdrs.put("content-encoding", "gzip");
        chunkedGzHdrs.put("transfer-encoding", "chunked");
        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(chunkEncode(gzBytes)), chunkedGzHdrs, "POST", 1024 * 1024)) {
            ok(r.ok() && r.bytesRead == rawJson.length
                            && IngressMemoryBudget.usedBytes() == IngressMemoryBudget.allocationBytes(rawJson.length),
                    "228 A225-01 chunked gzip with large bound settles exact finalAllocation: ok=" + r.ok() + " used=" + IngressMemoryBudget.usedBytes());
        }
        ok(IngressMemoryBudget.usedBytes() == 0L, "228 A225-01 chunked gzip zero budget leak after close");

        Map<String, String> chunkedPlainHdrs = new HashMap<String, String>();
        chunkedPlainHdrs.put("transfer-encoding", "chunked");
        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(chunkEncode(rawJson)), chunkedPlainHdrs, "POST", 1024 * 1024)) {
            ok(r.ok() && r.bytesRead == rawJson.length
                            && IngressMemoryBudget.usedBytes() == IngressMemoryBudget.allocationBytes(rawJson.length),
                    "228 A225-01 chunked plain with large bound settles exact finalAllocation: ok=" + r.ok() + " used=" + IngressMemoryBudget.usedBytes());
        }
        ok(IngressMemoryBudget.usedBytes() == 0L, "228 A225-01 chunked plain zero budget leak after close");

        // 2) A225-02: call-level cross-sentence assertions on planResponsesCap & planAnthropicCap
        JSONObject respReq = new JSONObject().put("model", "m").put("max_output_tokens", 16384);
        ContextLimitRetry.CapPlan respOk = ContextLimitRetry.planResponsesCap(respReq, 400,
                "{\"error\":{\"message\":\"Invalid max_output_tokens parameter. The maximum allowed is 4096.\"}}",
                null, null, null);
        ok(respOk != null && respOk.learnedStatedCap == 4096 && respOk.payload.getInt("max_output_tokens") == 4096,
                "228 A225-02 planResponsesCap extracts adjacent two-sentence output cap");
        ContextLimitRetry.CapPlan respReject = ContextLimitRetry.planResponsesCap(respReq, 400,
                "{\"error\":{\"message\":\"Invalid max_output_tokens parameter. Input tokens maximum allowed is 4096.\"}}",
                null, null, null);
        ok(respReject == null, "228 A225-02 planResponsesCap rejects cross-parameter input tokens sentence");

        JSONObject anthReq = new JSONObject().put("model", "m").put("max_tokens", 16384);
        ContextLimitRetry.CapPlan anthOk = ContextLimitRetry.planAnthropicCap(anthReq, 400,
                "{\"error\":{\"message\":\"参数 max_tokens 无效。不能超过 4096。\"}}",
                null, null, null);
        ok(anthOk != null && anthOk.learnedStatedCap == 4096 && anthOk.payload.getInt("max_tokens") == 4096,
                "228 A225-02 planAnthropicCap extracts adjacent two-sentence Chinese output cap");
        ContextLimitRetry.CapPlan anthReject = ContextLimitRetry.planAnthropicCap(anthReq, 400,
                "{\"error\":{\"message\":\"Invalid max_tokens. Temperature maximum allowed is 512.\"}}",
                null, null, null);
        ok(anthReject == null, "228 A225-02 planAnthropicCap rejects cross-parameter temperature sentence");

        // 3) A225-06: reconcileAntigravity ignores ephemeral access/token rotation when durable anchor matches
        AccountRestStore rotStore = new AccountRestStore();
        rotStore.markDisabled("antigravity", "ag-rot", "Google", "ToS", now);
        rotStore.markDisabled("antigravity", "ag-swap-ref", "Google", "ToS", now);
        rotStore.markDisabled("antigravity", "ag-bare", "Google", "ToS", now);
        JSONObject beforeRot = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-rot").put("email", "User@Example.com").put("refresh", "rt-same").put("access", "acc-v1").put("token", "tok-v1"))
                        .put(new JSONObject().put("id", "ag-swap-ref").put("email", "b@example.com").put("refresh", "rt-old").put("access", "acc-b1"))
                        .put(new JSONObject().put("id", "ag-bare").put("access", "bare-v1")))));
        JSONObject afterRot = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-rot").put("email", "user@example.com").put("refresh", "rt-same").put("access", "acc-v2").put("token", "tok-v2").put("idToken", "id-v2"))
                        .put(new JSONObject().put("id", "ag-swap-ref").put("email", "b@example.com").put("refresh", "rt-new").put("access", "acc-b1"))
                        .put(new JSONObject().put("id", "ag-bare").put("access", "bare-v2")))));
        AccountRestStore.reconcileAntigravity(rotStore, beforeRot, afterRot);
        ok(rotStore.isDisabled("antigravity", "ag-rot", now),
                "228 A225-06 ephemeral access/token rotation & email case diff preserves 30-day disabled record");
        ok(!rotStore.isDisabled("antigravity", "ag-swap-ref", now),
                "228 A225-06 durable refresh token change clears 30-day disabled record");
        ok(!rotStore.isDisabled("antigravity", "ag-bare", now),
                "228 A225-06 bare-token account without durable anchor still clears disabled record on token swap");

        // 4) A225-07: WorkBuddy 11153 retry returning 302 redirect OR non-stream aggregation failure MUST NOT write AfterToolsMemory
        JSONObject wbReq = new JSONObject().put("model", "workbuddy/m").put("stream", false)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "hi"))
                        .put(new JSONObject().put("role", "assistant").put("content", "")
                                .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1").put("type", "function")
                                        .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "res"))
                        .put(new JSONObject().put("role", "user").put("content", "next")));

        // 4a) 302 redirect on 11153 retry
        final AtomicInteger wb302Idx = new AtomicInteger();
        final AtomicInteger wb302Inserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wb302Idx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 2) {
                return new VendorPolicyGatewayHttpTest.Reply(302, "text/plain", "Found");
            }
            JSONArray msgs = r.body.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wb302Inserted.incrementAndGet();
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(WorkBuddyCompatibilityGatewayHttpTest.config(), u, false)) {
            DeepSeekHarnessGatewayHttpTest.Result r1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbReq);
            ok(r1.status != 200 && wb302Idx.get() == 2,
                    "228 A225-07 302 redirect on 11153 retry does not succeed: status=" + r1.status + " idx=" + wb302Idx.get());
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbReq);
            ok(r2.status == 200 && wb302Inserted.get() == 0,
                    "228 A225-07 302 redirect on 11153 retry never polluted AfterToolsMemory: inserted=" + wb302Inserted.get());
        }

        // 4b) 200 SSE mid-stream error / aggregation failure on non-stream 11153 retry
        final AtomicInteger wbAggIdx = new AtomicInteger();
        final AtomicInteger wbAggInserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wbAggIdx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 2) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream",
                        "data: {\"error\":{\"message\":\"stream aborted mid-flight\"}}\n\n");
            }
            JSONArray msgs = r.body.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wbAggInserted.incrementAndGet();
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(WorkBuddyCompatibilityGatewayHttpTest.config(), u, false)) {
            DeepSeekHarnessGatewayHttpTest.Result r1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbReq);
            ok(r1.status >= 500 && wbAggIdx.get() == 2,
                    "228 A225-07 non-stream SSE error chunk fails aggregation: status=" + r1.status + " idx=" + wbAggIdx.get());
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbReq);
            ok(r2.status == 200 && wbAggInserted.get() == 0,
                    "228 A225-07 failed non-stream aggregation never polluted AfterToolsMemory: inserted=" + wbAggInserted.get());
        }

        // 5) A225-08: CommercialKeyPool quoted/backticked model & requested model / model_at_capacity
        CommercialKeyPool.Decision quotedCap = CommercialKeyPool.classify(503, null,
                "Model 'claude-3-7-sonnet' is currently at capacity", false);
        ok(quotedCap.retryKey && quotedCap.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "228 A225-08 single-quoted model at capacity cools KEY_MODEL");
        CommercialKeyPool.Decision backtickCap = CommercialKeyPool.classify(503, null,
                "Model `gpt-5` is at capacity", false);
        ok(backtickCap.retryKey && backtickCap.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "228 A225-08 backticked model at capacity cools KEY_MODEL");
        CommercialKeyPool.Decision requestedModelCap = CommercialKeyPool.classify(503, null,
                "Insufficient capacity for the requested model right now", false);
        ok(requestedModelCap.retryKey && requestedModelCap.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "228 A225-08 requested model capacity cools KEY_MODEL");
        CommercialKeyPool.Decision codeModelCap = CommercialKeyPool.classify(503, "model_at_capacity", "", false);
        ok(codeModelCap.retryKey && codeModelCap.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "228 A225-08 model_at_capacity error code cools KEY_MODEL");
    }

    private static void testBuild229ReviewFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) A225-02: call-level planChatCap cross-sentence positive & cross-parameter negative
        JSONObject chatReq = new JSONObject().put("model", "m").put("max_tokens", 16384)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        ContextLimitRetry.CapPlan chatOk = ContextLimitRetry.planChatCap(chatReq, 400,
                "{\"error\":{\"message\":\"Invalid max_tokens parameter. The maximum allowed is 4096.\"}}",
                null, null, null);
        ok(chatOk != null && chatOk.learnedStatedCap == 4096 && chatOk.payload.getInt("max_tokens") == 4096,
                "229 A225-02 planChatCap extracts adjacent two-sentence English output cap");
        ContextLimitRetry.CapPlan chatReject = ContextLimitRetry.planChatCap(chatReq, 400,
                "{\"error\":{\"message\":\"Invalid max_tokens parameter. Temperature maximum allowed is 512.\"}}",
                null, null, null);
        ok(chatReject == null, "229 A225-02 planChatCap rejects cross-parameter second sentence");

        // 2) A225-06: Antigravity anchor backfill/omission preserves disabled; anchor loss / disjoint / baseUrl change clears
        AccountRestStore agStore = new AccountRestStore();
        for (String id : new String[]{"ag-backfill", "ag-omit", "ag-type-omit", "ag-loss", "ag-disjoint", "ag-url"}) {
            agStore.markDisabled("antigravity", id, "Google", "ToS", now);
        }
        JSONObject beforeAg = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-backfill").put("email", "u1@example.com").put("refresh", "rt-1"))
                        .put(new JSONObject().put("id", "ag-omit").put("email", "u2@example.com").put("refresh", "rt-2").put("managedProjectId", "mp-2").put("project", "p-2"))
                        .put(new JSONObject().put("id", "ag-type-omit").put("email", "u3@example.com").put("type", "oauth"))
                        .put(new JSONObject().put("id", "ag-loss").put("refresh", "rt-4").put("access", "acc-4"))
                        .put(new JSONObject().put("id", "ag-disjoint").put("email", "u5@example.com"))
                        .put(new JSONObject().put("id", "ag-url").put("email", "u6@example.com").put("refresh", "rt-6")))));
        JSONObject afterAg = new JSONObject().put("providers", new JSONArray().put(new JSONObject().put("id", "antigravity")
                .put("accounts", new JSONArray()
                        .put(new JSONObject().put("id", "ag-backfill").put("email", "u1@example.com").put("refresh", "rt-1").put("managedProjectId", "mp-1").put("uid", "uid-1"))
                        .put(new JSONObject().put("id", "ag-omit").put("email", "u2@example.com").put("refresh", "rt-2"))
                        .put(new JSONObject().put("id", "ag-type-omit").put("email", "u3@example.com"))
                        .put(new JSONObject().put("id", "ag-loss").put("access", "acc-4"))
                        .put(new JSONObject().put("id", "ag-disjoint").put("refresh", "rt-5"))
                        .put(new JSONObject().put("id", "ag-url").put("email", "u6@example.com").put("refresh", "rt-6").put("baseUrl", "https://proxy.example")))));
        AccountRestStore.reconcileAntigravity(agStore, beforeAg, afterAg);
        ok(agStore.isDisabled("antigravity", "ag-backfill", now),
                "229 A225-06 backfilling managedProjectId/uid preserves disabled record");
        ok(agStore.isDisabled("antigravity", "ag-omit", now),
                "229 A225-06 restoring older backup omitting managedProjectId/project preserves disabled record");
        ok(agStore.isDisabled("antigravity", "ag-type-omit", now),
                "229 A225-06 omitting default type while email matches preserves disabled record");
        ok(!agStore.isDisabled("antigravity", "ag-loss", now),
                "229 A225-06 single-side complete anchor loss clears disabled record");
        ok(!agStore.isDisabled("antigravity", "ag-disjoint", now),
                "229 A225-06 disjoint anchor keys with zero overlap clears disabled record");
        ok(!agStore.isDisabled("antigravity", "ag-url", now),
                "229 A225-06 explicit baseUrl endpoint change clears disabled record");

        // 3) A225-07: Streaming WorkBuddy 11153 retry commits AfterToolsMemory ONLY after valid terminal finish_reason
        JSONObject wbStreamReq = new JSONObject().put("model", "workbuddy/m").put("stream", true)
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "user").put("content", "hi"))
                        .put(new JSONObject().put("role", "assistant").put("content", "")
                                .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "c1").put("type", "function")
                                        .put("function", new JSONObject().put("name", "ping").put("arguments", "{}")))))
                        .put(new JSONObject().put("role", "tool").put("tool_call_id", "c1").put("content", "res"))
                        .put(new JSONObject().put("role", "user").put("content", "next")));

        // 3a) Truncated stream (no finish_reason) MUST NOT write AfterToolsMemory
        final AtomicInteger wbTruncIdx = new AtomicInteger();
        final AtomicInteger wbTruncInserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wbTruncIdx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 2) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream",
                        "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"}}]}\n\n");
            }
            JSONArray msgs = r.body.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wbTruncInserted.incrementAndGet();
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(WorkBuddyCompatibilityGatewayHttpTest.config(), u, false)) {
            DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            ok(r2.status == 200 && wbTruncInserted.get() == 0,
                    "229 A225-07 truncated streaming 11153 retry never polluted AfterToolsMemory: inserted=" + wbTruncInserted.get());
        }

        // 3b) Mid-stream error chunk MUST NOT write AfterToolsMemory
        final AtomicInteger wbErrIdx = new AtomicInteger();
        final AtomicInteger wbErrInserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wbErrIdx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 2) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream",
                        "data: {\"error\":{\"message\":\"stream error\"}}\n\n"
                                + "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n");
            }
            JSONArray msgs = r.body.optJSONArray("messages");
            if (msgs != null) {
                for (int i = 1; i + 1 < msgs.length(); i++) {
                    if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                            && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                            && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                        wbErrInserted.incrementAndGet();
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(WorkBuddyCompatibilityGatewayHttpTest.config(), u, false)) {
            DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            ok(r2.status == 200 && wbErrInserted.get() == 0,
                    "229 A225-07 streaming 11153 retry with error frame never polluted AfterToolsMemory: inserted=" + wbErrInserted.get());
        }

        // 3c) Clean terminal finish_reason DOES commit AfterToolsMemory for next turn
        final AtomicInteger wbOkIdx = new AtomicInteger();
        final AtomicInteger wbOkInserted = new AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            int idx = wbOkIdx.incrementAndGet();
            if (idx == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(400, "application/json",
                        "{\"code\":11153,\"msg\":\"invalid role sequence\"}");
            }
            if (idx == 3) {
                JSONArray msgs = r.body.optJSONArray("messages");
                if (msgs != null) {
                    for (int i = 1; i + 1 < msgs.length(); i++) {
                        if ("tool".equals(msgs.getJSONObject(i - 1).optString("role"))
                                && "assistant".equals(msgs.getJSONObject(i).optString("role"))
                                && "user".equals(msgs.getJSONObject(i + 1).optString("role"))) {
                            wbOkInserted.incrementAndGet();
                        }
                    }
                }
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse());
        }); VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(WorkBuddyCompatibilityGatewayHttpTest.config(), u, false)) {
            DeepSeekHarnessGatewayHttpTest.Result r1 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            DeepSeekHarnessGatewayHttpTest.Result r2 = DeepSeekHarnessGatewayHttpTest.post(g.getListeningPort(), "/v1/chat/completions", wbStreamReq);
            ok(r1.status == 200 && r2.status == 200 && wbOkInserted.get() == 1,
                    "229 A225-07 clean terminal streaming 11153 retry commits AfterToolsMemory for next turn: inserted=" + wbOkInserted.get());
        }

        // 4) A225-08: generic overloaded/service unavailable wrappers do NOT steal modelCapacity from KEY_MODEL;
        // explicit org/shared quota STILL wins PROVIDER, and colon/equals/+/@ model names match
        CommercialKeyPool.Decision wrappedSu = CommercialKeyPool.classify(503, null,
                "{\"error\":{\"type\":\"service_unavailable\",\"message\":\"Service unavailable: Model 'claude-3-7-sonnet' is currently at capacity\"}}", false);
        ok(wrappedSu.retryKey && wrappedSu.routeFallback && wrappedSu.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "229 A225-08 service unavailable wrapper does not steal model capacity from KEY_MODEL");
        CommercialKeyPool.Decision wrappedOv = CommercialKeyPool.classify(503, null,
                "{\"error\":{\"type\":\"overloaded_error\",\"message\":\"No available capacity for model gpt-5\"}}", false);
        ok(wrappedOv.retryKey && wrappedOv.routeFallback && wrappedOv.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "229 A225-08 overloaded wrapper does not steal model capacity from KEY_MODEL");
        CommercialKeyPool.Decision colonAtModel = CommercialKeyPool.classify(503, null,
                "model: gemini-2.5-pro@001 is at capacity", false);
        ok(colonAtModel.retryKey && colonAtModel.routeFallback && colonAtModel.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "229 A225-08 colon and @ in model name cools KEY_MODEL");
        CommercialKeyPool.Decision eqPlusModel = CommercialKeyPool.classify(503, null,
                "model=qwen-plus+thinking is out of capacity", false);
        ok(eqPlusModel.retryKey && eqPlusModel.routeFallback && eqPlusModel.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "229 A225-08 equals and + in model name cools KEY_MODEL");
        CommercialKeyPool.Decision orgWins = CommercialKeyPool.classify(429, null,
                "organization_rate_limit: No available capacity for model gpt-5", false);
        ok(!orgWins.retryKey && orgWins.routeFallback && orgWins.scope == CommercialKeyPool.Scope.PROVIDER,
                "229 A225-08 explicit organization_rate_limit still overrides model capacity to PROVIDER");
        CommercialKeyPool.Decision plainOverloaded = CommercialKeyPool.classify(503, null,
                "{\"error\":{\"type\":\"overloaded_error\",\"message\":\"Service unavailable\"}}", false);
        ok(!plainOverloaded.retryKey && plainOverloaded.routeFallback && plainOverloaded.scope == CommercialKeyPool.Scope.PROVIDER,
                "229 A225-08 unscoped overloaded/service unavailable still cools PROVIDER");
    }

    private static void testBuild230WorkBuddyPlanBFixes() throws Exception {
        long now = System.currentTimeMillis();
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("build230-wb-planb-");
        try {
            // 1) Transient HTTP 429/502/503 edge refusal releases reservation fence (no permanent lock) & retries cleanly
            java.nio.file.Path f503 = dir.resolve("wb-503.json");
            JSONObject acc503 = new JSONObject().put("id", "wb-503").put("name", "WB503").put("enabled", true)
                    .put("type", "oauth").put("uid", "u-503").put("domain", "copilot.tencent.com")
                    .put("access", "old-503").put("token", "old-503").put("refresh", "rt-503")
                    .put("expires", now - 1000L).put("refreshExpiresAt", now + 86400_000L);
            GatewayServer gw503 = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(
                    new JSONObject().put("id", "workbuddy").put("protocol", "openai").put("enabled", true)
                            .put("baseUrl", "https://copilot.tencent.com/v2").put("models", new JSONArray().put("auto"))
                            .put("accounts", new JSONArray().put(acc503)))), f503);
            final AtomicInteger calls503 = new AtomicInteger();
            gw503.setTokenRefreshForTests((snap, force) -> {
                int step = calls503.incrementAndGet();
                if (step == 1) throw new WorkBuddyAuth.Failure("refresh HTTP 503", false, 503, 0, false);
                if (step == 2) throw new WorkBuddyAuth.Failure("refresh HTTP 429", false, 429, 0, false);
                return WorkBuddyAuth.merge(snap, new JSONObject().put("accessToken", "new-503").put("refreshToken", "rt-503-new").put("expiresIn", 3600));
            });
            try {
                for (int i = 0; i < 2; i++) {
                    try {
                        MultiAccountGatewayOfflineTest.invoke(gw503, "ensureStoredToken",
                                new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", acc503, null);
                        ok(false, "expected transient 503/429 failure on step " + (i + 1));
                    } catch (WorkBuddyAuth.Failure expected) {
                        ok(expected.transientEdgeRefusal, "230 transient 503/429 throws Failure with transientEdgeRefusal");
                    }
                    boolean fenced = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                            gw503, "refreshFenceHit", new Class<?>[]{String.class, String.class}, "workbuddy", "rt-503");
                    ok(!fenced, "230 HTTP 503/429 must release reservation fence instead of locking account");
                }
                JSONObject okAfter503 = (JSONObject) MultiAccountGatewayOfflineTest.invoke(gw503, "ensureStoredToken",
                        new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", acc503, null);
                ok("new-503".equals(okAfter503.optString("access")) && calls503.get() == 3,
                        "230 WorkBuddy recovers cleanly after transient 503/429: " + okAfter503);
            } finally {
                gw503.stop();
            }

            // 2) Explicit 401/12153/invalid_grant immediately promotes to SPENT(s) -> zero wasted recovery probe
            java.nio.file.Path f12153 = dir.resolve("wb-12153.json");
            JSONObject acc12153 = new JSONObject().put("id", "wb-12153").put("name", "WB12153").put("enabled", true)
                    .put("type", "oauth").put("uid", "u-12153").put("domain", "copilot.tencent.com")
                    .put("access", "old-12153").put("token", "old-12153").put("refresh", "rt-12153")
                    .put("expires", now - 1000L).put("refreshExpiresAt", now + 86400_000L);
            GatewayServer gw12153 = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(
                    new JSONObject().put("id", "workbuddy").put("protocol", "openai").put("enabled", true)
                            .put("baseUrl", "https://copilot.tencent.com/v2").put("models", new JSONArray().put("auto"))
                            .put("accounts", new JSONArray().put(acc12153)))), f12153);
            final AtomicInteger calls12153 = new AtomicInteger();
            gw12153.setTokenRefreshForTests((snap, force) -> {
                calls12153.incrementAndGet();
                throw new WorkBuddyAuth.Failure("refresh HTTP 401 code 12153", false, 401, 12153, true);
            });
            try {
                for (int i = 0; i < 2; i++) {
                    try {
                        MultiAccountGatewayOfflineTest.invoke(gw12153, "ensureStoredToken",
                                new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", acc12153, null);
                        ok(false, "expected 12153 refusal");
                    } catch (java.io.IOException expected) {
                        ok(i == 0 ? (expected instanceof WorkBuddyAuth.Failure) : (expected instanceof GatewayServer.RefreshUncertain),
                                "230 12153 failure propagated cleanly on attempt " + i + ": " + expected);
                    }
                }
                ok(calls12153.get() == 1, "230 explicit 401/12153 promotes directly to SPENT(s) with zero second probe: " + calls12153.get());
                boolean isSpent = (Boolean) MultiAccountGatewayOfflineTest.invoke(
                        gw12153, "refreshValueRecordedAsSpent", new Class<?>[]{String.class, String.class}, "workbuddy", "rt-12153");
                ok(isSpent, "230 12153 recorded durably as SPENT(s)");
            } finally {
                gw12153.stop();
            }

            // 3) Legacy/pre-upgrade UNKNOWN(u) fence entry rescued by Plan B 1-time recovery probe (even after a 503!)
            java.nio.file.Path uDir = java.nio.file.Files.createDirectory(dir.resolve("wb-u-rescue"));
            java.nio.file.Path fU = uDir.resolve("config.json");
            String legacyDigest = AccountTransferProtection.digest("workbuddy", "rt-legacy-u");
            java.nio.file.Files.write(uDir.resolve("refresh-uncertain.workbuddy.fence"),
                    ("u workbuddy " + legacyDigest + "\n").getBytes(StandardCharsets.US_ASCII));
            JSONObject accU = new JSONObject().put("id", "wb-u").put("name", "WBU").put("enabled", true)
                    .put("type", "oauth").put("uid", "u-u").put("domain", "copilot.tencent.com")
                    .put("access", "old-u").put("token", "old-u").put("refresh", "rt-legacy-u")
                    .put("expires", now - 1000L).put("refreshExpiresAt", now + 86400_000L);
            GatewayServer gwU = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(
                    new JSONObject().put("id", "workbuddy").put("protocol", "openai").put("enabled", true)
                            .put("baseUrl", "https://copilot.tencent.com/v2").put("models", new JSONArray().put("auto"))
                            .put("accounts", new JSONArray().put(accU)))), fU);
            final AtomicInteger callsU = new AtomicInteger();
            gwU.setTokenRefreshForTests((snap, force) -> {
                if (callsU.incrementAndGet() == 1) {
                    throw new WorkBuddyAuth.Failure("refresh HTTP 502", false, 502, 0, false);
                }
                return WorkBuddyAuth.merge(snap, new JSONObject().put("accessToken", "rescued-u").put("refreshToken", "rt-rescued-u").put("expiresIn", 3600));
            });
            try {
                try {
                    MultiAccountGatewayOfflineTest.invoke(gwU, "ensureStoredToken",
                            new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", accU, null);
                    ok(false, "expected 502 on first probe");
                } catch (WorkBuddyAuth.Failure expected) {
                    ok(expected.transientEdgeRefusal, "230 502 on u-probe propagates transient Failure");
                }
                JSONObject rescued = (JSONObject) MultiAccountGatewayOfflineTest.invoke(gwU, "ensureStoredToken",
                        new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", accU, null);
                ok("rescued-u".equals(rescued.optString("access")) && "rt-rescued-u".equals(rescued.optString("refresh")),
                        "230 legacy u-fenced WorkBuddy rescued cleanly without burning probe on 502: " + rescued);
            } finally {
                gwU.stop();
            }

            // 4) SPENT(s) fence entry remains 100% permanently blocked (zero probe)
            java.nio.file.Path sDir = java.nio.file.Files.createDirectory(dir.resolve("wb-s-blocked"));
            java.nio.file.Path fS = sDir.resolve("config.json");
            String spentDigest = AccountTransferProtection.digest("workbuddy", "rt-already-s");
            java.nio.file.Files.write(sDir.resolve("refresh-uncertain.workbuddy.fence"),
                    ("s workbuddy " + spentDigest + "\n").getBytes(StandardCharsets.US_ASCII));
            JSONObject accS = new JSONObject().put("id", "wb-s").put("name", "WBS").put("enabled", true)
                    .put("type", "oauth").put("uid", "u-s").put("domain", "copilot.tencent.com")
                    .put("access", "old-s").put("token", "old-s").put("refresh", "rt-already-s")
                    .put("expires", now - 1000L).put("refreshExpiresAt", now + 86400_000L);
            GatewayServer gwS = MultiAccountGatewayOfflineTest.gateway(MultiAccountGatewayOfflineTest.config(new JSONArray().put(
                    new JSONObject().put("id", "workbuddy").put("protocol", "openai").put("enabled", true)
                            .put("baseUrl", "https://copilot.tencent.com/v2").put("models", new JSONArray().put("auto"))
                            .put("accounts", new JSONArray().put(accS)))), fS);
            final AtomicInteger callsS = new AtomicInteger();
            gwS.setTokenRefreshForTests((snap, force) -> { callsS.incrementAndGet(); return snap; });
            try {
                try {
                    MultiAccountGatewayOfflineTest.invoke(gwS, "ensureStoredToken",
                            new Class<?>[]{String.class, JSONObject.class, String.class}, "workbuddy", accS, null);
                    ok(false, "SPENT(s) must stay permanently blocked");
                } catch (GatewayServer.RefreshUncertain expected) {
                    ok(true, "230 SPENT(s) throws RefreshUncertain");
                }
                ok(callsS.get() == 0, "230 SPENT(s) never sends upstream exchange");
            } finally {
                gwS.stop();
            }

            // 5) Chat 401 with stripped WWW-Authenticate header + explicit invalid_token body recovers once; bare proxy_401 does NOT
            ok(WorkBuddyAuth.isExplicitInvalidToken("Bearer realm=\"copilot\", error=\"invalid_token\"", null),
                    "230 header invalid_token recognized");
            ok(WorkBuddyAuth.isExplicitInvalidToken(null, "{\"error\":{\"message\":\"invalid_token\"}}"),
                    "230 body invalid_token recognized when proxy strips header");
            ok(WorkBuddyAuth.isExplicitInvalidToken(null, "{\"msg\":\"token expired\"}"),
                    "230 body token expired recognized");
            ok(!WorkBuddyAuth.isExplicitInvalidToken(null, "{\"error\":\"proxy_401\"}"),
                    "230 bare proxy_401 stays blocked from blind refresh");

            // 6) Cloud-hosted enterprise refreshOrigin allowlist vs iOA/personal/untrusted
            ok("https://acme.sso.copilot.tencent.com".equals(WorkBuddyAuth.refreshOrigin("workbuddy",
                    new JSONObject().put("domain", "acme.sso.copilot.tencent.com"))),
                    "230 cloud-hosted enterprise domain routed to enterprise host");
            ok("https://copilot.tencent.com".equals(WorkBuddyAuth.refreshOrigin("workbuddy",
                    new JSONObject().put("domain", "tencent.sso.copilot.tencent.com"))),
                    "230 Tencent iOA stays on copilot.tencent.com");
            ok("https://copilot.tencent.com".equals(WorkBuddyAuth.refreshOrigin("workbuddy",
                    new JSONObject().put("domain", "evil.example.com"))),
                    "230 untrusted domain never escapes copilot.tencent.com");

            // 7) NetworkPolicy.connectTunnel multi-IP DNS fallback skips unreachable 1st IP and succeeds on 2nd IP
            try (java.net.ServerSocket listener = new java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))) {
                int port = listener.getLocalPort();
                java.net.ServerSocket closedSock = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
                closedSock.close();
                BoundedDns.Resolver prevRes = BoundedDns.resolver;
                // 198.51.100.1 (TEST-NET-2) is unroutable/times out or fails; loopback succeeds as 2nd IP
                BoundedDns.resolver = host -> new java.net.InetAddress[]{
                        java.net.InetAddress.getByName("198.51.100.1"),
                        java.net.InetAddress.getByName("127.0.0.1")
                };
                try {
                    try (java.net.Socket s = NetworkPolicy.capture().connectTunnel("fallback.example.test", port, 3000, 3000)) {
                        ok(s.isConnected() && s.getPort() == port, "230 connectTunnel falls back to 2nd resolved IP");
                    }
                } finally {
                    BoundedDns.resolver = prevRes;
                }
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static String syntheticJwt(long expEpochSec) {
        String header = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String payload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"exp\":" + expEpochSec + "}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".sig";
    }

    private static void testBuild231MultiProviderAntiDisconnectFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) Codex: accessToken JWT exp takes priority over stale idToken exp
        long futureSec = (now / 1000L) + 7200L;
        long staleSec = (now / 1000L) - 3600L;
        long resolvedCodex = CodexAuth.extractAccessExpiresAtMs(syntheticJwt(futureSec), syntheticJwt(staleSec), 0L);
        ok(resolvedCodex == futureSec * 1000L, "231 Codex expiresAt prefers accessToken JWT exp over stale idToken exp");
        long fallbackIdExp = CodexAuth.extractAccessExpiresAtMs("opaque-no-jwt", syntheticJwt(futureSec), 0L);
        ok(fallbackIdExp == futureSec * 1000L, "231 Codex expiresAt falls back to idToken exp when accessToken has no exp");

        // 2) Copilot: Retry-After / X-Ratelimit-Reset / ToS 403 cooldown parsing
        ok(CopilotAuth.parseExchangeCooldownMs(429, "120", null, "", now) == 120_000L,
                "231 Copilot parses Retry-After header");
        ok(CopilotAuth.parseExchangeCooldownMs(403, null, Long.toString((now / 1000L) + 600L), "", now) >= 590_000L,
                "231 Copilot parses X-Ratelimit-Reset header");
        ok(CopilotAuth.parseExchangeCooldownMs(403, null, null, "violates terms of service", now) == 3_600_000L,
                "231 Copilot applies 1h cooldown on 403 ToS");
        ok(CopilotAuth.parseExchangeCooldownMs(403, null, null, "forbidden", now) == 300_000L,
                "231 Copilot applies 5m cooldown on generic 403");

        // 3) WorkBuddy: HTTP 408/500/504 classified as transientEdgeRefusal
        ok(new WorkBuddyAuth.Failure("http 500", false, 500, 0, false).transientEdgeRefusal,
                "231 WorkBuddy HTTP 500 is transientEdgeRefusal");
        ok(new WorkBuddyAuth.Failure("http 504", false, 504, 0, false).transientEdgeRefusal,
                "231 WorkBuddy HTTP 504 is transientEdgeRefusal");
        ok(new WorkBuddyAuth.Failure("http 408", false, 408, 0, false).transientEdgeRefusal,
                "231 WorkBuddy HTTP 408 is transientEdgeRefusal");
        ok(!new WorkBuddyAuth.Failure("http 401", false, 401, 12153, true).transientEdgeRefusal,
                "231 WorkBuddy HTTP 401/12153 is never transientEdgeRefusal");

        // 4) DoubaoWork: Set-Cookie merge deduplicates, ignores deleted/attributes, returns null when unchanged
        String mergedCookie = DoubaoWorkAuth.mergeSetCookies(
                "sessionid=old1; ttwid=keep1",
                Arrays.asList("sessionid=new2; Path=/; HttpOnly; Secure", "sessionid_ss=ss2; Path=/", "empty_key=; Path=/", "gone=deleted; Max-Age=0"));
        ok(mergedCookie != null && mergedCookie.contains("sessionid=new2") && mergedCookie.contains("ttwid=keep1")
                && mergedCookie.contains("sessionid_ss=ss2") && !mergedCookie.contains("empty_key=") && !mergedCookie.contains("gone=deleted"),
                "231 DoubaoWork mergeSetCookies updates changed cookies and preserves untouched ones");
        ok(DoubaoWorkAuth.mergeSetCookies(mergedCookie, Collections.singletonList("sessionid=new2; Path=/")) == null,
                "231 DoubaoWork mergeSetCookies returns null when effective cookies unchanged");

        // 5) ZCode: API-24 JWT expiry check + PAT backoff handles generic non-ServiceException network error
        ok(ZCodeAuth.isJwtExpired(syntheticJwt(staleSec), now), "231 ZCode isJwtExpired detects expired JWT");
        ok(!ZCodeAuth.isJwtExpired(syntheticJwt(futureSec), now), "231 ZCode isJwtExpired accepts valid JWT");
        ok(!ZCodeAuth.isJwtExpired("opaque-non-jwt", now), "231 ZCode isJwtExpired conservatively allows non-JWT");
        JSONObject patAcc = new JSONObject()
                .put("pat", true)
                .put("patOrigin", ZCodeAuth.BIGMODEL_API)
                .put("patOrg", "org-231").put("patProject", "proj-231")
                .put("patApiKeyId", "ak-231").put("bizToken", "biz-231-" + now);
        final AtomicInteger patCalls = new AtomicInteger();
        final long[] patClock = { now };
        ZCodeAuth.PatTransport patTransport = (url, headers, body) -> {
            int n = patCalls.incrementAndGet();
            if (n == 1) {
                return new JSONObject().put("accessToken", "pat-live-231").put("expiresIn", 600);
            }
            // Production callEnvelope wraps IOException into generic Exception (not ServiceException)
            throw new Exception("simulated wrapped network timeout");
        };
        String pat1 = ZCodeAuth.resolveAccountKey(patAcc, () -> patClock[0], patTransport);
        ok("pat-live-231".equals(pat1), "231 ZCode PAT initial fetch succeeds");
        patClock[0] = now + 540_000L; // inside 2m renew lead, still 60s before expiry
        String pat2 = ZCodeAuth.resolveAccountKey(patAcc, () -> patClock[0], patTransport);
        ok("pat-live-231".equals(pat2) && patCalls.get() == 2,
                "231 ZCode PAT reuses unexpired cached key on generic wrapped network Exception");

        // 6) Trae: a transient HTTP response cannot prove a rotating refresh ticket remained unused
        JSONObject traeAcc = new JSONObject().put("id", "trae-231").put("generation", "1").put("enabled", true)
                .put("token", "jwt-still-valid").put("refresh", "rt-231").put("expires", now + 120_000L);
        final JSONObject[] traeStoreBox = { new JSONObject(traeAcc.toString()) };
        TraeAccounts.Store traeStore = new TraeAccounts.Store() {
            public synchronized JSONObject current(String id) throws Exception { return new JSONObject(traeStoreBox[0].toString()); }
            public synchronized void replace(String id, JSONObject expected, JSONObject next) throws Exception {
                if (!traeStoreBox[0].toString().equals(expected.toString())) throw new IllegalStateException("cas");
                traeStoreBox[0] = new JSONObject(next.toString());
            }
        };
        TraeAccounts traeMgr = new TraeAccounts((a, n, r) -> { throw new TraeAuth.Failure("transient_http", "BROWSER_HTTP_502"); });
        boolean refreshUnconfirmed = false;
        try {
            traeMgr.lease("trae-231", traeStore, null, null);
        } catch (TraeAuth.Failure failure) {
            refreshUnconfirmed = "transient_http".equals(failure.code);
        }
        ok(refreshUnconfirmed && "pending".equals(traeStoreBox[0].optString("refreshState"))
                        && "jwt-still-valid".equals(traeStoreBox[0].optString("token")),
                "231 Trae transient HTTP refresh retains the pending fence and original token");

        // 7) MiniMaxLifecycle: TRANSIENT_REFUSAL (502/429) does NOT poison entry
        MiniMaxLifecycle mmLc = new MiniMaxLifecycle(() -> now);
        mmLc.register("mm-231", new MiniMaxLifecycle.Credentials("acc-1", "rt-1", now + 60_000L));
        MiniMaxLifecycle.Lease mmLease = mmLc.acquire("mm-231");
        boolean gotTransient = false;
        try {
            mmLc.refresh(mmLease, true, 0L, old -> {
                throw MiniMaxAuth.RefreshFailure.transientRefusal(502, "HTTP 502");
            }, (id, g, o, n) -> true);
        } catch (MiniMaxAuth.RefreshFailure rf) {
            gotTransient = rf.kind == MiniMaxAuth.RefreshFailure.Kind.TRANSIENT_REFUSAL && rf.fenceReleasable();
        }
        ok(gotTransient && mmLc.isCurrent(mmLease), "231 MiniMaxLifecycle stays unpoisoned on TRANSIENT_REFUSAL 502");

        // 8) Loomy: saveLoomyAccount updates existing account in place when uid matches
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-231-fixes-");
        try {
            java.nio.file.Path cfgPath = dir.resolve("config.json");
            JSONObject initial = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "loomy").put("enabled", true).put("accounts", new JSONArray())));
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(initial, cfgPath);
            try {
                Method saveLoomy = GatewayServer.class.getDeclaredMethod("saveLoomyAccount", String.class, String.class, String.class);
                saveLoomy.setAccessible(true);
                String id1 = (String) saveLoomy.invoke(gw, "13800138000", "sess-1", "uid-loomy-42");
                String id2 = (String) saveLoomy.invoke(gw, "13800138000", "sess-2", "uid-loomy-42");
                JSONObject updatedCfg = new JSONObject(new String(java.nio.file.Files.readAllBytes(cfgPath), StandardCharsets.UTF_8));
                JSONArray loomyAccs = updatedCfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
                ok(id1.equals(id2) && loomyAccs.length() == 1 && "sess-2".equals(loomyAccs.getJSONObject(0).optString("token")),
                        "231 Loomy relogin with same uid updates existing slot in place");
            } finally {
                gw.stop();
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild232AntiDisconnectAuditFixes() throws Exception {
        long now = System.currentTimeMillis();
        long futureSec = (now / 1000L) + 7200L;

        // 1) Trae bindDevice HTTP 502 -> transient_http (not outcome_unknown, not bindingRejected) + TraeAccounts force lease
        try (VendorPolicyGatewayHttpTest.Upstream trae502 = new VendorPolicyGatewayHttpTest.Upstream((r, n) ->
                new VendorPolicyGatewayHttpTest.Reply(502, "text/plain", "bad gateway"))) {
            TraeAuth.setFixtureBase("http://127.0.0.1:" + trae502.server.getLocalPort());
            try {
                JSONObject dev = TraeDevice.create();
                dev.put("id", "trae-232").put("token", "t-old").put("refresh", "rt-232").put("bound", true).put("authMode", "device");
                String code = "";
                boolean rejected = true;
                try {
                    TraeAuth.refresh(dev, NetworkPolicy.capture(), null);
                } catch (TraeAuth.Failure f) {
                    code = f.code;
                    rejected = f.bindingRejected;
                }
                ok("transient_http".equals(code) && !rejected,
                        "232 Trae bindDevice HTTP 502 classifies as transient_http without bindingRejected: code=" + code);
            } finally {
                TraeAuth.setFixtureBase(null);
            }
        }
        JSONObject traeForceAcc = new JSONObject().put("id", "trae-force-232").put("generation", "1").put("enabled", true)
                .put("token", "jwt-old").put("refresh", "rt-old").put("expires", now + 3_600_000L);
        final JSONObject[] traeForceBox = { new JSONObject(traeForceAcc.toString()) };
        TraeAccounts.Store traeForceStore = new TraeAccounts.Store() {
            public synchronized JSONObject current(String id) throws Exception { return new JSONObject(traeForceBox[0].toString()); }
            public synchronized void replace(String id, JSONObject expected, JSONObject next) throws Exception {
                if (!traeForceBox[0].toString().equals(expected.toString())) throw new IllegalStateException("cas");
                traeForceBox[0] = new JSONObject(next.toString());
            }
        };
        TraeAccounts traeForceMgr = new TraeAccounts((a, n, r) -> new JSONObject(a.toString()).put("token", "jwt-forced-new"));
        JSONObject forcedTrae = traeForceMgr.lease("trae-force-232", traeForceStore, null, null, true);
        ok("jwt-forced-new".equals(forcedTrae.optString("token")),
                "232 TraeAccounts.lease(force=true) refreshes unexpired token for 401 recovery");

        // 2) Codex AccountTransferCodec maps last_refresh -> lastRefresh and derives expires from access JWT exp
        String codexJwt = syntheticJwt(futureSec);
        String codexImportJson = new JSONObject()
                .put("auth_mode", "chatgpt")
                .put("last_refresh", "2026-12-01T00:00:00Z")
                .put("tokens", new JSONObject()
                        .put("access_token", codexJwt)
                        .put("refresh_token", "rt-codex-import")
                        .put("account_id", "acct-232"))
                .toString();
        AccountTransferCodec.Document codexDoc = AccountTransferCodec.parse(codexImportJson.getBytes(StandardCharsets.UTF_8), "auth.json");
        ok(codexDoc.entries.size() == 1
                        && codexDoc.entries.get(0).value.optLong("lastRefresh", 0L) > 0L
                        && codexDoc.entries.get(0).value.optLong("expires", 0L) == futureSec * 1000L,
                "232 Codex auth.json import maps last_refresh->lastRefresh and derives expires from access JWT");

        // 3) MiniMaxAuth non-auth HTTP 400 -> TRANSIENT_REFUSAL while 400 invalid_grant stays EXPLICIT_REJECT
        MiniMaxAuth.RefreshFailure.Kind mm400Rate = null;
        try {
            MiniMaxAuth.refreshChecked("rt-mm-rate", u -> new java.net.HttpURLConnection(new java.net.URL(u)) {
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() { }
                @Override public java.io.OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public int getResponseCode() { return 400; }
                @Override public InputStream getErrorStream() { return new ByteArrayInputStream("{\"error\":\"rate_limit_exceeded\"}".getBytes(StandardCharsets.UTF_8)); }
            });
        } catch (MiniMaxAuth.RefreshFailure rf) {
            mm400Rate = rf.kind;
        }
        ok(mm400Rate == MiniMaxAuth.RefreshFailure.Kind.TRANSIENT_REFUSAL,
                "232 MiniMax HTTP 400 non-auth error classified as TRANSIENT_REFUSAL: " + mm400Rate);

        // 4) RaccoonRefreshService preserves GatewayServer.RefreshBlocked unwrapped
        AccountTokenCoordinator rcCoord = new AccountTokenCoordinator();
        RaccoonRefreshService rcSvc = new RaccoonRefreshService(rcCoord, (p, b) -> {
            throw new GatewayServer.RefreshBlocked("blocked-for-test");
        });
        boolean unwrappedBlocked = false;
        try {
            rcSvc.ensureFresh("rc-1", new AccountTokenCoordinator.Store() {
                public JSONObject read(String provider, String id) {
                    return new JSONObject().put("id", "rc-1").put("enabled", true).put("source", "browser")
                            .put("access", "a1").put("refresh", "r1").put("expires", now - 1000L);
                }
                public JSONObject commit(String provider, String id, JSONObject expected, JSONObject candidate) { return candidate; }
            });
        } catch (GatewayServer.RefreshBlocked b) {
            unwrappedBlocked = "blocked-for-test".equals(b.getMessage());
        }
        ok(unwrappedBlocked, "232 RaccoonRefreshService rethrows GatewayServer.RefreshBlocked without wrapping");

        // 5) GatewayServer tests: Codex bindCodexPersistence ordering, releaseUnknownRefreshFence preserves SPENT,
        //    TokenMaintenance includes qoder_cn/trae-cn/cline/raccoon, Loomy clears stale off/status, Doubao verify Set-Cookie merge
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-232-fixes-");
        try {
            java.nio.file.Path cfgPath = dir.resolve("config.json");
            JSONObject initial = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "codex").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "cx-232").put("type", "oauth").put("authMode", "chatgpt").put("enabled", true)
                                    .put("access", "acc-gen1").put("token", "acc-gen1").put("refresh", "rt-gen1").put("idToken", "id-gen1")
                                    .put("expires", now + 60_000L).put("lastRefresh", now - 60_000L))))
                    .put(new JSONObject().put("id", "qoder_cn").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "qd-232").put("enabled", true)
                                    .put("token", "qt-1").put("refresh", "qr-1").put("expiresAt", now + 120_000L))))
                    .put(new JSONObject().put("id", "trae-cn").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "tr-ok").put("enabled", true)
                                    .put("token", "tt-1").put("refresh", "tr-1").put("expires", now + 120_000L))
                            .put(new JSONObject().put("id", "tr-pend").put("enabled", true)
                                    .put("token", "tt-2").put("refresh", "tr-2").put("refreshState", "pending").put("expires", now + 120_000L))))
                    .put(new JSONObject().put("id", "cline").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "cl-ok").put("type", "oauth").put("enabled", true)
                                    .put("token", "ct-1").put("refresh", "cr-1").put("expires", now + 120_000L))
                            .put(new JSONObject().put("id", "cl-api").put("type", "api").put("enabled", true)
                                    .put("token", "ck-1").put("refresh", "cr-api").put("expires", now + 120_000L))))
                    .put(new JSONObject().put("id", "raccoon").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "rc-ok").put("source", "browser").put("enabled", true)
                                    .put("access", "ra-1").put("refresh", "rr-1").put("expires", now + 120_000L))
                            .put(new JSONObject().put("id", "rc-desk").put("source", "desktop").put("enabled", true)
                                    .put("access", "ra-2").put("refresh", "rr-2").put("expires", now + 120_000L))))
                    .put(new JSONObject().put("id", "loomy").put("enabled", true).put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "lm-1").put("type", "oauth").put("uid", "lm-uid-1")
                                    .put("token", "lm-old").put("enabled", false).put("off", true).put("status", "expired")))));
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(initial, cfgPath);
            try {
                // 5a) TokenMaintenance scheduledTokenCandidates includes qoder_cn, trae-cn (non-pending), cline (oauth), raccoon (browser)
                Method candsM = GatewayServer.class.getDeclaredMethod("scheduledTokenCandidates");
                candsM.setAccessible(true);
                @SuppressWarnings("unchecked")
                java.util.List<TokenMaintenance.Candidate> cands = (java.util.List<TokenMaintenance.Candidate>) candsM.invoke(gw);
                java.util.Set<String> seenKeys = new java.util.HashSet<>();
                for (TokenMaintenance.Candidate c : cands) seenKeys.add(c.provider + ":" + c.identity);
                ok(seenKeys.contains("qoder_cn:id:qd-232")
                                && seenKeys.contains("trae-cn:id:tr-ok") && !seenKeys.contains("trae-cn:id:tr-pend")
                                && seenKeys.contains("cline:id:cl-ok") && !seenKeys.contains("cline:id:cl-api")
                                && seenKeys.contains("raccoon:id:rc-ok") && !seenKeys.contains("raccoon:id:rc-desk"),
                        "232 TokenMaintenance covers qoder_cn/trae-cn/cline/raccoon with proper filters: " + seenKeys);

                // 5b) Codex bindCodexPersistence finishes pending rotation BEFORE snapshotting expected[0]
                JSONObject gen1 = initial.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                JSONObject gen2 = new JSONObject(gen1.toString())
                        .put("access", "acc-gen2").put("token", "acc-gen2").put("refresh", "rt-gen2").put("expires", now + 600_000L);
                Method remPendM = GatewayServer.class.getDeclaredMethod("rememberPendingRotation",
                        String.class, String.class, JSONObject.class, JSONObject.class);
                remPendM.setAccessible(true);
                remPendM.invoke(gw, "codex", "id:cx-232", gen1, gen2);
                CodexAuth.SignInInfo cxInfo = new CodexAuth.SignInInfo();
                cxInfo.accessToken = "acc-gen1"; cxInfo.refreshToken = "rt-gen1"; cxInfo.idToken = "id-gen1";
                cxInfo.authMode = "chatgpt"; cxInfo.expiresAt = now + 60_000L;
                Method bindCodexM = GatewayServer.class.getDeclaredMethod("bindCodexPersistence", JSONObject.class, CodexAuth.SignInInfo.class);
                bindCodexM.setAccessible(true);
                bindCodexM.invoke(gw, gen1, cxInfo);
                ok("acc-gen2".equals(cxInfo.accessToken) && "rt-gen2".equals(cxInfo.refreshToken),
                        "232 bindCodexPersistence promotes pending gen2 into info");
                CodexAuth.SignInInfo gen3 = new CodexAuth.SignInInfo();
                gen3.accessToken = "acc-gen3"; gen3.refreshToken = "rt-gen3"; gen3.idToken = "id-gen3";
                gen3.authMode = "chatgpt"; gen3.expiresAt = now + 3_600_000L; gen3.lastRefresh = now;
                cxInfo.refreshCommit.commit(cxInfo, gen3);
                JSONObject savedAfterGen3 = new JSONObject(new String(java.nio.file.Files.readAllBytes(cfgPath), StandardCharsets.UTF_8));
                JSONObject savedCx = savedAfterGen3.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                ok("acc-gen3".equals(savedCx.optString("access")) && "rt-gen3".equals(savedCx.optString("refresh")),
                        "232 subsequent Codex refreshCommit after pending rotation succeeds and stores gen3");

                // 5c) releaseUnknownRefreshFence never deletes FENCE_SPENT(s)
                Method noteSpentM = GatewayServer.class.getDeclaredMethod("noteSpentRefreshFence", String.class, String.class);
                noteSpentM.setAccessible(true);
                Method releaseUnkM = GatewayServer.class.getDeclaredMethod("releaseUnknownRefreshFence", String.class, String.class);
                releaseUnkM.setAccessible(true);
                Method isSpentM = GatewayServer.class.getDeclaredMethod("refreshValueRecordedAsSpent", String.class, String.class);
                isSpentM.setAccessible(true);
                noteSpentM.invoke(gw, "raccoon", "rc-spent-232");
                releaseUnkM.invoke(gw, "raccoon", "rc-spent-232");
                ok(Boolean.TRUE.equals(isSpentM.invoke(gw, "raccoon", "rc-spent-232")),
                        "232 releaseUnknownRefreshFence preserves SPENT(s) record");

                // 5d) Loomy saveLoomyAccount clears stale off & status on uid match
                Method saveLoomyM = GatewayServer.class.getDeclaredMethod("saveLoomyAccount", String.class, String.class, String.class);
                saveLoomyM.setAccessible(true);
                String reusedLm = (String) saveLoomyM.invoke(gw, "13900139000", "lm-new-sess", "lm-uid-1");
                JSONObject afterLm = new JSONObject(new String(java.nio.file.Files.readAllBytes(cfgPath), StandardCharsets.UTF_8));
                JSONObject savedLm = afterLm.getJSONArray("providers").getJSONObject(5).getJSONArray("accounts").getJSONObject(0);
                ok("lm-1".equals(reusedLm) && !savedLm.has("off") && !savedLm.has("status")
                                && savedLm.optBoolean("enabled", false) && "lm-new-sess".equals(savedLm.optString("token")),
                        "232 Loomy relogin clears stale off and status on existing uid slot");
            } finally {
                gw.stop();
            }

            // 6) Doubao verifyAndBuildAccount merges Set-Cookie from verification endpoints into built account
            DoubaoWorkAuth.ConnectionFactory verifyFactory = u -> new java.net.HttpURLConnection(new java.net.URL(u)) {
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() { }
                @Override public java.io.OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public int getResponseCode() { return 200; }
                @Override public Map<String, java.util.List<String>> getHeaderFields() {
                    Map<String, java.util.List<String>> m = new HashMap<>();
                    if (u.contains("/passport/account/info/v2/")) {
                        m.put("Set-Cookie", Collections.singletonList("sessionid=refreshed-during-verify; Path=/; HttpOnly"));
                    }
                    return m;
                }
                @Override public InputStream getInputStream() {
                    String body;
                    if (u.contains("/passport/account/info/v2/")) {
                        body = "{\"code\":0,\"data\":{\"user_id_str\":\"998877\",\"screen_name\":\"Tester\"}}";
                    } else if (u.contains("/alice/user/launch")) {
                        body = "{\"code\":0,\"data\":{\"assistant_bot_id\":\"7338286299411103781\"}}";
                    } else {
                        body = "<html></html>";
                    }
                    return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                }
            };
            JSONObject builtDoubao = DoubaoWorkAuth.verifyAndBuildAccount("sessionid=initial; ttwid=t1", "D", "cookie", verifyFactory, "http://127.0.0.1:9", null);
            ok(builtDoubao.optString("cookie", "").contains("sessionid=refreshed-during-verify")
                            && builtDoubao.optString("cookie", "").contains("ttwid=t1"),
                    "232 Doubao verifyAndBuildAccount merges Set-Cookie received during verification: " + builtDoubao.optString("cookie"));
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild233SelfAuditFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) AccountTransferCodec imports standard Codex auth_mode=apikey + OPENAI_API_KEY as keys
        String codexApiKeyJson = new JSONObject()
                .put("provider", "codex")
                .put("auth_mode", "apikey")
                .put("OPENAI_API_KEY", "sk-codex-233-test")
                .toString();
        AccountTransferCodec.Document codexKeyDoc = AccountTransferCodec.parse(
                codexApiKeyJson.getBytes(StandardCharsets.UTF_8), "auth.json");
        ok(codexKeyDoc.entries.size() == 1
                        && "keys".equals(codexKeyDoc.entries.get(0).kind)
                        && "sk-codex-233-test".equals(codexKeyDoc.entries.get(0).value.optString("key")),
                "233 Codex auth_mode=apikey + OPENAI_API_KEY imports cleanly as key");

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-233-fixes-");
        try {
            // 2) trae-cn dispatched 502 in TokenMaintenance fences the one-use credential
            java.nio.file.Path traeCfgPath = dir.resolve("trae_config.json");
            JSONObject traeDev = TraeDevice.create()
                    .put("id", "trae-tm-233").put("generation", "1").put("enabled", true)
                    .put("bound", true).put("authMode", "device")
                    .put("token", "t-expiring").put("refresh", "rt-tm-233")
                    .put("expires", now + 60_000L);
            JSONObject traeCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "trae-cn").put("enabled", true).put("accounts", new JSONArray().put(traeDev))));
            final AtomicInteger traeHits = new AtomicInteger();
            try (VendorPolicyGatewayHttpTest.Upstream trae502 = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
                traeHits.incrementAndGet();
                return new VendorPolicyGatewayHttpTest.Reply(502, "text/plain", "edge 502");
            })) {
                TraeAuth.setFixtureBase("http://127.0.0.1:" + trae502.server.getLocalPort());
                GatewayServer traeGw = MultiAccountGatewayOfflineTest.gateway(traeCfg, traeCfgPath);
                try {
                    final long[] clock = { 0L };
                    try (TokenMaintenance tm = traeGw.newTokenMaintenance(() -> true, () -> clock[0])) {
                        tm.sweep();
                        ok(traeHits.get() == 1, "233 Trae maintenance fired initial refresh attempt: hits=" + traeHits.get());
                        clock[0] = 35_000L; // past 30s MIN_SWEEP_INTERVAL_MS, well inside 120s backoff
                        tm.sweep();
                        ok(traeHits.get() == 1, "233 Trae maintenance leaves a dispatched uncertain refresh pending: hits=" + traeHits.get());
                        clock[0] = 125_000L; // past 120s backoff
                        tm.sweep();
                        ok(traeHits.get() == 1, "233 Trae maintenance never retries the uncertain credential after backoff: hits=" + traeHits.get());
                    }
                } finally {
                    traeGw.stop();
                    TraeAuth.setFixtureBase(null);
                }
            }

            // 3) Raccoon HTTP 200 code==0 with missing access_token during Plan B u probe promotes to SPENT(s)
            java.nio.file.Path rcCfgPath = dir.resolve("rc_config.json");
            JSONObject rcAcc = new JSONObject().put("id", "rc-233").put("source", "browser").put("enabled", true)
                    .put("access", "rc-old").put("token", "rc-old").put("refresh", "rc-rt-233").put("expires", now - 10_000L);
            JSONObject rcCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "raccoon").put("enabled", true).put("accounts", new JSONArray().put(rcAcc))));
            GatewayServer rcGw = MultiAccountGatewayOfflineTest.gateway(rcCfg, rcCfgPath);
            try {
                final AtomicInteger rcCalls = new AtomicInteger();
                rcGw.setRaccoonRefreshTransportForTests((path, body) -> {
                    int n = rcCalls.incrementAndGet();
                    if (n == 1) {
                        throw RaccoonRefreshSend.unknown(RaccoonRefreshSend.Stage.READING_STATUS, 10, 10, "simulated drop", null);
                    }
                    return new RaccoonRefreshService.Response(200, new JSONObject().put("code", 0).put("data", new JSONObject()), true);
                });
                Method ensureRc = GatewayServer.class.getDeclaredMethod("ensureRaccoonToken", String.class, String.class, int.class);
                ensureRc.setAccessible(true);
                try { ensureRc.invoke(rcGw, "rc-233", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                ok(rcCalls.get() == 1, "233 Raccoon first attempt leaves u fence: calls=" + rcCalls.get());
                try { ensureRc.invoke(rcGw, "rc-233", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                ok(rcCalls.get() == 2, "233 Raccoon Plan B recovery probe ran once and saw empty 200: calls=" + rcCalls.get());
                boolean thirdBlocked = false;
                try {
                    ensureRc.invoke(rcGw, "rc-233", null, 0);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    thirdBlocked = ex.getCause() instanceof GatewayServer.RefreshBlocked;
                }
                ok(thirdBlocked && rcCalls.get() == 2,
                        "233 Raccoon empty HTTP 200 promotes durably to SPENT(s) and blocks 3rd call without hitting transport: calls=" + rcCalls.get());
            } finally {
                rcGw.stop();
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild234FriendAuditFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) A1 tightening: MiniMax HTTP 400 invalid_request -> OUTCOME_UNKNOWN (not TRANSIENT_REFUSAL)
        MiniMaxAuth.RefreshFailure.Kind mm400BadReq = null;
        try {
            MiniMaxAuth.refreshChecked("rt-mm-badreq", u -> new java.net.HttpURLConnection(new java.net.URL(u)) {
                @Override public void disconnect() { }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() { }
                @Override public java.io.OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                @Override public int getResponseCode() { return 400; }
                @Override public InputStream getErrorStream() { return new ByteArrayInputStream("{\"error\":\"invalid_request\"}".getBytes(StandardCharsets.UTF_8)); }
            });
        } catch (MiniMaxAuth.RefreshFailure rf) {
            mm400BadReq = rf.kind;
        }
        ok(mm400BadReq == MiniMaxAuth.RefreshFailure.Kind.OUTCOME_UNKNOWN,
                "234 A1 MiniMax HTTP 400 invalid_request stays OUTCOME_UNKNOWN: " + mm400BadReq);

        // 2) A5: Doubao mergeSetCookies deletes existing keys on empty/deleted/Max-Age=0/past Expires & ignores foreign Domain
        String deletedExisting = DoubaoWorkAuth.mergeSetCookies(
                "sessionid=alive1; ttwid=keep1; temp_k=v1; exp_k=v2",
                Arrays.asList(
                        "sessionid=; Max-Age=0; Path=/",
                        "temp_k=deleted; Path=/",
                        "exp_k=still; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/",
                        "sessionid=hijack; Domain=evil.example; Path=/",
                        "ttwid=keep1; Domain=.doubao.com; Path=/"));
        ok(deletedExisting != null
                        && !deletedExisting.contains("sessionid=")
                        && !deletedExisting.contains("temp_k=")
                        && !deletedExisting.contains("exp_k=")
                        && deletedExisting.contains("ttwid=keep1"),
                "234 A5 Doubao mergeSetCookies honors delete semantics and skips foreign Domain: " + deletedExisting);

        // 3) B3: NetworkPolicy.select() accepts system Proxy.Type.SOCKS instead of throwing unsupported
        java.net.ProxySelector origSelector = java.net.ProxySelector.getDefault();
        try {
            final java.net.Proxy socksProxy = new java.net.Proxy(java.net.Proxy.Type.SOCKS,
                    java.net.InetSocketAddress.createUnresolved("127.0.0.1", 1080));
            java.net.ProxySelector.setDefault(new java.net.ProxySelector() {
                @Override public java.util.List<java.net.Proxy> select(java.net.URI uri) {
                    return Collections.singletonList(socksProxy);
                }
                @Override public void connectFailed(java.net.URI uri, java.net.SocketAddress sa, java.io.IOException ioe) { }
            });
            NetworkPolicy.Snapshot snap = NetworkPolicy.parse(new JSONObject().put("mode", "default"));
            Method selM = NetworkPolicy.Snapshot.class.getDeclaredMethod("select", String.class, int.class);
            selM.setAccessible(true);
            java.net.Proxy chosen = (java.net.Proxy) selM.invoke(snap, "example.com", 443);
            ok(chosen != null && chosen.type() == java.net.Proxy.Type.SOCKS,
                    "234 B3 NetworkPolicy.select() allows system SOCKS proxy: " + chosen);
            ok(!snap.isDirectFor("example.com", 443), "234 B3 isDirectFor stays false under SOCKS proxy");
        } finally {
            java.net.ProxySelector.setDefault(origSelector);
        }

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-234-fixes-");
        try {
            // 4) A2: Plan B recovery probe write-ahead promotes u -> s BEFORE sending; crash mid-probe blocks restart
            java.nio.file.Path clCfgPath = dir.resolve("cline_a2.json");
            JSONObject clAcc = new JSONObject().put("id", "cl-a2").put("type", "oauth").put("enabled", true)
                    .put("token", "cl-old").put("access", "cl-old").put("refresh", "cl-rt-a2").put("expires", now - 10_000L);
            JSONObject clCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "cline").put("enabled", true).put("accounts", new JSONArray().put(clAcc))));
            GatewayServer clGw1 = MultiAccountGatewayOfflineTest.gateway(clCfg, clCfgPath);
            try {
                Method resM = GatewayServer.class.getDeclaredMethod("reserveRefreshFence", String.class, String.class);
                resM.setAccessible(true);
                resM.invoke(clGw1, "cline", "cl-rt-a2"); // durable u on disk
                clGw1.setClineRefreshForTests(t -> { throw new StackOverflowError("simulated crash mid-probe"); });
                Method refCl = GatewayServer.class.getDeclaredMethod("refreshClineAccount", JSONObject.class);
                refCl.setAccessible(true);
                boolean probeCrashed = false;
                try { refCl.invoke(clGw1, clAcc); }
                catch (java.lang.reflect.InvocationTargetException ite) { probeCrashed = ite.getCause() instanceof StackOverflowError; }
                ok(probeCrashed, "234 A2 simulated mid-probe crash happened during single Plan B probe");
            } finally {
                clGw1.stop();
            }
            // Fresh process restart MUST see durable SPENT(s) written BEFORE the probe crashed and send 0 bytes
            GatewayServer clGw2 = MultiAccountGatewayOfflineTest.gateway(
                    new JSONObject(new String(java.nio.file.Files.readAllBytes(clCfgPath), StandardCharsets.UTF_8)), clCfgPath);
            try {
                final AtomicInteger afterCrashCalls = new AtomicInteger();
                clGw2.setClineRefreshForTests(t -> { afterCrashCalls.incrementAndGet(); throw new AssertionError("replayed after probe crash"); });
                Method refCl = GatewayServer.class.getDeclaredMethod("refreshClineAccount", JSONObject.class);
                refCl.setAccessible(true);
                boolean blockedAfterRestart = false;
                try { refCl.invoke(clGw2, clAcc); }
                catch (java.lang.reflect.InvocationTargetException ite) { blockedAfterRestart = ite.getCause() instanceof GatewayServer.RefreshBlocked; }
                ok(blockedAfterRestart && afterCrashCalls.get() == 0,
                        "234 A2 mid-probe crash left durable SPENT(s) so restart executes 0 replays");
            } finally {
                clGw2.stop();
            }

            // 5) A1 Raccoon tightening: HTTP 403 keeps u fence (does not release), while 503 releases
            java.nio.file.Path rcDir = java.nio.file.Files.createDirectory(dir.resolve("rc_a1"));
            java.nio.file.Path rcCfgPath = rcDir.resolve("config.json");
            JSONObject rcAcc = new JSONObject().put("id", "rc-a1").put("source", "browser").put("enabled", true)
                    .put("access", "rc-old").put("token", "rc-old").put("refresh", "rc-rt-403").put("expires", now - 10_000L);
            JSONObject rcCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "raccoon").put("enabled", true).put("accounts", new JSONArray().put(rcAcc))));
            GatewayServer rcGw = MultiAccountGatewayOfflineTest.gateway(rcCfg, rcCfgPath);
            try {
                rcGw.setRaccoonRefreshTransportForTests((p, b) -> new RaccoonRefreshService.Response(403, new JSONObject().put("message", "forbidden"), true));
                Method ensureRc = GatewayServer.class.getDeclaredMethod("ensureRaccoonToken", String.class, String.class, int.class);
                ensureRc.setAccessible(true);
                try { ensureRc.invoke(rcGw, "rc-a1", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                Method fenceHitM = GatewayServer.class.getDeclaredMethod("refreshFenceHit", String.class, String.class);
                fenceHitM.setAccessible(true);
                ok(Boolean.TRUE.equals(fenceHitM.invoke(rcGw, "raccoon", "rc-rt-403")),
                        "234 A1 Raccoon HTTP 403 retains u fence instead of blindly releasing");
            } finally {
                rcGw.stop();
            }

            // 6) A3: MiniMax unrotated 200 OK + config write failure abandons journal pending instead of locking forever
            java.nio.file.Path mmDir = java.nio.file.Files.createDirectory(dir.resolve("mm_a3"));
            java.nio.file.Path mmCfgPath = mmDir.resolve("config.json");
            JSONObject mmAcc = new JSONObject().put("id", "mm-a3").put("type", "oauth").put("enabled", true)
                    .put("access", "mm-old").put("token", "mm-old").put("refresh", "mm-rt-same").put("expires", now - 10_000L);
            JSONObject mmCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "minimax-code").put("enabled", true).put("accounts", new JSONArray().put(mmAcc))));
            GatewayServer mmGw = MultiAccountGatewayOfflineTest.gateway(mmCfg, mmCfgPath);
            ResponsesGatewayOfflineTest.set(mmGw, "miniMaxJournal", MiniMaxTestJournal.fixture(mmDir.toFile()));
            try {
                mmGw.setMiniMaxRefreshForTests(rt -> {
                    MiniMaxAuth.SignIn si = new MiniMaxAuth.SignIn();
                    si.access = "mm-new"; si.refresh = rt; si.expires = now + 3_600_000L;
                    return si;
                });
                mmGw.setConfigWriteHookForTests(() -> { throw new RuntimeException("simulated disk full"); });
                Method miniLeaseM = GatewayServer.class.getDeclaredMethod("miniLease", JSONObject.class, boolean.class, MiniMaxLifecycle.Lease.class);
                miniLeaseM.setAccessible(true);
                try { miniLeaseM.invoke(mmGw, mmAcc, true, null); } catch (java.lang.reflect.InvocationTargetException expected) { }
                MiniMaxRefreshJournal journal = new MiniMaxRefreshJournal(mmDir.toFile());
                ok(journal.protectionTag("mm-rt-same").isEmpty(),
                        "234 A3 MiniMax unrotated persist failure abandons journal pending instead of permanently locking token");
            } finally {
                mmGw.setConfigWriteHookForTests(null);
                mmGw.stop();
            }

            // 7) A4: Codex unpersisted PendingRotation blocks codexRefreshTokenGuarded from re-sending old refresh
            java.nio.file.Path cxDir = java.nio.file.Files.createDirectory(dir.resolve("cx_a4"));
            java.nio.file.Path cxCfgPath = cxDir.resolve("config.json");
            JSONObject cxAcc = new JSONObject().put("id", "cx-a4").put("type", "oauth").put("authMode", "chatgpt").put("enabled", true)
                    .put("access", "cx-old").put("token", "cx-old").put("refresh", "cx-rt-old").put("idToken", "cx-id-old")
                    .put("expires", now - 10_000L);
            JSONObject cxCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "codex").put("enabled", true).put("accounts", new JSONArray().put(cxAcc))));
            java.io.File blockedTarget = cxDir.resolve("unwritable-target-dir").toFile();
            ok(blockedTarget.mkdir(), "234 A4 setup unwritable config target");
            GatewayServer cxGw = MultiAccountGatewayOfflineTest.gateway(cxCfg, cxCfgPath);
            try {
                java.lang.reflect.Field cfgField = GatewayServer.class.getDeclaredField("configFile");
                cfgField.setAccessible(true);
                cfgField.set(cxGw, blockedTarget);
                JSONObject cxCand = new JSONObject(cxAcc.toString())
                        .put("access", "cx-new-mem").put("token", "cx-new-mem")
                        .put("refresh", "cx-rt-new").put("expires", now + 600_000L);
                Method remPendM = GatewayServer.class.getDeclaredMethod("rememberPendingRotation",
                        String.class, String.class, JSONObject.class, JSONObject.class);
                remPendM.setAccessible(true);
                remPendM.invoke(cxGw, "codex", "id:cx-a4", cxAcc, cxCand);
                CodexAuth.SignInInfo cxInfo = new CodexAuth.SignInInfo();
                cxInfo.accessToken = "cx-old"; cxInfo.refreshToken = "cx-rt-old"; cxInfo.expiresAt = now - 10_000L;
                Method guardedM = GatewayServer.class.getDeclaredMethod("codexRefreshTokenGuarded",
                        JSONObject.class, CodexAuth.SignInInfo.class, String.class);
                guardedM.setAccessible(true);
                boolean blockedReplay = false;
                try { guardedM.invoke(cxGw, cxAcc, cxInfo, "proactive_expiry"); }
                catch (java.lang.reflect.InvocationTargetException ite) {
                    blockedReplay = ite.getCause() instanceof CodexAuth.RefreshCommitFailure;
                }
                ok(blockedReplay && "cx-new-mem".equals(cxInfo.accessToken),
                        "234 A4 Codex unpersisted pending rotation blocks old refresh replay and exposes in-memory candidate");
            } finally {
                cxGw.stop();
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild235ExportCollisionAndAuditHardening() throws Exception {
        long now = System.currentTimeMillis();

        // 1) All Activity requestCodes across MainActivity / AccountTransferController / BackupActivityController MUST be globally unique
        java.nio.file.Path mainActPath = java.nio.file.Paths.get("src/main/java/com/gaeul/allin/MainActivity.java");
        if (!java.nio.file.Files.exists(mainActPath)) mainActPath = java.nio.file.Paths.get("app/src/main/java/com/gaeul/allin/MainActivity.java");
        java.nio.file.Path atcPath = mainActPath.resolveSibling("AccountTransferController.java");
        java.nio.file.Path bacPath = mainActPath.resolveSibling("BackupActivityController.java");
        String mainSrc = new String(java.nio.file.Files.readAllBytes(mainActPath), StandardCharsets.UTF_8);
        String atcSrc = new String(java.nio.file.Files.readAllBytes(atcPath), StandardCharsets.UTF_8);
        String bacSrc = new String(java.nio.file.Files.readAllBytes(bacPath), StandardCharsets.UTF_8);

        java.util.Map<Integer, String> codeOwners = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher mMain = java.util.regex.Pattern.compile("static\\s+final\\s+int\\s+(REQ_[A-Z0-9_]+)\\s*=\\s*(\\d+)").matcher(mainSrc);
        int reqExportCsv = -1;
        while (mMain.find()) {
            String name = "MainActivity." + mMain.group(1);
            int val = Integer.parseInt(mMain.group(2));
            if ("REQ_EXPORT_CSV".equals(mMain.group(1))) reqExportCsv = val;
            ok(!codeOwners.containsKey(val), "235 requestCode unique: " + name + "=" + val + " vs " + codeOwners.get(val));
            codeOwners.put(val, name);
        }
        java.util.regex.Matcher mAtc = java.util.regex.Pattern.compile("(EXPORT_DOCUMENT|IMPORT_DOCUMENT)\\s*=\\s*(\\d+)").matcher(atcSrc);
        int exportDoc = -1;
        while (mAtc.find()) {
            String name = "AccountTransferController." + mAtc.group(1);
            int val = Integer.parseInt(mAtc.group(2));
            if ("EXPORT_DOCUMENT".equals(mAtc.group(1))) exportDoc = val;
            ok(!codeOwners.containsKey(val), "235 requestCode unique: " + name + "=" + val + " vs " + codeOwners.get(val));
            codeOwners.put(val, name);
        }
        java.util.regex.Matcher mBac = java.util.regex.Pattern.compile("(EXPORT|IMPORT)\\s*=\\s*(\\d+)").matcher(bacSrc);
        while (mBac.find()) {
            String name = "BackupActivityController." + mBac.group(1);
            int val = Integer.parseInt(mBac.group(2));
            ok(!codeOwners.containsKey(val), "235 requestCode unique: " + name + "=" + val + " vs " + codeOwners.get(val));
            codeOwners.put(val, name);
        }
        ok(reqExportCsv > 0 && exportDoc > 0 && reqExportCsv != exportDoc && codeOwners.size() >= 6,
                "235 MainActivity.REQ_EXPORT_CSV (" + reqExportCsv + ") does not collide with EXPORT_DOCUMENT (" + exportDoc + "), total=" + codeOwners.size());

        // 2) Doubao RFC 6265 §5.3 truth table: Max-Age overrides Expires; delete-then-reset; delete-all returns empty string
        String rfcPriority = DoubaoWorkAuth.mergeSetCookies(
                "keep_me=old; drop_me=old; reset_me=old",
                Arrays.asList(
                        "keep_me=fresh; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=3600; Path=/",
                        "drop_me=still; Expires=Fri, 31 Dec 2099 23:59:59 GMT; Max-Age=0; Path=/",
                        "reset_me=; Max-Age=0; Path=/",
                        "reset_me=reborn; Max-Age=1800; Path=/"));
        ok(rfcPriority != null
                        && rfcPriority.contains("keep_me=fresh")
                        && !rfcPriority.contains("drop_me=")
                        && rfcPriority.contains("reset_me=reborn"),
                "235 Doubao Max-Age overrides Expires and supports delete-then-reset: " + rfcPriority);
        String deletedAll = DoubaoWorkAuth.mergeSetCookies("only_key=v1",
                Collections.singletonList("only_key=; Max-Age=0; Path=/"));
        ok("".equals(deletedAll), "235 Doubao deleting last cookie returns empty string: " + deletedAll);

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-235-fixes-");
        try {
            // 3) Raccoon exact disk fence label check: 503 releases completely, 403 keeps 'u', probe 401 promotes to 's'
            java.nio.file.Path rcDir = java.nio.file.Files.createDirectory(dir.resolve("rc_labels"));
            java.nio.file.Path rcCfgPath = rcDir.resolve("config.json");
            JSONObject rcAcc = new JSONObject().put("id", "rc-lbl").put("source", "browser").put("enabled", true)
                    .put("access", "rc-old").put("token", "rc-old").put("refresh", "rc-rt-lbl").put("expires", now - 10_000L);
            JSONObject rcCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "raccoon").put("enabled", true).put("accounts", new JSONArray().put(rcAcc))));
            GatewayServer rcGw = MultiAccountGatewayOfflineTest.gateway(rcCfg, rcCfgPath);
            try {
                Method digestM = GatewayServer.class.getDeclaredMethod("refreshFenceDigest", String.class, String.class);
                digestM.setAccessible(true);
                String digest = (String) digestM.invoke(rcGw, "raccoon", "rc-rt-lbl");
                Method fenceFileM = GatewayServer.class.getDeclaredMethod("refreshFenceFile", String.class);
                fenceFileM.setAccessible(true);
                java.nio.file.Path rcFenceFile = ((java.io.File) fenceFileM.invoke(rcGw, "raccoon")).toPath();

                Method ensureRc = GatewayServer.class.getDeclaredMethod("ensureRaccoonToken", String.class, String.class, int.class);
                ensureRc.setAccessible(true);

                // First: HTTP 503 releases fence cleanly (no line for digest)
                rcGw.setRaccoonRefreshTransportForTests((p, b) -> new RaccoonRefreshService.Response(503, new JSONObject().put("message", "unavailable"), true));
                try { ensureRc.invoke(rcGw, "rc-lbl", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                String after503 = java.nio.file.Files.exists(rcFenceFile) ? new String(java.nio.file.Files.readAllBytes(rcFenceFile), StandardCharsets.UTF_8) : "";
                ok(!after503.contains(digest), "235 Raccoon 503 releases fence entry from disk");

                // Second: HTTP 403 retains exact 'u' label (not deleted, not promoted to 's')
                rcGw.setRaccoonRefreshTransportForTests((p, b) -> new RaccoonRefreshService.Response(403, new JSONObject().put("message", "forbidden"), true));
                try { ensureRc.invoke(rcGw, "rc-lbl", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                String after403 = new String(java.nio.file.Files.readAllBytes(rcFenceFile), StandardCharsets.UTF_8);
                ok(after403.contains("u raccoon " + digest) && !after403.contains("s raccoon " + digest),
                        "235 Raccoon 403 writes exact 'u' tag on disk: " + after403);

                // Third: Plan B probe gets 401 -> promoted to terminal 's'
                rcGw.setRaccoonRefreshTransportForTests((p, b) -> new RaccoonRefreshService.Response(401, new JSONObject().put("message", "expired"), true));
                try { ensureRc.invoke(rcGw, "rc-lbl", null, 0); } catch (java.lang.reflect.InvocationTargetException expected) { }
                String afterProbe401 = new String(java.nio.file.Files.readAllBytes(rcFenceFile), StandardCharsets.UTF_8);
                ok(afterProbe401.contains("s raccoon " + digest) && !afterProbe401.contains("u raccoon " + digest),
                        "235 Raccoon probe 401 promotes exact 's' tag on disk: " + afterProbe401);
            } finally {
                rcGw.stop();
            }

            // 4) MiniMax unrotated persist failure: verify transport + write hook invoked, error propagated, fresh instance can refresh
            java.nio.file.Path mmDir = java.nio.file.Files.createDirectory(dir.resolve("mm_235"));
            java.nio.file.Path mmCfgPath = mmDir.resolve("config.json");
            JSONObject mmAcc = new JSONObject().put("id", "mm-235").put("type", "oauth").put("enabled", true)
                    .put("access", "mm-old").put("token", "mm-old").put("refresh", "mm-rt-235").put("expires", now - 10_000L);
            JSONObject mmCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "minimax-code").put("enabled", true).put("accounts", new JSONArray().put(mmAcc))));
            final AtomicInteger mmTransportCalls = new AtomicInteger();
            final AtomicInteger mmWriteHookCalls = new AtomicInteger();
            GatewayServer mmGw1 = MultiAccountGatewayOfflineTest.gateway(mmCfg, mmCfgPath);
            ResponsesGatewayOfflineTest.set(mmGw1, "miniMaxJournal", MiniMaxTestJournal.fixture(mmDir.toFile()));
            try {
                mmGw1.setMiniMaxRefreshForTests(rt -> {
                    mmTransportCalls.incrementAndGet();
                    MiniMaxAuth.SignIn si = new MiniMaxAuth.SignIn();
                    si.access = "mm-new-1"; si.refresh = rt; si.expires = now + 3_600_000L;
                    return si;
                });
                mmGw1.setConfigWriteHookForTests(() -> {
                    mmWriteHookCalls.incrementAndGet();
                    throw new RuntimeException("simulated disk full 235");
                });
                Method miniLeaseM = GatewayServer.class.getDeclaredMethod("miniLease", JSONObject.class, boolean.class, MiniMaxLifecycle.Lease.class);
                miniLeaseM.setAccessible(true);
                Throwable writeErr = null;
                try { miniLeaseM.invoke(mmGw1, mmAcc, true, null); }
                catch (java.lang.reflect.InvocationTargetException ite) { writeErr = ite.getCause(); }
                MiniMaxRefreshJournal journal = MiniMaxTestJournal.fixture(mmDir.toFile());
                ok(mmTransportCalls.get() == 1 && mmWriteHookCalls.get() >= 1 && writeErr != null && journal.protectionTag("mm-rt-235").isEmpty(),
                        "235 MiniMax unrotated write failure verified transport/hook/throw and cleared journal: transport="
                                + mmTransportCalls.get() + " hook=" + mmWriteHookCalls.get()
                                + " err=" + writeErr + " tag=" + journal.protectionTag("mm-rt-235"));
                // Same process remains quarantined in MiniMaxLifecycle until restart
                mmGw1.setConfigWriteHookForTests(null);
                Throwable sameProcErr = null;
                try { miniLeaseM.invoke(mmGw1, mmAcc, true, null); }
                catch (java.lang.reflect.InvocationTargetException ite) { sameProcErr = ite.getCause(); }
                ok(sameProcErr instanceof MiniMaxLifecycle.Unavailable,
                        "235 MiniMax same-process lifecycle stays quarantined after persist failure: " + sameProcErr);
            } finally {
                mmGw1.setConfigWriteHookForTests(null);
                mmGw1.stop();
            }
            // Restarted instance must succeed cleanly on the same unrotated refresh token
            GatewayServer mmGw2 = MultiAccountGatewayOfflineTest.gateway(
                    new JSONObject(new String(java.nio.file.Files.readAllBytes(mmCfgPath), StandardCharsets.UTF_8)), mmCfgPath);
            ResponsesGatewayOfflineTest.set(mmGw2, "miniMaxJournal", MiniMaxTestJournal.fixture(mmDir.toFile()));
            try {
                mmGw2.setMiniMaxRefreshForTests(rt -> {
                    MiniMaxAuth.SignIn si = new MiniMaxAuth.SignIn();
                    si.access = "mm-new-after-restart"; si.refresh = rt; si.expires = now + 3_600_000L;
                    return si;
                });
                Method miniLeaseM = GatewayServer.class.getDeclaredMethod("miniLease", JSONObject.class, boolean.class, MiniMaxLifecycle.Lease.class);
                miniLeaseM.setAccessible(true);
                Object lease = miniLeaseM.invoke(mmGw2, mmAcc, true, null);
                ok(lease != null, "235 MiniMax restarted instance refreshes cleanly after abandoned unrotated write failure");
            } finally {
                mmGw2.stop();
            }

            // 5) Codex beforeRefresh guard covers internal CodexAuth.syncModelsStrict (0 outbound calls)
            java.nio.file.Path cxDir = java.nio.file.Files.createDirectory(dir.resolve("cx_235"));
            java.nio.file.Path cxCfgPath = cxDir.resolve("config.json");
            JSONObject cxAcc = new JSONObject().put("id", "cx-235").put("type", "oauth").put("authMode", "chatgpt").put("enabled", true)
                    .put("access", "cx-old").put("token", "cx-old").put("refresh", "cx-rt-old").put("idToken", "cx-id-old")
                    .put("expires", now - 10_000L);
            JSONObject cxCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "codex").put("enabled", true).put("accounts", new JSONArray().put(cxAcc))));
            java.io.File blockedTarget = cxDir.resolve("unwritable-cx-235").toFile();
            ok(blockedTarget.mkdir(), "235 Codex unwritable target dir created");
            GatewayServer cxGw = MultiAccountGatewayOfflineTest.gateway(cxCfg, cxCfgPath);
            try {
                java.lang.reflect.Field cfgField = GatewayServer.class.getDeclaredField("configFile");
                cfgField.setAccessible(true);
                cfgField.set(cxGw, blockedTarget);
                JSONObject cxCand = new JSONObject(cxAcc.toString())
                        .put("access", "cx-new-mem-235").put("token", "cx-new-mem-235")
                        .put("refresh", "cx-rt-new-235").put("expires", now - 1_000L);
                Method remPendM = GatewayServer.class.getDeclaredMethod("rememberPendingRotation",
                        String.class, String.class, JSONObject.class, JSONObject.class);
                remPendM.setAccessible(true);
                remPendM.invoke(cxGw, "codex", "id:cx-235", cxAcc, cxCand);
                CodexAuth.SignInInfo cxInfo = new CodexAuth.SignInInfo();
                cxInfo.accessToken = "cx-old"; cxInfo.refreshToken = "cx-rt-old"; cxInfo.expiresAt = now - 10_000L;
                Method bindM = GatewayServer.class.getDeclaredMethod("bindCodexPersistence", JSONObject.class, CodexAuth.SignInInfo.class);
                bindM.setAccessible(true);
                bindM.invoke(cxGw, cxAcc, cxInfo);
                final AtomicInteger catalogOpens = new AtomicInteger();
                boolean blockedCatalogRefresh = false;
                try {
                    CodexAuth.syncModelsStrict(cxInfo, url -> {
                        catalogOpens.incrementAndGet();
                        throw new AssertionError("should not open remote catalog when pending rotation unpersisted");
                    });
                } catch (CodexAuth.RefreshCommitFailure expected) {
                    blockedCatalogRefresh = true;
                }
                ok(blockedCatalogRefresh && catalogOpens.get() == 0 && "cx-new-mem-235".equals(cxInfo.accessToken),
                        "235 Codex beforeRefresh blocks internal syncModelsStrict refresh with 0 outbound calls");
            } finally {
                cxGw.stop();
            }
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild236FinalAuditFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) P0: addCodexAccount must NOT hold synchronized(GatewayServer.this) during network fetchCodexCatalog
        Method addCodexM = GatewayServer.class.getDeclaredMethod("addCodexAccount", CodexAuth.SignInInfo.class, String.class);
        ok(!java.lang.reflect.Modifier.isSynchronized(addCodexM.getModifiers()),
                "236 P0 addCodexAccount is not synchronized (no AB-BA deadlock with CodexAuth.REFRESH_LOCKS)");

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("allin-236-fixes-");
        try {
            // 2) P1: Codex beforeRefresh flushes pendingRotation, refreshes expected[0], short-circuits fresh refresh, and allows subsequent R2->R3 commit
            java.nio.file.Path cxDir = java.nio.file.Files.createDirectory(dir.resolve("cx_236"));
            java.nio.file.Path cxCfgPath = cxDir.resolve("config.json");
            JSONObject cxAcc = new JSONObject().put("id", "cx-236").put("type", "oauth").put("authMode", "chatgpt").put("enabled", true)
                    .put("access", "cx-r1-access").put("token", "cx-r1-access").put("refresh", "cx-r1-rt").put("idToken", "cx-r1-id")
                    .put("expires", now - 10_000L);
            JSONObject cxCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "codex").put("enabled", true).put("accounts", new JSONArray().put(cxAcc))));
            GatewayServer cxGw = MultiAccountGatewayOfflineTest.gateway(cxCfg, cxCfgPath);
            try {
                CodexAuth.SignInInfo cxInfo = new CodexAuth.SignInInfo();
                cxInfo.accessToken = "cx-r1-access"; cxInfo.refreshToken = "cx-r1-rt";
                cxInfo.idToken = "cx-r1-id"; cxInfo.expiresAt = now - 10_000L;
                // Thread B binds while configJson is still R1 (expected[0] = R1)
                Method bindM = GatewayServer.class.getDeclaredMethod("bindCodexPersistence", JSONObject.class, CodexAuth.SignInInfo.class);
                bindM.setAccessible(true);
                bindM.invoke(cxGw, cxAcc, cxInfo);
                // Thread A simulated write failure leaving pendingRotation R1 -> R2 (fresh R2 valid for +1h)
                JSONObject cxR2 = new JSONObject(cxAcc.toString())
                        .put("access", "cx-r2-access").put("token", "cx-r2-access")
                        .put("refresh", "cx-r2-rt").put("idToken", "cx-r2-id")
                        .put("expires", now + 3_600_000L);
                Method remPendM = GatewayServer.class.getDeclaredMethod("rememberPendingRotation",
                        String.class, String.class, JSONObject.class, JSONObject.class);
                remPendM.setAccessible(true);
                remPendM.invoke(cxGw, "codex", "id:cx-236", cxAcc, cxR2);

                // Calling CodexAuth.refreshToken(cxInfo, "proactive_expiry") must flush R2 to disk, update expected[0]=R2, and short-circuit with 0 network calls!
                CodexAuth.refreshToken(cxInfo, "proactive_expiry");
                ok("cx-r2-access".equals(cxInfo.accessToken) && "cx-r2-rt".equals(cxInfo.refreshToken),
                        "236 P1 Codex beforeRefresh flushed R2 and short-circuited without remote call");

                // Now simulate a later R2 -> R3 commit on the SAME bound cxInfo: expected[0] was synced to R2 so CAS MUST succeed!
                CodexAuth.SignInInfo cxR3 = new CodexAuth.SignInInfo();
                cxR3.accessToken = "cx-r3-access"; cxR3.refreshToken = "cx-r3-rt";
                cxR3.idToken = "cx-r3-id"; cxR3.expiresAt = now + 7_200_000L; cxR3.lastRefresh = now;
                cxInfo.refreshCommit.commit(cxInfo, cxR3);
                String savedDisk = new String(java.nio.file.Files.readAllBytes(cxCfgPath), StandardCharsets.UTF_8);
                ok(savedDisk.contains("cx-r3-access") && savedDisk.contains("cx-r3-rt"),
                        "236 P1 Codex subsequent R2->R3 commit succeeded because expected[0] updated after pending flush");
            } finally {
                cxGw.stop();
            }

            // 3) P1: TokenMaintenance schedules pendingRotation immediately (deadline=0L) even when old refresh is SPENT(s), and flushes MiniMax pending without network
            java.nio.file.Path tmDir = java.nio.file.Files.createDirectory(dir.resolve("tm_236"));
            java.nio.file.Path tmCfgPath = tmDir.resolve("config.json");
            JSONObject clAcc = new JSONObject().put("id", "cl-236").put("type", "oauth").put("enabled", true)
                    .put("access", "cl-r1").put("token", "cl-r1").put("refresh", "cl-rt-r1").put("expires", now + 3_600_000L);
            JSONObject mmAcc = new JSONObject().put("id", "mm-236").put("type", "oauth").put("enabled", true)
                    .put("access", "mm-r1").put("token", "mm-r1").put("refresh", "mm-rt-r1").put("expires", now + 3_600_000L);
            JSONObject tmCfg = MultiAccountGatewayOfflineTest.config(new JSONArray()
                    .put(new JSONObject().put("id", "cline").put("enabled", true).put("accounts", new JSONArray().put(clAcc)))
                    .put(new JSONObject().put("id", "minimax-code").put("enabled", true).put("accounts", new JSONArray().put(mmAcc))));
            GatewayServer tmGw = MultiAccountGatewayOfflineTest.gateway(tmCfg, tmCfgPath);
            ResponsesGatewayOfflineTest.set(tmGw, "miniMaxJournal", MiniMaxTestJournal.fixture(tmDir.toFile()));
            try {
                Method spentM = GatewayServer.class.getDeclaredMethod("noteSpentRefreshFence", String.class, String.class);
                spentM.setAccessible(true);
                spentM.invoke(tmGw, "cline", "cl-rt-r1");
                Method remPendM = GatewayServer.class.getDeclaredMethod("rememberPendingRotation",
                        String.class, String.class, JSONObject.class, JSONObject.class);
                remPendM.setAccessible(true);
                JSONObject clR2 = new JSONObject(clAcc.toString()).put("access", "cl-r2").put("token", "cl-r2").put("refresh", "cl-rt-r2");
                JSONObject mmR2 = new JSONObject(mmAcc.toString()).put("access", "mm-r2").put("token", "mm-r2").put("refresh", "mm-rt-r2");
                remPendM.invoke(tmGw, "cline", "id:cl-236", clAcc, clR2);
                remPendM.invoke(tmGw, "minimax-code", "id:mm-236", mmAcc, mmR2);

                Method deadlineM = GatewayServer.class.getDeclaredMethod("scheduledTokenDeadline", String.class, JSONObject.class);
                deadlineM.setAccessible(true);
                long clDue = (Long) deadlineM.invoke(tmGw, "cline", clAcc);
                long mmDue = (Long) deadlineM.invoke(tmGw, "minimax-code", mmAcc);
                ok(clDue == 0L && mmDue == 0L,
                        "236 P1 scheduledTokenDeadline returns 0L for pendingRotation accounts (cline=" + clDue + ", minimax=" + mmDue + ")");
            } finally {
                tmGw.stop();
            }

            // 4) P2: ZCode mixed pool (gift-only account + explicit Coding Plan account) does NOT hide paid models in GatewayAccessCatalog
            JSONObject zcMixCfg = MultiAccountGatewayOfflineTest.config(new JSONArray().put(new JSONObject()
                    .put("id", "zcode").put("protocol", "openai").put("enabled", true).put("status", "ported")
                    .put("models", new JSONArray().put("glm-5").put("glm-4.7"))
                    .put("keys", new JSONArray().put("zc-pro-key"))
                    .put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "zc-gift-1").put("enabled", true).put("jwt", "header.payload.sig").put("plan", ""))
                            .put(new JSONObject().put("id", "zc-pro-2").put("enabled", true).put("token", "zc-pro-key").put("plan", "pro")))));
            JSONObject catalog = GatewayAccessCatalog.build(zcMixCfg, now, (jwt, dev) -> null);
            JSONArray catModels = catalog.optJSONArray("models");
            boolean foundGlm5 = false;
            for (int i = 0; catModels != null && i < catModels.length(); i++) {
                if ("zcode/glm-5".equals(catModels.optJSONObject(i).optString("id"))) foundGlm5 = true;
            }
            ok(foundGlm5, "236 P2 ZCode mixed pool preserves Coding Plan models alongside gift-only account");

            // 5) P1/P2 source contracts: BackupActivityController uiAlive + AccountTransferController onActivityResumed + MainActivity mutex/bridgeAllowed + ZCode OpenAI PAT eviction
            java.nio.file.Path mainActPath = java.nio.file.Paths.get("src/main/java/com/gaeul/allin/MainActivity.java");
            if (!java.nio.file.Files.exists(mainActPath)) mainActPath = java.nio.file.Paths.get("app/src/main/java/com/gaeul/allin/MainActivity.java");
            String mainSrc = new String(java.nio.file.Files.readAllBytes(mainActPath), StandardCharsets.UTF_8);
            String atcSrc = new String(java.nio.file.Files.readAllBytes(mainActPath.resolveSibling("AccountTransferController.java")), StandardCharsets.UTF_8);
            String bacSrc = new String(java.nio.file.Files.readAllBytes(mainActPath.resolveSibling("BackupActivityController.java")), StandardCharsets.UTF_8);
            ok(bacSrc.contains("private boolean uiAlive()") && bacSrc.contains("catch (Throwable e)"),
                    "236 P1 BackupActivityController guards dialog/UI liveness and Throwable cleanup");
            ok(atcSrc.contains("void onActivityResumed()") && atcSrc.contains("restoredPending") && mainSrc.contains("accountTransferController.onActivityResumed()"),
                    "236 P1 AccountTransferController reclaims orphaned restoredPending on Activity resume");
            ok(mainSrc.contains("isCsvExportBusy()") && mainSrc.contains("CSV 导出因页面重建中断") && mainSrc.contains("加密备份因页面重建中断"),
                    "236 P1/P2 MainActivity enforces 3-way file transfer mutex and reports SAF recreation interruption");
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> p = java.nio.file.Files.walk(dir)) {
                p.sorted(java.util.Comparator.reverseOrder()).forEach(x -> { try { java.nio.file.Files.deleteIfExists(x); } catch (java.io.IOException ignored) { } });
            }
        }
    }

    private static void testBuild237FullAuditFixes() throws Exception {
        long now = System.currentTimeMillis();

        // 1) C-P0-1: Expired ZCode JWT on gift-only account with PAT/mirror key MUST NOT expose paid-only models
        String expiredPayload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"exp\":" + ((now / 1000L) - 3600L) + "}").getBytes(StandardCharsets.UTF_8));
        String expiredJwt = "eyJhbGciOiJub25lIn0." + expiredPayload + ".sig";
        JSONObject giftOnlyExpiredPat = new JSONObject()
                .put("id", "zc-gift-exp").put("enabled", true).put("jwt", expiredJwt).put("plan", "")
                .put("token", "mirror-k").put("pat", true).put("bizToken", "biz-1")
                .put("patOrigin", "https://open.bigmodel.cn").put("patOrg", "org1")
                .put("patProject", "proj1").put("patApiKeyId", "key1");
        JSONObject cfgExpiredGiftOnly = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode").put("name", "ZCode").put("protocol", "openai").put("enabled", true).put("status", "ported")
                .put("keys", new JSONArray().put("mirror-k"))
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("accounts", new JSONArray().put(giftOnlyExpiredPat))));
        JSONObject catExpired = GatewayAccessCatalog.build(cfgExpiredGiftOnly, now, (jwt, dev) -> null);
        ok(catExpired.getJSONArray("models").length() == 0,
                "237 C-P0-1 expired gift-only ZCode PAT/mirror MUST hide paid-only GLM-5.3");
        ok(!GatewayAccessCatalog.zcodeHasExplicitPaidCredentials(cfgExpiredGiftOnly.getJSONArray("providers").getJSONObject(0)),
                "237 C-P0-1 gift-only mirror key & PAT without plan is NOT explicit paid credential");

        // Pure manual keys (no jwt session account) or explicit plan account alongside expired gift account IS explicit paid
        JSONObject cfgManualPaid = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode").put("name", "ZCode").put("protocol", "openai").put("enabled", true).put("status", "ported")
                .put("keys", new JSONArray().put("independent-paid-key"))
                .put("models", new JSONArray().put("GLM-5.3"))));
        ok(GatewayAccessCatalog.zcodeHasExplicitPaidCredentials(cfgManualPaid.getJSONArray("providers").getJSONObject(0)),
                "237 C-P0-1 pure manual key without jwt session counts as explicit paid credential");
        ok(GatewayAccessCatalog.build(cfgManualPaid, now, (jwt, dev) -> null).getJSONArray("models").length() == 1,
                "237 C-P0-1 pure manual key exposes Coding Plan models");
        JSONObject cfgMixedPlan = new JSONObject().put("providers", new JSONArray().put(new JSONObject()
                .put("id", "zcode").put("name", "ZCode").put("protocol", "openai").put("enabled", true).put("status", "ported")
                .put("keys", new JSONArray().put("mirror-k"))
                .put("models", new JSONArray().put("GLM-5.3"))
                .put("accounts", new JSONArray().put(giftOnlyExpiredPat)
                        .put(new JSONObject().put("id", "zc-plan").put("enabled", true).put("plan", "GLM Coding Pro").put("token", "plan-k")))));
        ok(GatewayAccessCatalog.zcodeHasExplicitPaidCredentials(cfgMixedPlan.getJSONArray("providers").getJSONObject(0)),
                "237 C-P0-1 explicit plan account unlocks Coding Plan alongside expired gift account");
        ok(GatewayAccessCatalog.build(cfgMixedPlan, now, (jwt, dev) -> null).getJSONArray("models").length() == 1,
                "237 C-P0-1 explicit plan account exposes Coding Plan models in mixed pool");

        // 2) B-P0-2: ContextGuard.applyOutputCap blocks 32-bit int truncation & explicit JSONObject.NULL bypass
        ContextGuard.Config capCfg = new ContextGuard.Config();
        capCfg.enabled = true;
        capCfg.maxContextTokens = 0;
        capCfg.maxOutputTokens = 4096;
        capCfg.maxBodyBytes = 0;
        JSONObject hugeIntPayload = new JSONObject()
                .put("model", "m").put("max_tokens", 4294967297L)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        ContextGuard.Result hugeRes = ContextGuard.fit(hugeIntPayload, capCfg);
        ok(hugeRes.payload.getInt("max_tokens") == 4096,
                "237 B-P0-2 ContextGuard caps 4294967297L instead of 32-bit wrapping to 1");
        JSONObject nullMaxPayload = new JSONObject()
                .put("model", "m").put("max_tokens", JSONObject.NULL)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        ContextGuard.Result nullRes = ContextGuard.fit(nullMaxPayload, capCfg);
        ok(nullRes.payload.getInt("max_tokens") == 4096,
                "237 B-P0-2 ContextGuard caps explicit max_tokens:null instead of bypassing");
        JSONObject anthReq = new JSONObject()
                .put("model", "claude-4").put("max_tokens", 4294967297L)
                .put("thinking", new JSONObject().put("type", "enabled").put("budget_tokens", 4294967297L))
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")));
        JSONObject anthConverted = AnthropicBridge.requestToOpenAI(anthReq);
        ok(anthConverted.getInt("max_tokens") == Integer.MAX_VALUE && "max".equals(anthConverted.optString("reasoning_effort")),
                "237 B-P0-2 AnthropicBridge saturates huge max_tokens & budget_tokens without 32-bit wrap");

        // 3) B-P1-3: BoundedResponse reads multi-hundred-KB GZIPInputStream fast & accurately
        StringBuilder bigJson = new StringBuilder(262144);
        bigJson.append("{\"data\":\"");
        for (int i = 0; i < 200000; i++) bigJson.append('a');
        bigJson.append("\"}");
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(gzOut)) {
            gz.write(bigJson.toString().getBytes(StandardCharsets.UTF_8));
        }
        long t0 = System.nanoTime();
        String decodedGz = BoundedResponse.readUtf8(new java.util.zip.GZIPInputStream(new ByteArrayInputStream(gzOut.toByteArray())), 512 * 1024, 5000L);
        long gzMs = (System.nanoTime() - t0) / 1_000_000L;
        ok(decodedGz.length() == bigJson.length() && gzMs < 2000L,
                "237 B-P1-3 BoundedResponse reads 200KB GZIPInputStream without 1-byte degradation (ms=" + gzMs + ")");

        // 4) A-P0-3: WorkBuddyAuth.Failure 6-arg preserves unknown truncated read & non-spent local expiry
        WorkBuddyAuth.Failure trunc503 = new WorkBuddyAuth.Failure("refresh result unknown; sign in again", false, 503, 0, false, false);
        ok(!trunc503.transientEdgeRefusal && !trunc503.refreshRefused && !trunc503.notSent,
                "237 A-P0-3 WorkBuddy truncated response keeps unknown state instead of releasing fence");
        WorkBuddyAuth.Failure localExp = new WorkBuddyAuth.Failure("refresh unavailable; sign in again", true, 401, 0, false, false);
        ok(localExp.notSent && !localExp.refreshRefused,
                "237 A-P0-3 WorkBuddy local expiry check is notSent and NOT refreshRefused");

        // 5) A-P1-1: billingAdoptRefresh accepts Qoder rotated fields without false 409
        JSONObject qBefore = new JSONObject().put("id", "q1").put("email", "u@q.cn")
                .put("token", "t1").put("refresh", "r1").put("deviceToken", "dt1").put("deviceRefresh", "dr1")
                .put("expiresAt", 1000L).put("catalogRenewedAt", 1000L);
        JSONObject qAfter = new JSONObject().put("id", "q1").put("email", "u@q.cn")
                .put("token", "t2").put("refresh", "r2").put("deviceToken", "dt2").put("deviceRefresh", "dr2")
                .put("expiresAt", 9999L).put("catalogRenewedAt", 9999L);
        GatewayServer.billingAdoptRefresh(qBefore, qAfter);
        ok("dt2".equals(qBefore.optString("deviceToken")) && qBefore.optLong("expiresAt") == 9999L,
                "237 A-P1-1 billingAdoptRefresh adopts Qoder deviceToken/deviceRefresh/expiresAt/catalogRenewedAt");

        // 6) C-P1-5: CatPaw fenced JSON containing embedded ```python code block & multi-text parseTurn
        JSONArray cpTools = new JSONArray().put(new JSONObject().put("type", "function").put("function", new JSONObject()
                .put("name", "write_file")
                .put("parameters", new JSONObject().put("type", "object")
                        .put("properties", new JSONObject().put("content", new JSONObject().put("type", "string"))))));
        String fencedWithInnerTicks = "先写文件：\n```json\n{\"tool_calls\":[{\"name\":\"write_file\",\"arguments\":{\"content\":\"```python\\nprint(1)\\n```\"}}]}\n```\n";
        CatPawToolBridge.SplitResult cpSplit = CatPawToolBridge.splitReply(fencedWithInnerTicks, cpTools, "auto");
        ok(cpSplit.calls.length() == 1
                && "write_file".equals(cpSplit.calls.getJSONObject(0).getJSONObject("function").optString("name"))
                && cpSplit.calls.getJSONObject(0).getJSONObject("function").optString("arguments").contains("```python"),
                "237 C-P1-5 CatPawToolBridge fenced tool call survives embedded triple backticks");
        JSONObject frame1 = new JSONObject()
                .put("type", "message")
                .put("message", new JSONObject().put("model", "m1").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", "Part1-"))
                        .put(new JSONObject().put("type", "tool_use").put("toolCallId", "tc1").put("toolName", "ping").put("toolParams", new JSONObject()))
                        .put(new JSONObject().put("type", "text").put("text", "Part2"))));
        String sseTurn = "data: " + frame1.toString() + "\n"
                + "data: {\"type\":\"result\"}\n";
        JSONObject parsedTurn = CatPawAuth.parseTurn(sseTurn.getBytes(StandardCharsets.UTF_8));
        ok("Part1-Part2".equals(parsedTurn.optString("text")) && parsedTurn.optJSONArray("toolUses").length() == 1,
                "237 C-P1-5 CatPawAuth.parseTurn accumulates multiple text parts in one frame");

        // 7) C-P1-6: CommercialKeyPool single-model overloaded, 402+capacity not PROVIDER, 403 insufficient_quota -> KEY
        CommercialKeyPool.Decision modelOv = CommercialKeyPool.classify(503, null, "Model claude-4 is currently overloaded", false);
        ok(modelOv.retryKey && modelOv.scope == CommercialKeyPool.Scope.KEY_MODEL,
                "237 C-P1-6 CommercialKeyPool single-model overloaded stays KEY_MODEL");
        CommercialKeyPool.Decision quota402Cap = CommercialKeyPool.classify(402, "insufficient_quota", "No balance capacity left", false);
        ok(quota402Cap.retryKey && quota402Cap.scope == CommercialKeyPool.Scope.KEY,
                "237 C-P1-6 CommercialKeyPool 402 with generic capacity word stays KEY not PROVIDER");
        CommercialKeyPool.Decision quota403 = CommercialKeyPool.classify(403, "insufficient_quota", "insufficient balance", false);
        ok(quota403.retryKey && quota403.scope == CommercialKeyPool.Scope.KEY,
                "237 C-P1-6 CommercialKeyPool 403 insufficient_quota fails over to next KEY");

        // 8) C-P2-7 & C-P2-8 & C-P2-11: SamplingParamCompat mutually exclusive, Custom cacheWrite, QoderCheckin null-safe
        JSONObject spBody = new JSONObject().put("temperature", 0.7).put("top_p", 0.9);
        SamplingParamCompat.StripPlan spPlan = SamplingParamCompat.planStripOnRejection(spBody, 400,
                "temperature and top_p cannot be used together");
        ok(spPlan != null && spPlan.body.has("temperature") && !spPlan.body.has("top_p") && spPlan.learnedFlags == 0,
                "237 C-P2-7 SamplingParamCompat treats 'cannot be used together' as bothConflict without poisoning cache");
        CustomMessagesCacheAccounting cmca = new CustomMessagesCacheAccounting();
        long uncached = cmca.adjustUncachedInputForLedger("k1", 10000L, 8600L, 1400L, 9500L);
        ok(uncached == 0L, "237 C-P2-8 CustomMessagesCacheAccounting deducts both cacheRead and cacheWrite");
        ok(!QoderCheckin.eligible(null), "237 C-P2-11 QoderCheckin.eligible(null) is null-safe");

        // 9) D-P1-1 / D-P1-2 / D-P1-5 / B-P2-8: KeepAlive & RootKeepAlive & MainActivity contracts
        String bootScript = RootKeepAlive.buildBootModuleServiceScript("com.gaeul.allin", 10123, "/data/user/0/com.gaeul.allin/files");
        ok(bootScript.contains("UNLOCK_TRIES") && bootScript.contains("--user 0"),
                "237 D-P1-2 RootKeepAlive boot script waits for FBE unlock and passes --user");
        String wdScript = RootKeepAlive.buildWatchdogScript("com.gaeul.allin", 10123, "/data/user/0/com.gaeul.allin/files");
        ok(wdScript.contains("proc_uid_is \"$1\" \"$APP_UID\"") && wdScript.contains("Uid:") && wdScript.contains("freezer.state"),
                "237 D-P2-8 RootKeepAlive watchdog verifies process UID and handles v1 freezer.state");
        ok(WorkBuddyChatSignatures.MAX_TOTAL_CHARS >= 4L * 1024 * 1024 && WorkBuddyChatSignatures.MAX_TOTAL_CHARS <= 16L * 1024 * 1024,
                "237 B-P2-8 WorkBuddyChatSignatures MAX_TOTAL_CHARS stays within bounded 4M-16M chars");
        java.nio.file.Path gsPath = java.nio.file.Paths.get("src/main/java/com/gaeul/allin/GatewayService.java");
        if (!java.nio.file.Files.exists(gsPath)) gsPath = java.nio.file.Paths.get("app/src/main/java/com/gaeul/allin/GatewayService.java");
        String gsSrc = new String(java.nio.file.Files.readAllBytes(gsPath), StandardCharsets.UTF_8);
        String maSrc = new String(java.nio.file.Files.readAllBytes(gsPath.resolveSibling("MainActivity.java")), StandardCharsets.UTF_8);
        ok(gsSrc.contains("3427") && gsSrc.contains("optionalTypeUpgrade"),
                "237 D-P1-1/3 GatewayService uses independent repair PendingIntent 3427 and preserves error on optional FGS upgrade");
        ok(maSrc.contains("dismissActiveJsDialog()") && maSrc.contains("KeepAliveScheduler.cancel(this)"),
                "237 D-P1-5/P2-12 MainActivity guards JS dialogs and cancels KeepAliveScheduler on stopGatewayService");
    }

    private static void testBuild238AccountRoutingFixes() throws Exception {
        long now = System.currentTimeMillis();
        // 1) routingSeat fingerprint survives WorkBuddy sync-models (catalogObservedAt/modelMeta), label change, and OAuth refresh,
        //    while invalidating immediately on uid change, disable, site change, or static-key credential swap.
        JSONObject wbAcc1 = new JSONObject().put("id", "wb_a1").put("uid", "wb-uid-1").put("type", "oauth")
                .put("token", "tok-1").put("access", "acc-1").put("refresh", "ref-1").put("enabled", true)
                .put("models", new JSONArray().put("auto"))
                .put("modelMeta", new JSONObject().put("auto", new JSONObject().put("catalogObservedAt", 1000L)));
        JSONObject wbAcc2 = new JSONObject().put("id", "wb_a2").put("uid", "wb-uid-2").put("type", "oauth")
                .put("token", "tok-2").put("access", "acc-2").put("refresh", "ref-2").put("enabled", true)
                .put("models", new JSONArray().put("auto"))
                .put("modelMeta", new JSONObject().put("auto", new JSONObject().put("catalogObservedAt", 1000L)));
        JSONObject wbProvider = new JSONObject().put("id", "workbuddy").put("protocol", "openai")
                .put("baseUrl", "https://copilot.tencent.com/v2").put("enabled", true).put("accountRouting", "pace")
                .put("models", new JSONArray().put(new JSONObject().put("id", "auto").put("name", "Auto")))
                .put("accounts", new JSONArray().put(wbAcc1).put(wbAcc2)).put("keys", new JSONArray());
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("build238-routing-");
        try {
            GatewayServer gw = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(wbProvider)),
                    tmpDir.resolve("wb.json"));
            try {
                AccountRoutingPolicy policy = (AccountRoutingPolicy) MultiAccountGatewayOfflineTest.invoke(gw, "accountRouter", new Class[]{});
                JSONObject liveProv = MultiAccountGatewayOfflineTest.live(gw).getJSONArray("providers").getJSONObject(0);
                JSONArray liveAccs = liveProv.getJSONArray("accounts");
                // Observe fresh quotas with expiry before sync-models mutates modelMeta & OAuth token rotates
                JSONObject al1 = AccountRoutingPolicyOfflineTest.allowance(1000, 600, now + 86400000L);
                al1.getJSONArray("windows").getJSONObject(0).put("runsOutAt", now + 7200000L).put("runsOut", 50);
                JSONObject al2 = AccountRoutingPolicyOfflineTest.allowance(1000, 900, now + 86400000L);
                al2.getJSONArray("windows").getJSONObject(0).put("runsOutAt", now + 3600000L).put("runsOut", 100);
                AccountRoutingPolicy.Seat s1Before = (AccountRoutingPolicy.Seat) MultiAccountGatewayOfflineTest.invoke(
                        gw, "routingSeat", new Class[]{String.class, JSONObject.class}, "workbuddy", new JSONObject(liveAccs.getJSONObject(0).toString()));
                AccountRoutingPolicy.Seat s2Before = (AccountRoutingPolicy.Seat) MultiAccountGatewayOfflineTest.invoke(
                        gw, "routingSeat", new Class[]{String.class, JSONObject.class}, "workbuddy", new JSONObject(liveAccs.getJSONObject(1).toString()));
                policy.observe(s1Before, al1, now);
                policy.observe(s2Before, al2, now);
                // Simulate sync-models stamping new catalogObservedAt + label rename + OAuth token refresh
                liveAccs.getJSONObject(0).put("modelMeta", new JSONObject().put("auto", new JSONObject().put("catalogObservedAt", now + 5555L)));
                liveAccs.getJSONObject(0).put("label", "Renamed Ciel").put("token", "tok-1-rotated").put("access", "acc-1-rotated");
                liveAccs.getJSONObject(1).put("modelMeta", new JSONObject().put("auto", new JSONObject().put("catalogObservedAt", now + 5555L)));
                java.util.function.Supplier<fi.iki.elonen.NanoHTTPD.IHTTPSession> getRoutingReq = () -> {
                    fi.iki.elonen.NanoHTTPD.IHTTPSession base = RoutingSetupOfflineTest.request("127.0.0.1", "/api/providers/account-routing", "GET", "", null);
                    return (fi.iki.elonen.NanoHTTPD.IHTTPSession) java.lang.reflect.Proxy.newProxyInstance(
                            Audit214To221FixOfflineTest.class.getClassLoader(),
                            new Class[]{fi.iki.elonen.NanoHTTPD.IHTTPSession.class},
                            (p, m, a) -> "getParms".equals(m.getName())
                                    ? java.util.Collections.singletonMap("provider", "workbuddy")
                                    : m.invoke(base, a));
                };
                fi.iki.elonen.NanoHTTPD.Response arPaceResp = gw.serve(getRoutingReq.get());
                JSONObject arPace = new JSONObject(ResponsesGatewayOfflineTest.read(arPaceResp.getData()));
                arPaceResp.close();
                ok("expiry".equals(arPace.optString("basis")) && "auto".equals(arPace.optString("model")),
                        "238 WorkBuddy pace basis stays expiry after sync-models/OAuth refresh and extracts object model id: " + arPace);
                liveProv.put("accountRouting", "usage");
                fi.iki.elonen.NanoHTTPD.Response arUsageResp = gw.serve(getRoutingReq.get());
                JSONObject arUsage = new JSONObject(ResponsesGatewayOfflineTest.read(arUsageResp.getData()));
                arUsageResp.close();
                ok("allowance".equals(arUsage.optString("basis")),
                        "238 WorkBuddy usage basis stays allowance after sync-models/OAuth refresh: " + arUsage);
                // Changing stable identity uid MUST invalidate cached quota
                liveAccs.getJSONObject(0).put("uid", "wb-uid-different");
                fi.iki.elonen.NanoHTTPD.Response arChangedResp = gw.serve(getRoutingReq.get());
                JSONObject arChanged = new JSONObject(ResponsesGatewayOfflineTest.read(arChangedResp.getData()));
                arChangedResp.close();
                ok("recent_tokens".equals(arChanged.optString("basis")),
                        "238 changing uid invalidates cached quota: " + arChanged);
                // Static key without stable identity MUST invalidate when credential changes
                JSONObject staticA = new JSONObject().put("id", "sk_1").put("type", "api").put("token", "sk-old").put("enabled", true);
                JSONObject staticB = new JSONObject().put("id", "sk_1").put("type", "api").put("token", "sk-new").put("enabled", true);
                AccountRoutingPolicy.Seat seatA = (AccountRoutingPolicy.Seat) MultiAccountGatewayOfflineTest.invoke(
                        gw, "routingSeat", new Class[]{String.class, JSONObject.class}, "workbuddy", staticA);
                AccountRoutingPolicy.Seat seatB = (AccountRoutingPolicy.Seat) MultiAccountGatewayOfflineTest.invoke(
                        gw, "routingSeat", new Class[]{String.class, JSONObject.class}, "workbuddy", staticB);
                ok(!seatA.fingerprint.equals(seatB.fingerprint),
                        "238 static key without stable identity invalidates fingerprint on token swap");
            } finally {
                gw.stop();
            }

            // 2) 3-account failover ordering via accountCandidates respects usage policy
            JSONArray threeAccs = new JSONArray();
            for (int i = 0; i < 3; i++) {
                threeAccs.put(new JSONObject().put("id", "wb3_" + i).put("uid", "u3-" + i).put("type", "oauth")
                        .put("token", "tok3-" + i).put("enabled", true).put("models", new JSONArray().put("auto")));
            }
            JSONObject wb3 = new JSONObject().put("id", "workbuddy").put("protocol", "openai")
                    .put("baseUrl", "https://copilot.tencent.com/v2").put("enabled", true).put("accountRouting", "usage")
                    .put("models", new JSONArray().put("auto")).put("accounts", threeAccs).put("keys", new JSONArray());
            GatewayServer gw3 = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(wb3)),
                    tmpDir.resolve("wb3.json"));
            try {
                AccountRoutingPolicy policy3 = (AccountRoutingPolicy) MultiAccountGatewayOfflineTest.invoke(gw3, "accountRouter", new Class[]{});
                JSONArray live3 = MultiAccountGatewayOfflineTest.live(gw3).getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
                // acc0: 90% (primary), acc1: 15% (worst), acc2: 75% (second best)
                double[] lefts = {90, 15, 75};
                for (int i = 0; i < 3; i++) {
                    AccountRoutingPolicy.Seat seat = (AccountRoutingPolicy.Seat) MultiAccountGatewayOfflineTest.invoke(
                            gw3, "routingSeat", new Class[]{String.class, JSONObject.class}, "workbuddy", live3.getJSONObject(i));
                    policy3.observe(seat, AccountRoutingPolicyOfflineTest.allowance(100, lefts[i], 0), now);
                }
                java.util.List<?> candidates = RoutingSetupOfflineTest.candidates(gw3, "workbuddy/auto");
                ok(candidates.size() == 3, "238 3-account candidate expansion has 3 targets");
                String c0 = ((JSONObject) MultiAccountGatewayOfflineTest.field(candidates.get(0), "account")).optString("id");
                String c1 = ((JSONObject) MultiAccountGatewayOfflineTest.field(candidates.get(1), "account")).optString("id");
                String c2 = ((JSONObject) MultiAccountGatewayOfflineTest.field(candidates.get(2), "account")).optString("id");
                ok("wb3_0".equals(c0) && "wb3_2".equals(c1) && "wb3_1".equals(c2),
                        "238 usage failover orders 3 accounts 90% -> 75% -> 15%, got " + c0 + "," + c1 + "," + c2);
            } finally {
                gw3.stop();
            }

            // 3) ZCode gift multi-account honors rotate strategy
            JSONArray zcAccs = new JSONArray()
                    .put(new JSONObject().put("id", "zc_g1").put("uid", "zu1").put("jwt", "jwt-g1").put("device", "dev-1").put("site", "zai").put("enabled", true))
                    .put(new JSONObject().put("id", "zc_g2").put("uid", "zu2").put("jwt", "jwt-g2").put("device", "dev-2").put("site", "zai").put("enabled", true));
            JSONObject zcProv = new JSONObject().put("id", "zcode").put("protocol", "openai")
                    .put("baseUrl", "https://api.z.ai/v1").put("enabled", true).put("accountRouting", "rotate")
                    .put("models", new JSONArray().put("glm-4.5")).put("accounts", zcAccs).put("keys", new JSONArray());
            GatewayServer gwZ = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(zcProv)),
                    tmpDir.resolve("zc.json"));
            try {
                java.util.List<String> openedJwts = new java.util.ArrayList<>();
                gwZ.setGiftTransportForTest(new GatewayServer.GiftTransport() {
                    public JSONObject summary(String jwt, String device) {
                        return new JSONObject().put("ok", true).put("complete", true)
                                .put("models", new JSONArray().put("glm-4.5"))
                                .put("buckets", new JSONArray().put(new JSONObject().put("model", "glm-4.5").put("remaining", 10)));
                    }
                    public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed) {
                        openedJwts.add(jwt);
                        ZCodeGift.Stream st = new ZCodeGift.Stream();
                        st.status = 200;
                        st.observed = true;
                        st.sent = true;
                        st.sends = 1;
                        String sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":5,\"output_tokens\":0}}}\n\n"
                                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                                + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
                                + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                                + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}\n\n"
                                + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
                        st.is = new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8));
                        return st;
                    }
                });
                String chatBody = new JSONObject().put("model", "zcode/glm-4.5").put("stream", true)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString();
                fi.iki.elonen.NanoHTTPD.Response r1 = gwZ.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST", chatBody, "fixture-inference"));
                int s1 = r1.getStatus().getRequestStatus();
                String b1 = ResponsesGatewayOfflineTest.read(r1.getData()); r1.close();
                fi.iki.elonen.NanoHTTPD.Response r2 = gwZ.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST", chatBody, "fixture-inference"));
                int s2 = r2.getStatus().getRequestStatus();
                String b2 = ResponsesGatewayOfflineTest.read(r2.getData()); r2.close();
                ok(s1 == 200 && s2 == 200 && b1.contains("ok") && b2.contains("ok") && openedJwts.size() == 2 && !openedJwts.get(0).equals(openedJwts.get(1)),
                        "238 ZCode gift rotate distributes across both gift accounts: s=" + s1 + "/" + s2 + " jwts=" + openedJwts + " b1=" + b1);
            } finally {
                gwZ.setGiftTransportForTest(null);
                gwZ.stop();
            }
        } finally {
            MultiAccountGatewayOfflineTest.clean(tmpDir);
        }
    }

    private static void testBuild243AuditFixes() throws Exception {
        // 1) Doubao deleteConversationOnWorker: 401/403/500 must NOT absorb Set-Cookie; 200 MUST absorb;
        //    stale snapshot cleanup must NOT overwrite a re-logged-in live session.
        int[] statuses = {401, 403, 500, 200};
        String[] cookieVals = {"sid_guard=poison401", "ttwid=waf403", "sessionid_ss=gone500; Max-Age=0", "ttwid=fresh200"};
        for (int i = 0; i < statuses.length; i++) {
            final int st = statuses[i];
            final String sc = cookieVals[i];
            try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))) {
                int port = ss.getLocalPort();
                Thread server = new Thread(() -> {
                    try (java.net.Socket sock = ss.accept()) {
                        sock.setSoTimeout(3000);
                        java.io.InputStream in = sock.getInputStream();
                        byte[] buf = new byte[4096];
                        int n = in.read(buf);
                        if (n < 0) return;
                        String resp = "HTTP/1.1 " + st + " Test\r\n"
                                + "Content-Type: application/json\r\n"
                                + "Set-Cookie: " + sc + "; Path=/; Domain=work.doubao.com\r\n"
                                + "Content-Length: 2\r\nConnection: close\r\n\r\n{}";
                        sock.getOutputStream().write(resp.getBytes(StandardCharsets.US_ASCII));
                        sock.getOutputStream().flush();
                    } catch (Throwable ignored) { }
                });
                server.setDaemon(true);
                server.start();
                JSONObject acc = new JSONObject().put("id", "db1").put("cookie", "sessionid=old_sid; ttwid=old_tt");
                java.util.List<String> observed = new java.util.ArrayList<>();
                DoubaoWorkAuth.ConnectionFactory fac = urlStr -> (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
                DoubaoWorkAuth.withCookieObserver(observed::addAll,
                        () -> DoubaoWorkAuth.deleteConversationOnWorker(acc, "123456789", fac, "http://127.0.0.1:" + port));
                server.join(2000L);
                if (st >= 200 && st < 300) {
                    ok(observed.size() == 1 && observed.get(0).contains("ttwid=fresh200"),
                            "243 Doubao cleanup 200 absorbs Set-Cookie: " + observed);
                } else {
                    ok(observed.isEmpty(), "243 Doubao cleanup " + st + " must NOT absorb Set-Cookie: " + observed);
                }
            }
        }
        ok(DoubaoWorkAuth.sameSessionIdentity("sessionid=s1; ttwid=a", "sessionid=s1; ttwid=b"),
                "243 Doubao sameSessionIdentity true for matching sessionid");
        ok(!DoubaoWorkAuth.sameSessionIdentity("sessionid=old_s; ttwid=a", "sessionid=new_s; ttwid=b"),
                "243 Doubao sameSessionIdentity false when sessionid changed after relogin");
        java.nio.file.Path tmpDir = java.nio.file.Files.createTempDirectory("build243-audit-");
        try {
            JSONObject dbProv = new JSONObject().put("id", "doubao-work").put("protocol", "openai").put("enabled", true)
                    .put("accounts", new JSONArray().put(new JSONObject()
                            .put("id", "db_live").put("cookie", "sessionid=new_login; ttwid=live_tt")
                            .put("token", "sessionid=new_login; ttwid=live_tt").put("enabled", true)))
                    .put("keys", new JSONArray()).put("models", new JSONArray());
            GatewayServer gwDb = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(dbProv)), tmpDir.resolve("db.json"));
            try {
                Method absorbM = GatewayServer.class.getDeclaredMethod("absorbDoubaoSetCookies", JSONObject.class, java.util.List.class);
                absorbM.setAccessible(true);
                JSONObject staleSnap = new JSONObject().put("id", "db_live").put("cookie", "sessionid=old_login; ttwid=stale_tt");
                absorbM.invoke(gwDb, staleSnap, java.util.Collections.singletonList("ttwid=poisoned_by_old_cleanup; Path=/"));
                String afterStale = MultiAccountGatewayOfflineTest.live(gwDb).getJSONArray("providers")
                        .getJSONObject(0).getJSONArray("accounts").getJSONObject(0).optString("cookie");
                ok(afterStale.contains("ttwid=live_tt") && !afterStale.contains("poisoned_by_old_cleanup"),
                        "243 stale Doubao cleanup snapshot cannot poison re-logged-in live account: " + afterStale);
            } finally {
                gwDb.stop();
            }

            // 2) KeepAliveScheduler.shouldDedupeStartRestricted: monotonic dedupe immune to wall-clock rollback/jump + reboot fallback
            long t0Wall = 1_700_000_100_000L;
            long t0Elap = 500_000L;
            ok(KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall + 10_000L, t0Wall, t0Elap + 10_000L, t0Elap),
                    "243 KeepAlive dedupes within 60s normal forward time");
            ok(KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall - 7_200_000L, t0Wall, t0Elap + 10_000L, t0Elap),
                    "243 KeepAlive dedupes when wall clock rolls back 2h within 60s elapsed");
            ok(KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall + 10_800_000L, t0Wall, t0Elap + 25_000L, t0Elap),
                    "243 KeepAlive dedupes when wall clock jumps forward 3h within 60s elapsed");
            ok(!KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall - 7_200_000L, t0Wall, t0Elap + 65_000L, t0Elap),
                    "243 KeepAlive records real new event after 65s elapsed even while wall clock stays rolled back");
            ok(KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall + 20_000L, t0Wall, 15_000L, t0Elap),
                    "243 KeepAlive falls back to wall clock after reboot (elapsed reset) within 60s");
            ok(!KeepAliveScheduler.shouldDedupeStartRestricted(t0Wall + 65_000L, t0Wall, 15_000L, t0Elap),
                    "243 KeepAlive falls back to wall clock after reboot past 60s");

            // 3) MiniMaxRefreshJournal.abandonUnsent write failure + GatewayServer deferred abandon queue recovery
            final boolean[] failSync = {false};
            final boolean[] failAbandon = {false};
            java.nio.file.Path mmJournalDir = java.nio.file.Files.createDirectories(tmpDir.resolve("mm-journal"));
            MiniMaxRefreshJournal flakeyJournal = new MiniMaxRefreshJournal(mmJournalDir.toFile()) {
                @Override void syncDirectory() throws java.io.IOException {
                    if (failSync[0]) throw new java.io.IOException("injected abandon sync failure");
                }
                @Override boolean abandonUnsent(Ticket ticket) throws java.io.IOException {
                    if (failAbandon[0]) throw new java.io.IOException("injected abandon write failure");
                    return super.abandonUnsent(ticket);
                }
            };
            MiniMaxRefreshJournal.Ticket mmSyncTicket = flakeyJournal.begin("mm0", "mm-refresh-sync-243");
            failSync[0] = true;
            boolean syncAbandonThrew = false;
            try { flakeyJournal.abandonUnsent(mmSyncTicket); } catch (java.io.IOException expected) { syncAbandonThrew = true; }
            failSync[0] = false;
            ok(syncAbandonThrew, "243 MiniMax abandonUnsent propagates IOException on directory sync failure");

            // Simulate write failure before stateFile swap -> ticket stays pending/Blocked on disk,
            // GatewayServer queues it in pendingMiniMaxAbandons and flushes automatically once I/O recovers.
            JSONObject mmProv = new JSONObject().put("id", "minimax-code").put("protocol", "openai").put("enabled", true)
                    .put("accounts", new JSONArray()).put("keys", new JSONArray()).put("models", new JSONArray());
            GatewayServer gwMm = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(mmProv)), tmpDir.resolve("mm-gw.json"));
            try {
                gwMm.setMiniMaxJournalForTests(flakeyJournal);
                Method abandonBestM = GatewayServer.class.getDeclaredMethod("abandonMiniMaxTicketBestEffort", MiniMaxRefreshJournal.Ticket.class, String.class);
                abandonBestM.setAccessible(true);
                Method flushAbandonsM = GatewayServer.class.getDeclaredMethod("flushPendingMiniMaxAbandons");
                flushAbandonsM.setAccessible(true);

                MiniMaxRefreshJournal.Ticket mmTicket = flakeyJournal.begin("mm1", "mm-refresh-243");
                failAbandon[0] = true;
                abandonBestM.invoke(gwMm, mmTicket, "test_write_fail");
                boolean stillBlocked = false;
                try { flakeyJournal.begin("mm1", "mm-refresh-243"); } catch (MiniMaxRefreshJournal.Blocked expected) { stillBlocked = true; }
                ok(stillBlocked, "243 MiniMax journal remains fail-closed while abandon write fails");

                failAbandon[0] = false;
                // Verify flushPendingMiniMaxAbandons succeeds even when thread is interrupted and preserves interrupt flag
                Thread.currentThread().interrupt();
                try {
                    flushAbandonsM.invoke(gwMm);
                    ok(Thread.interrupted(), "244 flushPendingMiniMaxAbandons preserves caller interrupt flag");
                } finally {
                    Thread.interrupted();
                }
                MiniMaxRefreshJournal.Ticket mmTicket2 = flakeyJournal.begin("mm1", "mm-refresh-243");
                ok(mmTicket2 != null && flakeyJournal.abandonUnsent(mmTicket2),
                        "243 GatewayServer flushPendingMiniMaxAbandons unblocks refresh once I/O recovers");

                // Verify retireForRestore clears deferred pendingMiniMaxAbandons queue
                MiniMaxRefreshJournal.Ticket mmTicket3 = flakeyJournal.begin("mm1", "mm-refresh-244-retire");
                failAbandon[0] = true;
                abandonBestM.invoke(gwMm, mmTicket3, "test_retire_clear");
                gwMm.retireForRestore();
                java.lang.reflect.Field qField = GatewayServer.class.getDeclaredField("pendingMiniMaxAbandons");
                qField.setAccessible(true);
                java.util.List<?> qAfterRetire = (java.util.List<?>) qField.get(gwMm);
                ok(qAfterRetire == null || qAfterRetire.isEmpty(),
                        "244 retireForRestore clears pendingMiniMaxAbandons queue");
            } finally {
                gwMm.stop();
            }

            // 4) AllInRawHeaderInputStream rejects duplicate Host (400) and HTTP/1.0 + Transfer-Encoding (400)
            Method readParsedM = AllInRawHeaderInputStream.class.getDeclaredMethod("readParsedHeader");
            readParsedM.setAccessible(true);
            String dupHostReq = "GET /v1/models HTTP/1.1\r\nHost: a.local\r\nHost: b.local\r\n\r\n";
            ByteArrayOutputStream dupHostOut = new ByteArrayOutputStream();
            boolean dupHostRejected = false;
            try (AllInRawHeaderInputStream in = new AllInRawHeaderInputStream(
                    new ByteArrayInputStream(dupHostReq.getBytes(StandardCharsets.US_ASCII)), dupHostOut)) {
                try { readParsedM.invoke(in); } catch (java.lang.reflect.InvocationTargetException ite) {
                    dupHostRejected = ite.getCause() instanceof java.io.IOException;
                }
            }
            ok(dupHostRejected && dupHostOut.toString(StandardCharsets.US_ASCII.name()).startsWith("HTTP/1.1 400"),
                    "243 AllInRawHeaderInputStream rejects duplicate Host with 400: " + dupHostOut.toString());

            String http10TeReq = "POST /v1/chat/completions HTTP/1.0\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n";
            ByteArrayOutputStream http10TeOut = new ByteArrayOutputStream();
            boolean http10TeRejected = false;
            try (AllInRawHeaderInputStream in = new AllInRawHeaderInputStream(
                    new ByteArrayInputStream(http10TeReq.getBytes(StandardCharsets.US_ASCII)), http10TeOut)) {
                try { readParsedM.invoke(in); } catch (java.lang.reflect.InvocationTargetException ite) {
                    http10TeRejected = ite.getCause() instanceof java.io.IOException;
                }
            }
            ok(http10TeRejected && http10TeOut.toString(StandardCharsets.US_ASCII.name()).startsWith("HTTP/1.1 400"),
                    "243 AllInRawHeaderInputStream rejects HTTP/1.0 + Transfer-Encoding with 400: " + http10TeOut.toString());

            String validReq = "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n";
            ByteArrayOutputStream validOut = new ByteArrayOutputStream();
            try (AllInRawHeaderInputStream in = new AllInRawHeaderInputStream(
                    new ByteArrayInputStream(validReq.getBytes(StandardCharsets.US_ASCII)), validOut)) {
                ok(readParsedM.invoke(in) != null && validOut.size() == 0,
                        "243 AllInRawHeaderInputStream accepts valid HTTP/1.1 request");
            }

            // 5) ZCode expired-JWT + static key returns 401 (no paid fallback), true mixed pool (plan + free jwt) allows coding plan, dead code removed
            java.util.function.LongFunction<String> makeJwt = expSec ->
                    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8))
                            + "."
                            + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(("{\"exp\":" + expSec + "}").getBytes(StandardCharsets.UTF_8))
                            + ".sig";
            String expiredJwt = makeJwt.apply(1_000_000L);
            String activeJwt = makeJwt.apply(System.currentTimeMillis() / 1000L + 7200L);
            JSONObject zcExpiredProv = new JSONObject().put("id", "zcode").put("protocol", "openai").put("enabled", true)
                    .put("baseUrl", "https://open.bigmodel.cn/api/coding/paas/v4")
                    .put("accounts", new JSONArray().put(new JSONObject().put("id", "z_exp").put("enabled", true).put("jwt", expiredJwt)))
                    .put("keys", new JSONArray().put("sk-static-should-not-bypass"))
                    .put("models", new JSONArray().put("glm-4.5"));
            GatewayServer gwZcExp = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(zcExpiredProv)), tmpDir.resolve("zc-exp.json"));
            try {
                String chatBody = new JSONObject().put("model", "zcode/glm-4.5").put("stream", false)
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"))).toString();
                fi.iki.elonen.NanoHTTPD.Response resp = gwZcExp.serve(
                        RoutingSetupOfflineTest.request("127.0.0.1", "/v1/chat/completions", "POST", chatBody, "fixture-inference"));
                int code = resp.getStatus().getRequestStatus();
                String body = ResponsesGatewayOfflineTest.read(resp.getData());
                resp.close();
                ok(code == 401 && body.contains("会话已过期"),
                        "243 ZCode expired-only JWT + static key returns 401 instead of falling back to paid key: code=" + code + " body=" + body);
            } finally {
                gwZcExp.stop();
            }

            JSONObject zcMixedProv = new JSONObject().put("id", "zcode").put("protocol", "openai").put("enabled", true)
                    .put("accounts", new JSONArray()
                            .put(new JSONObject().put("id", "z_free").put("enabled", true).put("jwt", activeJwt))
                            .put(new JSONObject().put("id", "z_paid").put("enabled", true).put("plan", "coding-pro").put("token", "pat-paid")))
                    .put("keys", new JSONArray()).put("models", new JSONArray().put("glm-4.5"));
            GatewayServer gwZcMixed = MultiAccountGatewayOfflineTest.gateway(
                    MultiAccountGatewayOfflineTest.config(new JSONArray().put(zcMixedProv)), tmpDir.resolve("zc-mixed.json"));
            try {
                Method hasPaidM = GatewayServer.class.getDeclaredMethod("hasZCodeCodingPlanCredentials");
                hasPaidM.setAccessible(true);
                ok(Boolean.TRUE.equals(hasPaidM.invoke(gwZcMixed)),
                        "243 ZCode true mixed pool (explicit plan account + free jwt) enables coding plan credentials");
            } finally {
                gwZcMixed.stop();
            }
            boolean deadRemoved = false;
            try { GatewayServer.class.getDeclaredMethod("hasZCodePlanAccount"); } catch (NoSuchMethodException expected) { deadRemoved = true; }
            ok(deadRemoved, "243 dead method GatewayServer.hasZCodePlanAccount is removed");

            java.nio.file.Path gsPath = java.nio.file.Paths.get("src/main/java/com/gaeul/allin/GatewayService.java");
            if (!java.nio.file.Files.exists(gsPath)) gsPath = java.nio.file.Paths.get("app/src/main/java/com/gaeul/allin/GatewayService.java");
            String gsSrc = new String(java.nio.file.Files.readAllBytes(gsPath), StandardCharsets.UTF_8);
            ok(gsSrc.contains("boolean previousTyped = TYPED_FOREGROUND_OK;") && gsSrc.contains("TYPED_FOREGROUND_OK = previousTyped;"),
                    "243 GatewayService snapshots and restores TYPED_FOREGROUND_OK on failed optional upgrade");
        } finally {
            MultiAccountGatewayOfflineTest.clean(tmpDir);
        }
    }

    public static void main(String[] args) throws Exception {
        testP0_1AndP1_10RootKeepAliveContracts();
        testP0_4ZstdWindowLogCap();
        testP0_5AndP1_7WorkBuddyErrorBodyAndRebase();
        testP0_6AndP1_8CatPawStreamFlush();
        testP0_7DoubaoWorkScrubbing();
        testP0_8AndP1_5CustomCacheRebound();
        testP1_1ChunkedCloseAndBodyView();
        testP1_2BoundedSseConcurrentClose();
        testP1_4AccountRoutingZeroShortWindow();
        testP1_5OutputCapMemoryStoresRawStated();
        testP1_12QoderChinesePunctuationWindow();
        testBuild223BodyLimitAndBudgetConsistency();
        testBuild223WorkBuddyAfterToolsScopeAndTtl();
        testBuild223AntigravityDisabledHardSkipAndClear();
        testBuild224SelfAuditFixes();
        testBuild225CrossAuditFixes();
        testBuild226ReviewFixes();
        testBuild228ReviewFixes();
        testBuild229ReviewFixes();
        testBuild230WorkBuddyPlanBFixes();
        testBuild231MultiProviderAntiDisconnectFixes();
        testBuild232AntiDisconnectAuditFixes();
        testBuild233SelfAuditFixes();
        testBuild234FriendAuditFixes();
        testBuild235ExportCollisionAndAuditHardening();
        testBuild236FinalAuditFixes();
        testBuild237FullAuditFixes();
        testBuild238AccountRoutingFixes();
        testBuild243AuditFixes();
        System.out.println("Audit214To221FixOfflineTest PASS: " + checks + " checks");
    }
}
