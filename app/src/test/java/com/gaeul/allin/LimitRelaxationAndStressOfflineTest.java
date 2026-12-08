package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.AllInClientHandler;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

/**
 * Comprehensive boundary and multi-threaded stress test for build 219 limit relaxations:
 * P0 (64 KiB headers via AllInClientHandler, chunked + gzip + zstd ingress & bomb defense,
 * dynamic 3x IngressMemoryBudget, BoundedSseReader 4M/8M/dynamic active cap,
 * WorkBuddyChatSignatures dynamic heap budget + onTrimMemory eviction) + P1/P2 provider ceilings.
 */
public final class LimitRelaxationAndStressOfflineTest {
    private static int checks;

    private static void check(boolean cond, String label) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + label);
    }

    private static String repeat(char c, int count) {
        char[] arr = new char[count];
        Arrays.fill(arr, c);
        return new String(arr);
    }

    private static byte[] gzip(byte[] plain) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(plain);
        }
        return out.toByteArray();
    }

    private static byte[] chunkEncode(byte[] raw, int chunkSize, boolean withExtensionsAndTrailers) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int off = 0;
        int idx = 0;
        while (off < raw.length) {
            int len = Math.min(chunkSize, raw.length - off);
            String hdr = Integer.toHexString(len) + (withExtensionsAndTrailers ? ";ext=" + (idx++) : "") + "\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.write(raw, off, len);
            out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            off += len;
        }
        out.write("0\r\n".getBytes(StandardCharsets.US_ASCII));
        if (withExtensionsAndTrailers) {
            out.write("X-Checksum: ok\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static final class EchoHandlerServer extends NanoHTTPD {
        final AtomicInteger served = new AtomicInteger();

        EchoHandlerServer() throws IOException {
            super("127.0.0.1", 0);
            start(5000, false);
        }

        @Override
        protected ClientHandler createClientHandler(Socket socket, InputStream input) {
            return new AllInClientHandler(this, socket, input);
        }

        @Override
        public Response serve(IHTTPSession session) {
            served.incrementAndGet();
            IngressBody.Result r = IngressBody.read(session.getInputStream(), session.getHeaders(),
                    session.getMethod().name(), IngressBody.DEFAULT_LIMIT);
            try {
                if (!r.ok()) {
                    Response.IStatus st = new Response.IStatus() {
                        public String getDescription() { return r.status + " Error"; }
                        public int getRequestStatus() { return r.status; }
                    };
                    Response err = newFixedLengthResponse(st, "text/plain", r.classification + ":" + r.message);
                    err.closeConnection(true);
                    return err;
                }
                String beta = session.getHeaders().getOrDefault("anthropic-beta", "");
                String xLarge = session.getHeaders().getOrDefault("x-large-meta", "");
                String hash = sha256Hex(r.text.getBytes(StandardCharsets.UTF_8));
                return newFixedLengthResponse(Response.Status.OK, "text/plain",
                        "OK|len=" + r.bytesRead + "|beta=" + beta.length() + "|xlarge=" + xLarge.length() + "|sha=" + hash);
            } catch (Exception e) {
                Response err = newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.toString());
                err.closeConnection(true);
                return err;
            } finally {
                r.close();
            }
        }
    }

    private static String readHttpResponseLineAndBody(InputStream in) throws IOException {
        ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            headBuf.write(b);
            if (state == 0) state = b == '\r' ? 1 : 0;
            else if (state == 1) state = b == '\n' ? 2 : 0;
            else if (state == 2) state = b == '\r' ? 3 : 0;
            else if (state == 3) { if (b == '\n') break; state = 0; }
        }
        String head = new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        int cl = 0;
        for (String line : head.split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                cl = Integer.parseInt(line.substring(15).trim());
            }
        }
        byte[] body = new byte[cl];
        int off = 0;
        while (off < cl) {
            int n = in.read(body, off, cl - off);
            if (n < 0) break;
            off += n;
        }
        return head + new String(body, 0, off, StandardCharsets.UTF_8);
    }

    private static String readResponseAllowingReset(InputStream in) throws IOException {
        ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
        int state = 0;
        try {
            while (true) {
                int b = in.read();
                if (b < 0) return new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
                headBuf.write(b);
                if (state == 0) state = b == '\r' ? 1 : 0;
                else if (state == 1) state = b == '\n' ? 2 : 0;
                else if (state == 2) state = b == '\r' ? 3 : 0;
                else if (state == 3) { if (b == '\n') break; state = 0; }
            }
            String head = new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            int cl = 0;
            for (String line : head.split("\r\n")) {
                if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    cl = Integer.parseInt(line.substring(15).trim());
                }
            }
            byte[] body = new byte[cl];
            int off = 0;
            try {
                while (off < cl) {
                    int n = in.read(body, off, cl - off);
                    if (n < 0) break;
                    off += n;
                }
            } catch (java.net.SocketException ignoredAfterHeaders) { }
            return head + new String(body, 0, off, StandardCharsets.UTF_8);
        } catch (java.net.SocketException reset) {
            return new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }

    private static void testLargeHeadersChunkedGzipZstdOverTcp() throws Exception {
        EchoHandlerServer server = new EchoHandlerServer();
        try {
            int port = server.getListeningPort();

            // 1. Single 48 KiB header (far beyond NanoHTTPD 8 KiB BUFSIZE) + 6 KiB anthropic-beta
            String bigMeta = repeat('M', 42000);
            String bigBeta = repeat('b', 6000);
            byte[] payload1 = ("{\"prompt\":\"" + repeat('A', 200_000) + "\"}").getBytes(StandardCharsets.UTF_8);
            String expectedHash1 = sha256Hex(payload1);
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(10_000);
                OutputStream out = s.getOutputStream();
                String req1 = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Anthropic-Beta: " + bigBeta + "\r\n"
                        + "X-Large-Meta: " + bigMeta + "\r\n"
                        + "Content-Length: " + payload1.length + "\r\n\r\n";
                out.write(req1.getBytes(StandardCharsets.US_ASCII));
                out.write(payload1);
                out.flush();
                String resp1 = readHttpResponseLineAndBody(s.getInputStream());
                check(resp1.contains("200 OK") && resp1.contains("beta=6000") && resp1.contains("xlarge=42000")
                        && resp1.contains("sha=" + expectedHash1), "48 KiB header + 200 KiB body ok: " + resp1);

                // 2. Keep-alive request #2 on SAME socket: 2 MiB Transfer-Encoding: chunked (100 chunks + ext + trailers)
                byte[] payload2 = ("{\"context\":\"" + repeat('C', 2 * 1024 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
                String expectedHash2 = sha256Hex(payload2);
                byte[] chunked2 = chunkEncode(payload2, 20480, true);
                String req2 = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "X-Large-Meta: " + repeat('K', 20000) + "\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n";
                out.write(req2.getBytes(StandardCharsets.US_ASCII));
                out.write(chunked2);
                out.flush();
                String resp2 = readHttpResponseLineAndBody(s.getInputStream());
                check(resp2.contains("200 OK") && resp2.contains("xlarge=20000")
                        && resp2.contains("sha=" + expectedHash2), "keep-alive chunked 2 MiB ok: " + resp2);

                // 3. Keep-alive request #3 on SAME socket: chunked + Content-Encoding: gzip (4 MiB plain)
                byte[] payload3 = ("{\"gzip\":\"" + repeat('G', 4 * 1024 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
                String expectedHash3 = sha256Hex(payload3);
                byte[] gz3 = gzip(payload3);
                byte[] chunkedGz3 = chunkEncode(gz3, 1024, false);
                String req3 = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "Content-Encoding: gzip\r\n\r\n";
                out.write(req3.getBytes(StandardCharsets.US_ASCII));
                out.write(chunkedGz3);
                out.flush();
                String resp3 = readHttpResponseLineAndBody(s.getInputStream());
                check(resp3.contains("200 OK") && resp3.contains("len=" + payload3.length)
                        && resp3.contains("sha=" + expectedHash3), "keep-alive chunked+gzip 4 MiB ok: " + resp3);

                // 4. Keep-alive request #4 on SAME socket: Expect: 100-continue + Content-Encoding: zstd (4 MiB plain)
                byte[] payload4 = ("{\"zstd\":\"" + repeat('Z', 4 * 1024 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
                String expectedHash4 = sha256Hex(payload4);
                byte[] zstd4 = CodexZstd.compress(payload4);
                String req4 = "POST /v1/responses HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Expect: 100-continue\r\n"
                        + "Content-Encoding: zstd\r\n"
                        + "Content-Length: " + zstd4.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(req4.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String interim = readHttpResponseLineAndBody(s.getInputStream());
                check(interim.startsWith("HTTP/1.1 100 Continue"), "Expect 100-continue delivered: " + interim);
                out.write(zstd4);
                out.flush();
                String resp4 = readHttpResponseLineAndBody(s.getInputStream());
                check(resp4.contains("200 OK") && resp4.contains("len=" + payload4.length)
                        && resp4.contains("sha=" + expectedHash4), "keep-alive 100-continue + zstd 4 MiB ok: " + resp4);
            }

            // 5. Oversized header > 64 KiB rejected with 431 and server remains healthy
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5000);
                String huge = "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Too-Big: " + repeat('H', 67000) + "\r\n\r\n";
                s.getOutputStream().write(huge.getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                ByteArrayOutputStream raw = new ByteArrayOutputStream();
                byte[] b = new byte[1024];
                try {
                    int n;
                    while ((n = s.getInputStream().read(b)) != -1) raw.write(b, 0, n);
                } catch (IOException ignored) { }
                String wire = raw.toString("ISO-8859-1");
                check(wire.startsWith("HTTP/1.1 431 Request Header Fields Too Large"), "67 KiB header returns 431: " + wire);
            }

            // 6. Server still serves normally after 431
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5000);
                String req = "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}";
                s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                String resp = readHttpResponseLineAndBody(s.getInputStream());
                check(resp.contains("200 OK") && resp.contains("len=2"), "healthy after 431: " + resp);
            }
            check(IngressMemoryBudget.usedBytes() == 0, "TCP ingress budget drained to 0");
        } finally {
            server.stop();
        }
    }

    private static void testCompressionBombAndConcurrencyStress() throws Exception {
        // Gzip bomb: 10 MiB zeros compressed to ~10 KiB against 1 MiB limit -> 413, zero leak
        byte[] tenMbZeros = new byte[10 * 1024 * 1024];
        Arrays.fill(tenMbZeros, (byte) '0');
        byte[] gzBomb = gzip(tenMbZeros);
        Map<String, String> gzHeaders = new LinkedHashMap<>();
        gzHeaders.put("content-length", Integer.toString(gzBomb.length));
        gzHeaders.put("content-encoding", "gzip");
        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(gzBomb), gzHeaders, "POST", 1024 * 1024)) {
            check(r.status == 413 && r.classification == IngressBody.Classification.TOO_LARGE, "gzip bomb rejected 413: " + r.status);
        }
        check(IngressMemoryBudget.usedBytes() == 0, "gzip bomb zero budget leak");

        // Zstd bomb: 10 MiB zeros against 1 MiB limit -> 413, zero leak
        byte[] zstdBomb = CodexZstd.compress(tenMbZeros);
        Map<String, String> zHeaders = new LinkedHashMap<>();
        zHeaders.put("content-length", Integer.toString(zstdBomb.length));
        zHeaders.put("content-encoding", "zstd");
        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(zstdBomb), zHeaders, "POST", 1024 * 1024)) {
            check(r.status == 413 && r.classification == IngressBody.Classification.TOO_LARGE, "zstd bomb rejected 413: " + r.status);
        }
        check(IngressMemoryBudget.usedBytes() == 0, "zstd bomb zero budget leak");

        // High-concurrency stress: 16 threads x 20 requests = 320 mixed plain/chunked/gzip/zstd requests (512 KiB - 1.5 MiB)
        final byte[] bodyA = ("{\"a\":\"" + repeat('a', 512 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
        final byte[] bodyB = ("{\"b\":\"" + repeat('b', 1024 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
        final byte[] bodyBChunked = chunkEncode(bodyB, 32768, true);
        final byte[] bodyBGz = gzip(bodyB);
        final byte[] bodyBZstd = CodexZstd.compress(bodyB);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        AtomicInteger okCount = new AtomicInteger();
        AtomicInteger backpressureCount = new AtomicInteger();
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                final int tid = t;
                futures.add(pool.submit((Callable<Void>) () -> {
                    for (int i = 0; i < 20; i++) {
                        int mode = (tid + i) % 4;
                        Map<String, String> h = new LinkedHashMap<>();
                        byte[] wire;
                        int expectedLen;
                        if (mode == 0) {
                            wire = bodyA;
                            h.put("content-length", Integer.toString(wire.length));
                            expectedLen = bodyA.length;
                        } else if (mode == 1) {
                            wire = bodyBChunked;
                            h.put("transfer-encoding", "chunked");
                            expectedLen = bodyB.length;
                        } else if (mode == 2) {
                            wire = bodyBGz;
                            h.put("content-length", Integer.toString(wire.length));
                            h.put("content-encoding", "gzip");
                            expectedLen = bodyB.length;
                        } else {
                            wire = bodyBZstd;
                            h.put("content-length", Integer.toString(wire.length));
                            h.put("content-encoding", "zstd");
                            expectedLen = bodyB.length;
                        }
                        try (IngressBody.Result r = IngressBody.read(new ByteArrayInputStream(wire), h, "POST", IngressBody.DEFAULT_LIMIT)) {
                            if (r.ok()) {
                                if (r.bytesRead != expectedLen || r.text.length() != expectedLen) {
                                    throw new AssertionError("corrupt body under concurrency mode=" + mode + " got=" + r.bytesRead);
                                }
                                okCount.incrementAndGet();
                            } else if (r.status == 503) {
                                backpressureCount.incrementAndGet();
                            } else {
                                throw new AssertionError("unexpected failure under stress: " + r.status + " " + r.message);
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) f.get();
        } finally {
            pool.shutdownNow();
        }
        check(okCount.get() > 0 && okCount.get() + backpressureCount.get() == 320,
                "320 concurrent ingress ops completed cleanly: ok=" + okCount.get() + " 503=" + backpressureCount.get());
        check(IngressMemoryBudget.usedBytes() == 0, "zero IngressMemoryBudget leak after 320 concurrent ops");
    }

    private static void testBoundedSseReaderStress() throws Exception {
        check(BoundedSseReader.activeBytes() == 0, "SSE active starts at 0");
        // Single 2 MiB line & 5 MiB multi-line event
        String twoMb = repeat('S', 2 * 1024 * 1024);
        try (BoundedSseReader br = new BoundedSseReader(new StringReader("data: " + twoMb + "\n\n"))) {
            BoundedSseReader.Event ev = br.readEvent();
            check(ev != null && ev.data.length() == twoMb.length(), "2 MiB single SSE line passes");
        }
        String part = repeat('E', 1024 * 1024);
        String fiveMbEvent = "data: " + part + "\ndata: " + part + "\ndata: " + part + "\ndata: " + part + "\ndata: " + part + "\n\n";
        try (BoundedSseReader br = new BoundedSseReader(new StringReader(fiveMbEvent))) {
            BoundedSseReader.Event ev = br.readEvent();
            check(ev != null && ev.data.length() == 5 * 1024 * 1024 + 4, "5 MiB multi-line SSE event passes");
        }
        check(BoundedSseReader.activeBytes() == 0, "SSE active returns to 0 after big events");

        // Concurrent SSE stress: 16 threads x 10 streams of 384 KiB frames
        final String frame = "data: {\"chunk\":\"" + repeat('F', 384 * 1024) + "\"}\n\n";
        final String streamPayload = frame + frame + frame;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                futures.add(pool.submit(() -> {
                    int events = 0;
                    for (int i = 0; i < 10; i++) {
                        try (BoundedSseReader br = new BoundedSseReader(new StringReader(streamPayload))) {
                            BoundedSseReader.Event ev;
                            while ((ev = br.readEvent()) != null) {
                                if (ev.data.length() < 384 * 1024) throw new AssertionError("truncated SSE data");
                                events++;
                            }
                        }
                    }
                    return events;
                }));
            }
            int total = 0;
            for (Future<Integer> f : futures) total += f.get();
            check(total == 16 * 10 * 3, "16x10x3 concurrent large SSE events parsed without failure: " + total);
        } finally {
            pool.shutdownNow();
        }
        check(BoundedSseReader.activeBytes() == 0, "SSE active budget 0 after concurrent stress");
    }

    private static void testWorkBuddySignaturesStressAndTrim() throws Exception {
        // 1. Single 500 KiB deep-thinking turn (previously silently dropped at 64 KiB!)
        WorkBuddyChatSignatures store = new WorkBuddyChatSignatures(4L * 1024 * 1024);
        RequestContext req = new RequestContext("wb-stress", null, 60_000L);
        String bigThinking = repeat('思', 500_000);
        WorkBuddyChatSignatures.Tap tap = store.new Tap("scopeA", req);
        JSONObject delta1 = new JSONObject()
                .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_big_1")))
                .put("reasoning_content", bigThinking)
                .put("extra_fields", new JSONObject().put("reasoning_detail",
                        new JSONObject().put("content_signature", "sig_500k_xyz").put("text", "t")));
        tap.event(new JSONObject().put("choices", new JSONArray().put(
                new JSONObject().put("index", 0).put("delta", delta1).put("finish_reason", "tool_calls"))).toString());
        tap.event("[DONE]");
        check(store.size() == 1 && store.totalChars() > 500_000, "500 KiB deep-thinking turn cached (not dropped at 64K)");

        JSONObject nextBody = new JSONObject().put("messages", new JSONArray().put(
                new JSONObject().put("role", "assistant")
                        .put("tool_calls", new JSONArray().put(new JSONObject().put("id", "call_big_1")))));
        store.restore("scopeA", nextBody);
        JSONObject restoredMsg = nextBody.getJSONArray("messages").getJSONObject(0);
        check("sig_500k_xyz".equals(restoredMsg.getJSONObject("extra_fields").getJSONObject("reasoning_detail").getString("content_signature")),
                "500 KiB signature restored accurately");
        check(restoredMsg.getString("reasoning").length() == 500_000, "500 KiB reasoning restored accurately");

        // 2. Concurrent stress: 8 threads x 40 turns of 80 KiB each under 2 MiB budget
        final WorkBuddyChatSignatures bounded = new WorkBuddyChatSignatures(2L * 1024 * 1024);
        final String reasoningChunk = repeat('R', 80_000);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Void>> fs = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                fs.add(pool.submit(() -> {
                    RequestContext rc = new RequestContext("wb-t" + tid, null, 60_000L);
                    for (int i = 0; i < 40; i++) {
                        String cid = "call_" + tid + "_" + i;
                        WorkBuddyChatSignatures.Tap tp = bounded.new Tap("s" + tid, rc);
                        JSONObject d = new JSONObject()
                                .put("tool_calls", new JSONArray().put(new JSONObject().put("id", cid)))
                                .put("reasoning_content", reasoningChunk)
                                .put("extra_fields", new JSONObject().put("reasoning_detail",
                                        new JSONObject().put("content_signature", "sig_" + cid)));
                        tp.event(new JSONObject().put("choices", new JSONArray().put(
                                new JSONObject().put("index", 0).put("delta", d).put("finish_reason", "tool_calls"))).toString());
                        tp.event("[DONE]");
                        JSONObject probe = new JSONObject().put("messages", new JSONArray().put(
                                new JSONObject().put("role", "assistant")
                                        .put("tool_calls", new JSONArray().put(new JSONObject().put("id", cid)))));
                        bounded.restore("s" + tid, probe);
                        if (bounded.totalChars() > 2L * 1024 * 1024) {
                            throw new AssertionError("budget exceeded under concurrency: " + bounded.totalChars());
                        }
                    }
                    return null;
                }));
            }
            for (Future<Void> f : fs) f.get();
        } finally {
            pool.shutdownNow();
        }
        check(bounded.totalChars() <= 2L * 1024 * 1024 && bounded.size() > 0,
                "concurrent WB signature cache stays within 2 MiB char budget: chars=" + bounded.totalChars() + " size=" + bounded.size());

        // 3. onTrimMemory levels (10 -> <=50%, 15 -> <=25%, 80 -> 0)
        bounded.trimMemory(10);
        check(bounded.totalChars() <= 1024 * 1024, "TRIM_MEMORY_RUNNING_LOW evicts to <=50%: " + bounded.totalChars());
        bounded.trimMemory(15);
        check(bounded.totalChars() <= 512 * 1024, "TRIM_MEMORY_RUNNING_CRITICAL evicts to <=25%: " + bounded.totalChars());
        bounded.trimMemory(80);
        check(bounded.totalChars() == 0 && bounded.size() == 0, "TRIM_MEMORY_COMPLETE clears cache completely");
    }

    private static void testP1AndP2ProviderRelaxations() throws Exception {
        // P1-2: AnthropicBridge 2.5 MiB deferred tool call args now succeeds
        AnthropicBridge.StreamState ab = new AnthropicBridge.StreamState("fixture");
        ab.onChunk(new JSONObject("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\\\"content\\\":\\\"\"}}]}}]}"));
        String bigArgs = repeat('x', 2_500_000) + "\"}";
        ab.onChunk(new JSONObject().put("choices", new JSONArray().put(new JSONObject()
                .put("delta", new JSONObject().put("tool_calls", new JSONArray().put(
                        new JSONObject().put("index", 0).put("function", new JSONObject().put("arguments", bigArgs)))))
                .put("finish_reason", "tool_calls"))));
        List<String> endEvents = ab.onEnd();
        check(!ab.isFailed() && endEvents.toString().contains("message_stop"), "AnthropicBridge handles 2.5 MiB deferred tool args");

        // P1-3: DeepSeekToolBridge 512 KiB <tool_call> block succeeds
        JSONObject dsReq = new JSONObject()
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi")))
                .put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "write_file").put("parameters", new JSONObject()))));
        DeepSeekToolBridge.Prepared dsPrep = DeepSeekToolBridge.analyze(dsReq);
        final List<DeepSeekToolBridge.ToolCall> dsCalls = new ArrayList<>();
        DeepSeekToolBridge.StreamParser dsParser = dsPrep.newParser(new DeepSeekToolBridge.Listener() {
            public void onText(String text) { }
            public void onToolCall(DeepSeekToolBridge.ToolCall call) { dsCalls.add(call); }
        });
        String dsBig = "<tool_call>{\"name\":\"write_file\",\"arguments\":{\"body\":\"" + repeat('D', 512 * 1024) + "\"}}</tool_call>";
        dsParser.feed(dsBig);
        dsParser.finish();
        check(dsCalls.size() == 1 && dsCalls.get(0).arguments.length() > 512 * 1024, "DeepSeekToolBridge parses 512 KiB tool_call");

        // P1-4: CatPawToolBridge 1.5 MiB inline JSON tool envelope succeeds
        JSONArray cpTools = new JSONArray().put(new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", "edit").put("parameters", new JSONObject()
                        .put("type", "object").put("properties", new JSONObject().put("patch", new JSONObject().put("type", "string"))))));
        String cpEnvelope = "{\"tool_calls\":[{\"name\":\"edit\",\"arguments\":{\"patch\":\"" + repeat('P', 1_500_000) + "\"}}]}";
        CatPawToolBridge.SplitResult cpSplit = CatPawToolBridge.splitReply(cpEnvelope, cpTools, "auto");
        check(cpSplit != null && cpSplit.calls.length() == 1, "CatPawToolBridge parses 1.5 MiB inline envelope");

        // P1-5: TraeProtocol 2 MiB reasoning + 2 MiB tool call succeeds
        JSONArray traeTools = new JSONArray().put(new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", "write_file").put("parameters", new JSONObject())));
        TraeProtocol.Decoder trae = new TraeProtocol.Decoder(traeTools, "m1");
        List<JSONObject> rOut = trae.accept("delta", new JSONObject().put("reasoning_content", repeat('T', 2_000_000)).toString());
        check(!rOut.isEmpty(), "TraeProtocol accepts 2 MiB reasoning delta");
        String traeToolArgs = "{\"code\":\"" + repeat('Q', 2_000_000) + "\"}";
        trae.accept("delta", new JSONObject().put("tool_calls", new JSONArray().put(
                new JSONObject().put("id", "tc1").put("function", new JSONObject().put("name", "write_file").put("arguments", traeToolArgs)))).toString());
        List<JSONObject> traeDone = trae.accept("done", new JSONObject().put("finish_reason", "tool_calls").toString());
        check(!traeDone.isEmpty(), "TraeProtocol accepts 2 MiB tool call");

        // P1-10: CustomMessagesCacheAccounting scans 1.5 MiB prompt instead of aborting at 512 KiB
        JSONObject largeAnthReq = new JSONObject()
                .put("system", repeat('a', 1_500_000))
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "go")));
        long est = CustomMessagesCacheAccounting.estimateMessagesPromptTokens(largeAnthReq);
        check(est >= 375_000L, "CustomMessagesCacheAccounting estimates 1.5 MiB prompt: " + est);

        // P2-4: BoundedStrictJson accepts depth 56 and 150,000 nodes (previously failed at 48 / 100,000)
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 56; i++) deep.append('[');
        deep.append('1');
        for (int i = 0; i < 56; i++) deep.append(']');
        new BoundedStrictJson(deep.toString()).run();
        StringBuilder wide = new StringBuilder("[");
        for (int i = 0; i < 150_000; i++) {
            if (i > 0) wide.append(',');
            wide.append('1');
        }
        wide.append(']');
        new BoundedStrictJson(wide.toString()).run();
        checks += 2;

        // P2-1 & P0-3: ContextGuard defaults & 100 MiB maxBodyBytes clamp
        ContextGuard.Config defCfg = ContextGuard.Config.fromJson(new JSONObject());
        check(defCfg.requestTimeoutSeconds == 180, "ContextGuard default requestTimeoutSeconds is 180");
        ContextGuard.Config bigCfg = ContextGuard.Config.fromJson(new JSONObject().put("maxBodyBytes", 100 * 1024 * 1024));
        check(bigCfg.maxBodyBytes == 100 * 1024 * 1024, "ContextGuard accepts 100 MiB maxBodyBytes");

        // Second-pass review regressions: WorkBuddyReasoningCoalesceStream & CooldownFeedback.Stream pass 2 MiB SSE frames
        String twoMbEvent = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + repeat('W', 2 * 1024 * 1024) + "\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        try (InputStream wbStream = new WorkBuddyReasoningCoalesceStream(new ByteArrayInputStream(twoMbEvent.getBytes(StandardCharsets.UTF_8)))) {
            ByteArrayOutputStream wbOut = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = wbStream.read(buf)) != -1) wbOut.write(buf, 0, n);
            check(wbOut.size() > 2 * 1024 * 1024, "WorkBuddyReasoningCoalesceStream passes 2 MiB SSE event");
        }
        try (InputStream cfStream = new CooldownFeedback.Stream(new ByteArrayInputStream(twoMbEvent.getBytes(StandardCharsets.UTF_8)), "workbuddy", null, ms -> {})) {
            ByteArrayOutputStream cfOut = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = cfStream.read(buf)) != -1) cfOut.write(buf, 0, n);
            check(cfOut.size() > 2 * 1024 * 1024, "CooldownFeedback.Stream passes 2 MiB SSE frame");
        }
    }

    private static void testMultiClientTcpBurstAnd12MbContextStress() throws Exception {
        EchoHandlerServer server = new EchoHandlerServer();
        try {
            int port = server.getListeningPort();

            // 1. Single 12 MiB large-context JSON body (previously blocked at 8 MiB DEFAULT_LIMIT and 10.6 MiB 6x heap cap!)
            byte[] twelveMb = ("{\"messages\":[{\"role\":\"user\",\"content\":\"" + repeat('L', 12 * 1024 * 1024) + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            String twelveHash = sha256Hex(twelveMb);
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(30_000);
                String hdr = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "X-Large-Meta: " + repeat('X', 30_000) + "\r\n"
                        + "Content-Length: " + twelveMb.length + "\r\nConnection: close\r\n\r\n";
                s.getOutputStream().write(hdr.getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().write(twelveMb);
                s.getOutputStream().flush();
                String resp = readHttpResponseLineAndBody(s.getInputStream());
                check(resp.contains("200 OK") && resp.contains("len=" + twelveMb.length)
                        && resp.contains("xlarge=30000") && resp.contains("sha=" + twelveHash),
                        "12 MiB body + 30 KiB header TCP ok: " + resp);
            }

            // 2. Concurrent multi-client TCP burst: 2 attack clients + 5 short-lived clients + 5 keep-alive clients
            // mixing 24 KiB headers, chunked 512 KiB, gzip 1 MiB, zstd 1 MiB, and malformed 70 KiB 431 attacks!
            final byte[] halfMb = ("{\"m\":\"" + repeat('H', 512 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
            final String halfHash = sha256Hex(halfMb);
            final byte[] halfChunked = chunkEncode(halfMb, 16384, false);
            final byte[] oneMb = ("{\"m\":\"" + repeat('M', 1024 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
            final String oneHash = sha256Hex(oneMb);
            final byte[] oneGz = gzip(oneMb);
            final byte[] oneZstd = CodexZstd.compress(oneMb);
            final String bigHdr24k = repeat('Q', 24_000);

            ExecutorService pool = Executors.newFixedThreadPool(12);
            AtomicInteger tcpOk = new AtomicInteger();
            AtomicInteger tcp503 = new AtomicInteger();
            AtomicInteger tcp431 = new AtomicInteger();
            AtomicInteger keepAliveReused = new AtomicInteger();
            try {
                List<Future<Void>> fs = new ArrayList<>();
                for (int c = 0; c < 12; c++) {
                    final int cid = c;
                    fs.add(pool.submit(() -> {
                        if (cid >= 10) {
                            // 2 adversarial clients firing 70 KiB headers -> must get 431 without disturbing other 10 clients
                            for (int r = 0; r < 5; r++) {
                                try (Socket s = new Socket("127.0.0.1", port)) {
                                    s.setSoTimeout(5000);
                                    String bad = "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Attack: " + repeat('A', 70_000) + "\r\n\r\n";
                                    s.getOutputStream().write(bad.getBytes(StandardCharsets.US_ASCII));
                                    s.getOutputStream().flush();
                                    ByteArrayOutputStream raw = new ByteArrayOutputStream();
                                    byte[] buf = new byte[512];
                                    try {
                                        int n;
                                        while ((n = s.getInputStream().read(buf)) != -1) raw.write(buf, 0, n);
                                    } catch (java.net.SocketException ignoredResetAfter431) { }
                                    String wire = raw.toString("ISO-8859-1");
                                    if (!wire.startsWith("HTTP/1.1 431 Request Header Fields Too Large")
                                            || !wire.contains("Content-Length: 0")) {
                                        throw new AssertionError("expected full 431 response under burst, got: " + wire);
                                    }
                                    tcp431.incrementAndGet();
                                }
                            }
                            return null;
                        }
                        if (cid < 5) {
                            // 5 short-lived clients sending Connection: close per exchange
                            for (int r = 0; r < 5; r++) {
                                int kind = (cid + r) % 3;
                                try (Socket s = new Socket("127.0.0.1", port)) {
                                    s.setSoTimeout(20_000);
                                    OutputStream out = s.getOutputStream();
                                    String expectHash;
                                    java.net.SocketException writeEx = null;
                                    try {
                                        if (kind == 0) {
                                            String req = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                    + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                    + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                                            out.write(req.getBytes(StandardCharsets.US_ASCII));
                                            out.write(halfChunked);
                                            expectHash = halfHash;
                                        } else if (kind == 1) {
                                            String req = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                    + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                    + "Content-Encoding: gzip\r\n"
                                                    + "Content-Length: " + oneGz.length + "\r\nConnection: close\r\n\r\n";
                                            out.write(req.getBytes(StandardCharsets.US_ASCII));
                                            out.write(oneGz);
                                            expectHash = oneHash;
                                        } else {
                                            String req = "POST /v1/responses HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                    + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                    + "Content-Encoding: zstd\r\n"
                                                    + "Content-Length: " + oneZstd.length + "\r\nConnection: close\r\n\r\n";
                                            out.write(req.getBytes(StandardCharsets.US_ASCII));
                                            out.write(oneZstd);
                                            expectHash = oneHash;
                                        }
                                        out.flush();
                                    } catch (java.net.SocketException se) {
                                        writeEx = se;
                                        expectHash = "";
                                    }
                                    String resp = writeEx != null
                                            ? readResponseAllowingReset(s.getInputStream())
                                            : readHttpResponseLineAndBody(s.getInputStream());
                                    if (writeEx != null) {
                                        if (resp.contains("503 Error")) {
                                            tcp503.incrementAndGet();
                                        } else {
                                            throw new AssertionError("write SocketException without 503 Error, resp=" + resp, writeEx);
                                        }
                                    } else if (resp.contains("200 OK") && resp.contains("xlarge=24000") && resp.contains("sha=" + expectHash)) {
                                        tcpOk.incrementAndGet();
                                    } else if (resp.contains("503 Error")) {
                                        tcp503.incrementAndGet();
                                    } else {
                                        throw new AssertionError("unexpected short TCP burst resp: " + resp);
                                    }
                                }
                            }
                            return null;
                        }
                        // 5 genuine keep-alive clients reusing a single TCP socket across 5 exchanges
                        Socket ka = null;
                        boolean reused = false;
                        try {
                            for (int r = 0; r < 5; r++) {
                                if (ka == null) {
                                    ka = new Socket("127.0.0.1", port);
                                    ka.setSoTimeout(20_000);
                                    reused = false;
                                } else {
                                    reused = true;
                                }
                                int kind = (cid + r) % 3;
                                String connHdr = (r == 4) ? "Connection: close\r\n" : "";
                                OutputStream out = ka.getOutputStream();
                                String expectHash;
                                java.net.SocketException writeEx = null;
                                try {
                                    if (kind == 0) {
                                        String req = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                + connHdr
                                                + "Transfer-Encoding: chunked\r\n\r\n";
                                        out.write(req.getBytes(StandardCharsets.US_ASCII));
                                        out.write(halfChunked);
                                        expectHash = halfHash;
                                    } else if (kind == 1) {
                                        String req = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                + connHdr
                                                + "Content-Encoding: gzip\r\n"
                                                + "Content-Length: " + oneGz.length + "\r\n\r\n";
                                        out.write(req.getBytes(StandardCharsets.US_ASCII));
                                        out.write(oneGz);
                                        expectHash = oneHash;
                                    } else {
                                        String req = "POST /v1/responses HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                + "X-Large-Meta: " + bigHdr24k + "\r\n"
                                                + connHdr
                                                + "Content-Encoding: zstd\r\n"
                                                + "Content-Length: " + oneZstd.length + "\r\n\r\n";
                                        out.write(req.getBytes(StandardCharsets.US_ASCII));
                                        out.write(oneZstd);
                                        expectHash = oneHash;
                                    }
                                    out.flush();
                                } catch (java.net.SocketException se) {
                                    writeEx = se;
                                    expectHash = "";
                                }
                                String resp = writeEx != null
                                        ? readResponseAllowingReset(ka.getInputStream())
                                        : readHttpResponseLineAndBody(ka.getInputStream());
                                if (writeEx != null) {
                                    if (resp.contains("503 Error")) {
                                        tcp503.incrementAndGet();
                                        try { ka.close(); } catch (IOException ignored) { }
                                        ka = null;
                                    } else {
                                        throw new AssertionError("write SocketException without 503 Error, resp=" + resp, writeEx);
                                    }
                                } else if (resp.contains("200 OK") && resp.contains("xlarge=24000") && resp.contains("sha=" + expectHash)) {
                                    tcpOk.incrementAndGet();
                                    if (reused) keepAliveReused.incrementAndGet();
                                } else if (resp.contains("503 Error")) {
                                    tcp503.incrementAndGet();
                                    try { ka.close(); } catch (IOException ignored) { }
                                    ka = null;
                                } else {
                                    throw new AssertionError("unexpected keep-alive TCP burst resp: " + resp);
                                }
                            }
                        } finally {
                            if (ka != null) try { ka.close(); } catch (IOException ignored) { }
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : fs) f.get();
            } finally {
                pool.shutdownNow();
            }
            check(tcp431.get() == 10, "all 10 oversized header attacks returned 431: " + tcp431.get());
            check(tcpOk.get() > 0 && tcpOk.get() + tcp503.get() == 50,
                    "50 concurrent TCP large-header/body requests handled cleanly: ok=" + tcpOk.get() + " 503=" + tcp503.get());
            check(keepAliveReused.get() > 0, "genuine keep-alive clients reused connections: " + keepAliveReused.get());
            check(IngressMemoryBudget.usedBytes() == 0, "TCP burst zero IngressMemoryBudget leak");
        } finally {
            server.stop();
        }
    }

    public static void main(String[] args) throws Exception {
        testLargeHeadersChunkedGzipZstdOverTcp();
        testMultiClientTcpBurstAnd12MbContextStress();
        testCompressionBombAndConcurrencyStress();
        testBoundedSseReaderStress();
        testWorkBuddySignaturesStressAndTrim();
        testP1AndP2ProviderRelaxations();
        System.out.println("LimitRelaxationAndStressOfflineTest PASS checks=" + checks);
    }
}
