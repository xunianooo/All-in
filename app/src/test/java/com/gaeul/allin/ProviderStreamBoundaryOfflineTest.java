package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Uses only synthetic provider results and local temporary storage. */
public final class ProviderStreamBoundaryOfflineTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static JSONObject message(String role, Object content) {
        return new JSONObject().put("role", role).put("content", content);
    }

    private static JSONObject request(JSONObject... messages) {
        JSONArray array = new JSONArray();
        for (JSONObject message : messages) array.put(message);
        return new JSONObject().put("messages", array);
    }

    private static JSONObject choice(int index, JSONObject delta) {
        return new JSONObject().put("index", index).put("delta", delta);
    }

    private static JSONObject tool(String id) { return new JSONObject().put("id", id); }

    private static void copilot() throws Exception {
        File dir = Files.createTempDirectory("allin-opaque-boundary-").toFile();
        File disk = new File(dir, "opaque.json");
        try {
            CopilotOpaqueStore store = new CopilotOpaqueStore(disk);
            String model = "gemini-4-hydrogen";
            JSONArray first = new JSONArray().put(choice(0, new JSONObject().put("reasoning_opaque", "test-seal")));
            JSONArray second = new JSONArray().put(choice(0, new JSONObject().put("tool_calls", new JSONArray().put(tool("one")))));
            String wire = "data: " + new JSONObject().put("choices", first) + "\r\n\r\n"
                    + "data: " + new JSONObject().put("choices", second) + "\r\n\r\n";
            try (InputStream tapped = store.tapSseStream(NativeAnthropicStreamOfflineTest.input(wire), "tenant-a", model)) {
                check(wire.equals(NativeAnthropicStreamOfflineTest.read(tapped)), "tap preserves SSE bytes");
            }
            store = new CopilotOpaqueStore(disk);
            check("test-seal".equals(store.get("tenant-a", "gemini-4-other", "one")), "model family and disk round trip");
            check(store.get("tenant-b", model, "one") == null, "cache scopes isolated across reload");
            check(store.get("tenant-a", "different-model", "one") == null, "unrelated model isolated");
            store.put("tenant-a", model, "two", "other-test-seal");
            JSONObject mixed = request(message("assistant", "").put("tool_calls", new JSONArray().put(tool("one")).put(tool("two"))));
            check(store.withOpaque("tenant-a", model, mixed) == mixed, "conflicting calls do not receive a shared seal");

            char[] escaped = new char[800_000];
            Arrays.fill(escaped, '\u0001');
            String large = new String(escaped);
            for (int i = 0; i < 3; i++) store.putInMemory("tenant-a", model, "large-" + i, large);
            store.flush();
            check(disk.length() <= CopilotOpaqueStore.MAX_LOAD_BYTES, "serialized UTF-8 fits the read budget");
            check(large.equals(new CopilotOpaqueStore(disk).get("tenant-a", model, "large-2")), "newest escaped seal reloads");
        } finally {
            Files.deleteIfExists(disk.toPath());
            Files.deleteIfExists(dir.toPath());
        }
    }

    private static void streams() throws Exception {
        StreamLoopGuard guard = new StreamLoopGuard();
        JSONArray choices = new JSONArray()
                .put(choice(0, new JSONObject().put("content", "First answer.\n")))
                .put(choice(1, new JSONObject().put("content", "Second answer.\n")));
        JSONObject event = new JSONObject().put("choices", choices);
        for (int i = 0; i < 150; i++) check(guard.feedSseJson(event) == null, "independent choices keep separate windows");
        StringBuilder rows = new StringBuilder();
        char[] prefix = new char[300];
        Arrays.fill(prefix, 'x');
        for (int i = 0; i < 300; i++) rows.append(prefix).append(" item ").append(i).append('\n');
        check(new StreamLoopGuard().feed(null, rows.toString()) == null, "different suffixes distinguish long rows");

        StringBuilder loop = new StringBuilder();
        for (int i = 0; i < 260; i++) loop.append("Checking the same step.\n");
        String wire = NativeAnthropicStreamOfflineTest.START + NativeAnthropicStreamOfflineTest.block(0,
                new JSONObject().put("type", "text").put("text", loop.toString()).toString());
        AtomicInteger closes = new AtomicInteger();
        try (NativeAnthropicStream stream = new NativeAnthropicStream(NativeAnthropicStreamOfflineTest.input(wire), null, null, closes::incrementAndGet)) {
            String delivered = NativeAnthropicStreamOfflineTest.read(stream);
            check(delivered.contains("repetition loop") && !delivered.contains("Checking the same step"), "opaque diagnostic for initial text loop");
        }
        check(closes.get() == 1, "native loop releases once");
    }

    private static void policies() throws Exception {
        String contextError = "maximum context length is 100000 tokens. You requested 110000 tokens (85000 in the messages)";
        JSONObject chat = request(message("user", "hi")).put("max_tokens", 12000).put("max_completion_tokens", 32000);
        check(ContextLimitRetry.capChatPayload(chat, contextError, null) == null, "retry never increases a supplied cap");
        check(ContextLimitRetry.replyLeft(new JSONObject().put("detail", contextError).toString()) == 0, "unrelated JSON slot is not a rejection");
        String prefill = "Model does not support assistant message prefill";
        check(PrefillCompat.appendContinueIfMessagesRefused(request(message("assistant", "hello")), 400, prefill, false) != null,
                "explicit text-prefill rejection remains eligible");
        check(PrefillCompat.appendContinueIfMessagesRefused(request(message("assistant", "hello").put("function_call", new JSONObject())),
                400, prefill, false) == null, "legacy function call remains untouched");
        JSONObject shape = request(message("system", "Please be concise."), message("user", "hi"));
        check(AnthropicShapesPolicy.collapseSystemOnRefusal(shape, 400, "Invalid input at messages.0.role") != null,
                "indexed system role refusal remains eligible");
        check(AnthropicShapesPolicy.collapseSystemOnRefusal(shape, 400, new JSONObject().put("detail", "Invalid input at messages.0.role").toString()) == null,
                "unrelated JSON slot does not trigger system folding");
        check(FailureLayers.fromResponse(404, "{\"error\":{\"code\":40401,\"message\":\"insufficient quota\"}}") == FailureLayers.Kind.QUOTA,
                "generic vendor code leaves detailed HTTP classification available");
        check(CommercialKeyPool.classify(401, "invalid_request_error", "", false).retryKey,
                "generic wrapper does not hide HTTP authentication rejection");
        try (RequestContext context = new RequestContext("fixture", null, 5000)) {
            check(!context.claimAntigravityBare429Cooldown(""), "missing account identity does not claim cooldown");
            check(context.claimAntigravityBare429Cooldown("account-a"), "first account may cool");
            check(!context.claimAntigravityBare429Cooldown("account-b"), "second account may not cool");
            context.headersWritten();
            check(context.mayContinueAfterRejection() && !context.mayReplay(), "headers and replay have distinct gates");
            context.businessWritten();
            check(!context.mayContinueAfterRejection(), "business output closes rejection retry gate");
        }
        check(AntigravityAuth.isBare429(429, null, "{\"error\":{\"details\":[{}]}}"), "empty error metadata stays bare");
        check(!AntigravityAuth.isBare429(429, null, "{\"error\":{\"details\":[{\"reason\":\"RATE_LIMIT_EXCEEDED\"}]}}"), "reason is actionable rate evidence");
        byte[] incompleteChunk = "5\r\nab".getBytes(StandardCharsets.UTF_8);
        try (InputStream body = new AntigravityAuth.Chunked(new ByteArrayInputStream(incompleteChunk))) {
            try {
                NativeAnthropicStreamOfflineTest.read(body);
                throw new AssertionError("expected truncated chunk to fail");
            } catch (EOFException expected) { }
        }
    }

    private static AntigravityAuth.Dispatch antigravityReply(String response) {
        String[] bases = {AntigravityAuth.REQ_BASE, AntigravityAuth.LOAD_BASE};
        return AntigravityAuth.dispatch(bases, AntigravityAuth.STREAM_PATH, "test-token", new byte[0], 100, 100,
                (url, host, port, connect, read) -> new AntigravityAuth.Link() {
                    @Override public InputStream in() { return NativeAnthropicStreamOfflineTest.input(response); }
                    @Override public java.io.OutputStream out() { return new java.io.ByteArrayOutputStream(); }
                    @Override public void close() { }
                }, AntigravityAuth.Cancellation.NONE);
    }

    private static void antigravity() throws Exception {
        String event = "data: {}\n\n";
        try (AntigravityEvents events = new AntigravityEvents(NativeAnthropicStreamOfflineTest.input(event + event), event.length())) {
            check(events.next() != null, "first aggregated SSE event fits");
            try {
                events.next();
                throw new AssertionError("aggregate budget must apply across events");
            } catch (java.io.IOException expected) {
                check(expected.getMessage().contains("aggregate"), "aggregate limit has a classified failure");
            }
        }
        AntigravityAuth.Dispatch valid = antigravityReply("HTTP/1.1 103 Early Hints\r\nLink: </hint>\r\n\r\n"
                + "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nhello");
        check(valid.ok() && valid.resp.status == 200 && !valid.resp.headers.containsKey("link"), "interim response is skipped");
        check("hello".equals(valid.resp.text()) && valid.sendCount == 1, "valid final HTTP body is delivered");
        AntigravityAuth.Dispatch incomplete = antigravityReply("HTTP/1.1 401 Unauthorized\r\nContent-Type: text/plain\r\n");
        check(!incomplete.ok() && incomplete.handedOff() && incomplete.sendCount == 1 && incomplete.openCount == 1,
                "truncated headers keep the post-send outcome ambiguous");
        AntigravityAuth.Dispatch truncated = antigravityReply("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 20\r\n\r\n{}");
        check(truncated.ok() && truncated.resp.status == 429, "valid headers preserve the HTTP status");
        try {
            truncated.resp.readText();
            throw new AssertionError("truncated rejection body must fail");
        } catch (EOFException expected) { }
    }

    public static void main(String[] args) throws Exception {
        copilot();
        streams();
        policies();
        antigravity();
        System.out.println("ProviderStreamBoundaryOfflineTest PASS");
    }
}
