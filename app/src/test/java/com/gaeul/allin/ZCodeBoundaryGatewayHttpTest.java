package com.gaeul.allin;

import fi.iki.elonen.NanoHTTPD;
import com.gaeul.allin.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Loopback Gateway regression: real gift transport and plan HTTP, synthetic credentials only. */
public final class ZCodeBoundaryGatewayHttpTest {
    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    static final class Reply { int status; String body; }
    static Reply post(int port, String path, boolean stream) throws Exception {
        JSONObject b = new JSONObject().put("model", ZCodeGiftUsageHttpTest.MODEL).put("stream", stream);
        if (path.endsWith("/responses")) b.put("input", "hello").put("max_output_tokens", 64);
        else b.put("max_tokens", 64).put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello")));
        HttpURLConnection c = (HttpURLConnection)new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setConnectTimeout(5000); c.setReadTimeout(15000); c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer fixture-gateway"); c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("anthropic-version", "2023-06-01"); c.setRequestProperty("Accept-Encoding", "identity");
        try (OutputStream out = c.getOutputStream()) { out.write(b.toString().getBytes(StandardCharsets.UTF_8)); }
        try { Reply r = new Reply(); r.status = c.getResponseCode(); InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = in == null ? "" : ZCodeGiftUsageHttpTest.read(in); if (in != null) in.close(); return r;
        } finally { c.disconnect(); }
    }
    static void run(boolean gift, String path, boolean stream, boolean truncated) throws Exception {
        String payload = gift ? (stream ? ZCodeGiftUsageHttpTest.stream("full", !truncated) : ZCodeGiftUsageHttpTest.json("full"))
                : (stream ? VendorPolicyGatewayHttpTest.SSE : VendorPolicyGatewayHttpTest.CHAT);
        if (!gift && stream && truncated) payload = payload.substring(0, payload.indexOf("data: {", 6));
        if (!stream && truncated) payload = payload.substring(0, payload.length()-8);
        final String response = payload;
        try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((request, n) -> {
            VendorPolicyGatewayHttpTest.Reply r = new VendorPolicyGatewayHttpTest.Reply(200, stream ? "text/event-stream" : "application/json", response);
            return truncated ? r.truncated(50) : r;
        })) {
            ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests();
            ZCodeGift.setFixtureBase("http://127.0.0.1:" + u.server.getLocalPort());
            JSONObject cfg = ZCodeGiftUsageHttpTest.config(u.server.getLocalPort());
            if (!gift) cfg.getJSONArray("providers").getJSONObject(0).remove("accounts");
            ZCodeGiftBusyGatewayHttpTest.Transport transport = new ZCodeGiftBusyGatewayHttpTest.Transport();
            ZCodeGiftUsageHttpTest.Gateway g = new ZCodeGiftUsageHttpTest.Gateway(cfg, transport);
            g.gateway.setVendorConnectionsForTests(url -> NetworkPolicy.openHttp("http://127.0.0.1:" + u.server.getLocalPort() + new URL(url).getFile()));
            g.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
            try {
                Reply r = post(g.getListeningPort(), path, stream); ZCodeGiftUsageHttpTest.idle(g);
                String label = (gift ? "gift" : "plan") + " " + path + " stream=" + stream + " truncated=" + truncated;
                check(u.requests.size() == 1, label + " replay count=" + u.requests.size());
                if (!truncated) check(r.status == 200 && r.body.contains(gift || stream ? "hello" : "ok"), label + " status=" + r.status + " body=" + r.body);
                else if (!stream) check(r.status == 502, label + " expected 502 got " + r.status + " " + r.body);
                else {
                    check(r.status == 200, label + " expected committed SSE 200 got " + r.status);
                    check(r.body.contains("error"), label + " missing SSE error: " + r.body);
                    check(!r.body.contains("[DONE]") && !r.body.contains("event: message_stop") && !r.body.contains("response.completed"), label + " false completion: " + r.body);
                }
            } finally { g.stop(); ZCodeGift.setFixtureBase(null); ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests(); }
        }
    }
    static void checkSubscriptionGate() throws Exception {
        for (int scenario : new int[]{200, 503, 204}) {
            java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger paid = new java.util.concurrent.atomic.AtomicInteger();
            try (VendorPolicyGatewayHttpTest.Upstream u = new VendorPolicyGatewayHttpTest.Upstream((request, n) -> {
                if (request.path.endsWith("/api/biz/subscription/list")) {
                    reads.incrementAndGet();
                    int status = scenario == 503 ? 503 : 200;
                    String reply = scenario == 200 ? "{\"data\":[{\"status\":\"VALID\"}]}" : "{\"data\":[]}";
                    return new VendorPolicyGatewayHttpTest.Reply(status, "application/json", reply);
                }
                paid.incrementAndGet();
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", VendorPolicyGatewayHttpTest.CHAT);
            })) {
                JSONObject config = ZCodeGiftUsageHttpTest.config(u.server.getLocalPort());
                config.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                        .put("id", "zcode-test-session").put("token", "fixture-key").put("plan", "fixture-plan");
                ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                gift.allowed = false;
                ZCodeGiftUsageHttpTest.Gateway gateway = new ZCodeGiftUsageHttpTest.Gateway(config, gift);
                gateway.gateway.setVendorConnectionsForTests(url -> NetworkPolicy.openHttp("http://127.0.0.1:" + u.server.getLocalPort() + new URL(url).getFile()));
                gateway.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
                try {
                    for (int i = 0; i < 2; i++) {
                        Reply reply = post(gateway.getListeningPort(), "/v1/responses", false);
                        int expected = scenario == 204 ? 402 : 200;
                        check(reply.status == expected, "subscription state " + scenario + " actual status " + reply.status + " reads=" + reads + " paid=" + paid + " gift=" + gift.opens + " body=" + reply.body);
                    }
                    check(reads.get() == 1 && paid.get() == (scenario == 204 ? 0 : 2), "subscription state " + scenario + " exact plan reads and paid requests " + reads + "/" + paid);
                } finally { gateway.stop(); }
            }
        }
        System.out.println("ZCode plan gate PASS: confirmed, absent and unavailable subscriptions");
    }

    static JSONObject project(String id, String name, Object type) {
        return new JSONObject().put("projectId", id).put("projectName", name).put("projectType", type);
    }

    static JSONObject org(String id, String name, JSONObject... projects) {
        JSONArray list = new JSONArray();
        for (JSONObject project : projects) list.put(project);
        return new JSONObject().put("organizationId", id).put("organizationName", name).put("projects", list);
    }

    static void personalProjectAndList() throws Exception {
        JSONObject ordinary = org("ordinary", "other", project("first", "alternate", 1), project("second", "other", 1));
        JSONObject personal = org("personal", "默认机构", project("team", "默认项目", 2),
                project("alt", "alternate", 1), project("own", "默认项目一", 1), project("other-own", "默认项目二", 1));
        JSONObject teamOnly = org("team-only", "默认机构", project("seat", "默认项目", "2"));
        JSONObject input = new JSONObject().put("organizations", new JSONArray().put(ordinary).put(teamOnly).put(personal));
        check(Arrays.equals(ZCodeAuth.personalProject(input), new String[]{"personal", "own"}), "first personal default wins");
        input.put("organizations", new JSONArray().put(teamOnly).put(ordinary));
        check(Arrays.equals(ZCodeAuth.personalProject(input), new String[]{"ordinary", "first"}), "first eligible personal fallback");
        input.put("organizations", new JSONArray().put(teamOnly));
        check(ZCodeAuth.personalProject(input) == null, "team-only is not eligible for personal sign-in");
        check(ZCodeAuth.parsePersonalList("[]").length() == 0, "bare list");
        check(ZCodeAuth.parsePersonalList("{\"code\":0,\"data\":[]}").length() == 0, "success envelope");
        for (String bad : new String[]{"{\"code\":403,\"msg\":\"permission denied\",\"data\":[]}", "{}", "[] []"}) {
            try {
                ZCodeAuth.parsePersonalList(bad);
                throw new AssertionError("failed or incomplete key listing accepted");
            } catch (IOException expected) { }
        }
        System.out.println("ZCode personal project/list PASS (8 checks)");
    }

    static void checkNoPlanUntilConfirmedActive() throws Exception {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1);
        String[] responses = {"{\"data\":[]}", "{\"code\":503,\"data\":[]}", "{\"data\":[{\"status\":\"VALID\"}]}", "{\"data\":null}"};
        try (VendorPolicyGatewayHttpTest.Upstream upstream = new VendorPolicyGatewayHttpTest.Upstream((request, index) -> {
            check(request.path.equals("/api/biz/subscription/list"), "personal entitlement endpoint");
            check("fixture-plan-key".equals(request.headers.get("Authorization")), "personal entitlement uses selected key");
            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", responses[index - 1]);
        })) {
            ZCodePlanGate gate = new ZCodePlanGate(now::get);
            GatewayServer.VendorConnectionFactory loopback = url -> NetworkPolicy.openHttp(
                    "http://127.0.0.1:" + upstream.server.getLocalPort() + new URL(url).getPath());
            ZCodePlanGate.State[] expected = {ZCodePlanGate.State.NO_PLAN, ZCodePlanGate.State.NO_PLAN,
                    ZCodePlanGate.State.ACTIVE, ZCodePlanGate.State.UNKNOWN};
            for (ZCodePlanGate.State state : expected) {
                check(gate.state("fixture-account", "bigmodel", "fixture-plan-key", loopback) == state,
                        "unexpected personal entitlement state, expected " + state);
                now.addAndGet(61_000_000_000L);
            }
            check(upstream.requests.size() == expected.length, "one real loopback metadata read per expired entry");
        }
        System.out.println("ZCode personal plan transitions PASS (4 reads)");
    }

    static void personalToolRoundTrip(boolean longCase) throws Exception {
        int toolCount = longCase ? 35 : 1;
        String argument = longCase ? String.join("", Collections.nCopies(256, "行|quote=\"|slash=\\\n")) : "short";
        String toolResult = "result|" + argument + "|end";
        JSONObject params = new JSONObject().put("value", argument);
        JSONObject toolCall = new JSONObject().put("index", 0).put("id", "fixture-personal-call").put("type", "function")
                .put("function", new JSONObject().put("name", "fixture_tool_0").put("arguments", params.toString()));
        JSONObject first = new JSONObject(VendorPolicyGatewayHttpTest.CHAT);
        JSONObject choice = first.getJSONArray("choices").getJSONObject(0);
        choice.put("finish_reason", "tool_calls");
        choice.getJSONObject("message").put("content", JSONObject.NULL).put("tool_calls", new JSONArray().put(toolCall));
        java.util.concurrent.atomic.AtomicInteger sends = new java.util.concurrent.atomic.AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream upstream = new VendorPolicyGatewayHttpTest.Upstream((request, index) -> {
            if (request.path.endsWith("/api/biz/subscription/list")) {
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", "{\"data\":[{\"status\":\"VALID\"}]}");
            }
            int round = sends.incrementAndGet();
            check(request.path.endsWith("/chat/completions"), "personal plan Chat endpoint");
            check("Bearer fixture-key".equals(request.headers.get("Authorization")), "personal plan uses selected key");
            check(request.body.getJSONArray("tools").length() == toolCount, "all tool definitions delivered");
            if (round == 2) {
                JSONArray history = request.body.getJSONArray("messages");
                JSONObject assistant = history.getJSONObject(history.length() - 2);
                JSONObject result = history.getJSONObject(history.length() - 1);
                JSONObject passedCall = assistant.getJSONArray("tool_calls").getJSONObject(0);
                check("fixture-personal-call".equals(passedCall.getString("id")), "tool call id round-trips");
                check("fixture_tool_0".equals(passedCall.getJSONObject("function").getString("name")), "tool name round-trips");
                check(argument.equals(new JSONObject(passedCall.getJSONObject("function").getString("arguments")).getString("value")), "tool argument round-trips");
                check("fixture-personal-call".equals(result.getString("tool_call_id")), "tool result id round-trips");
                check(toolResult.equals(result.getString("content")), "tool result round-trips");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", round == 1 ? first.toString() : VendorPolicyGatewayHttpTest.CHAT);
        })) {
            JSONObject cfg = ZCodeGiftUsageHttpTest.config(upstream.server.getLocalPort());
            cfg.getJSONObject("server").put("authKey", "fixture-auth");
            cfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                    .put("id", "fixture-personal").put("token", "fixture-key").put("site", "bigmodel").put("plan", "fixture-plan");
            try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(cfg, upstream, false)) {
                ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                gift.allowed = false;
                gateway.gateway.setGiftTransportForTest(gift);
                JSONArray tools = new JSONArray();
                for (int i = 0; i < toolCount; i++) {
                    JSONObject schema = new JSONObject().put("type", "object").put("properties",
                            new JSONObject().put("value", new JSONObject().put("type", "string")));
                    tools.put(new JSONObject().put("type", "function").put("function",
                            new JSONObject().put("name", "fixture_tool_" + i).put("parameters", schema)));
                }
                JSONObject request = VendorPolicyGatewayHttpTest.body(ZCodeGiftUsageHttpTest.MODEL, false).put("tools", tools);
                String path = "/v1/chat/completions";
                VendorPolicyGatewayHttpTest.Result reply = VendorPolicyGatewayHttpTest.post(gateway, path, request);
                check(reply.status == 200, "first tool turn succeeds: " + reply.status);
                JSONObject responseChoice = new JSONObject(reply.body).getJSONArray("choices").getJSONObject(0);
                check("tool_calls".equals(responseChoice.getString("finish_reason")), "first turn terminal reason");
                JSONObject assistant = responseChoice.getJSONObject("message");
                JSONObject received = assistant.getJSONArray("tool_calls").getJSONObject(0);
                check(argument.equals(new JSONObject(received.getJSONObject("function").getString("arguments")).getString("value")), "client receives complete tool argument");
                request.getJSONArray("messages").put(assistant).put(new JSONObject().put("role", "tool")
                        .put("tool_call_id", received.getString("id")).put("content", toolResult));
                VendorPolicyGatewayHttpTest.Result finalReply = VendorPolicyGatewayHttpTest.post(gateway, path, request);
                check(finalReply.status == 200, "second tool turn succeeds: " + finalReply.status);
                JSONObject finalChoice = new JSONObject(finalReply.body).getJSONArray("choices").getJSONObject(0);
                check("stop".equals(finalChoice.getString("finish_reason")) && "ok".equals(finalChoice.getJSONObject("message").getString("content")), "final answer and terminal reason");
                check(sends.get() == 2 && upstream.requests.size() == 3 && gift.opens.get() == 0,
                        "one plan read, two paid loopback requests and zero Gift sends");
            }
        }
        System.out.println("ZCode personal tool round trip PASS (" + toolCount + " tools, "
                + argument.getBytes(StandardCharsets.UTF_8).length + " argument bytes)");
    }

    static JSONObject responsesBody(boolean stream) {
        return new JSONObject().put("model", ZCodeGiftUsageHttpTest.MODEL).put("stream", stream)
                .put("input", "hello").put("max_output_tokens", 4096)
                .put("reasoning", new JSONObject().put("effort", "low"));
    }

    static JSONObject completed(String wire, boolean stream) {
        if (!stream) return new JSONObject(wire);
        for (String line : wire.split("\n")) {
            if (!line.startsWith("data: ")) continue;
            JSONObject event = new JSONObject(line.substring(6));
            if ("response.completed".equals(event.optString("type"))) return event.getJSONObject("response");
        }
        throw new AssertionError("missing response.completed");
    }

    static void giftResponsesToolRoundTrip(boolean stream, int count) throws Exception {
        String model = ZCodeGiftUsageHttpTest.MODEL;
        String arg = count == 1 ? "short" : String.join("", Collections.nCopies(256, "行|quote=\"|slash=\\n"));
        String result = "result|" + arg + "|end";
        JSONObject input = new JSONObject().put("value", arg);
        JSONObject block = new JSONObject().put("type", "tool_use").put("id", "gift-call")
                .put("name", "fixture_0").put("input", input);
        String toolJson = new JSONObject(ZCodeGiftUsageHttpTest.json("full"))
                .put("stop_reason", "tool_use").put("content", new JSONArray().put(block)).toString();
        String toolStream = ZCodeGiftUsageHttpTest.stream("full", false).split("event: content_block_start", 2)[0]
                + ZCodeGiftUsageHttpTest.event("content_block_start", ",\"index\":0,\"content_block\":" + new JSONObject(block.toString()).put("input", new JSONObject()))
                + ZCodeGiftUsageHttpTest.event("content_block_delta", ",\"index\":0,\"delta\":" + new JSONObject().put("type", "input_json_delta").put("partial_json", input.toString()))
                + ZCodeGiftUsageHttpTest.event("content_block_stop", ",\"index\":0")
                + ZCodeGiftUsageHttpTest.event("message_delta", ",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":7}")
                + ZCodeGiftUsageHttpTest.event("message_stop", "");
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((request, round) -> {
            check(request.path.contains("/messages"), "Gift upstream uses its native Messages endpoint");
            check(request.body.getJSONArray("tools").length() == count, "declared tools reach Gift");
            if (round == 2) {
                JSONArray messages = request.body.getJSONArray("messages");
                JSONObject returned = messages.getJSONObject(messages.length()-1).getJSONArray("content").getJSONObject(0);
                check("tool_result".equals(returned.optString("type")) && "gift-call".equals(returned.optString("tool_use_id")), "result keeps call identity");
                check(result.equals(returned.optString("content")), "result arrives unchanged");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, stream ? "text/event-stream" : "application/json",
                    round == 1 ? (stream ? toolStream : toolJson) : (stream ? ZCodeGiftUsageHttpTest.stream("full", true) : ZCodeGiftUsageHttpTest.json("full")));
        })) {
            ZCodeGift.setFixtureBase("http://127.0.0.1:" + up.server.getLocalPort());
            ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
            JSONObject cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
            cfg.getJSONObject("server").put("authKey", "fixture-auth");
            try (VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(cfg, up, false)) {
                g.gateway.setGiftTransportForTest(gift);
                g.gateway.setVendorConnectionsForTests(url -> { throw new AssertionError("Gift must not call paid transport"); });
                JSONArray tools = new JSONArray();
                for (int j = 0; j < count; j++) tools.put(new JSONObject().put("type", "function").put("name", "fixture_"+j)
                        .put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject().put("value", new JSONObject().put("type", "string")))));
                JSONObject body = responsesBody(stream).put("tools", tools);
                VendorPolicyGatewayHttpTest.Result first = VendorPolicyGatewayHttpTest.post(g, "/v1/responses", body);
                check(first.status == 200, "first Gift tool request succeeds");
                JSONArray items = completed(first.body, stream).getJSONArray("output");
                JSONObject call = null;
                for (int j = 0; j < items.length(); j++) if ("function_call".equals(items.getJSONObject(j).optString("type"))) call = items.getJSONObject(j);
                check(call != null && "fixture_0".equals(call.optString("name")) && "gift-call".equals(call.optString("call_id")), "client receives named Gift call with ID");
                check(arg.equals(new JSONObject(call.getString("arguments")).getString("value")), "tool argument arrives unchanged");
                body.put("input", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello"))
                        .put(new JSONObject().put("type", "function_call").put("name", call.getString("name")).put("call_id", call.getString("call_id")).put("arguments", call.getString("arguments")))
                        .put(new JSONObject().put("type", "function_call_output").put("call_id", call.getString("call_id")).put("output", result)));
                VendorPolicyGatewayHttpTest.Result second = VendorPolicyGatewayHttpTest.post(g, "/v1/responses", body);
                check(second.status == 200 && "completed".equals(completed(second.body, stream).optString("status")) && second.body.contains("hello"), "second Gift turn completes");
                check(gift.opens.get() == 2 && up.requests.size() == 2, "exactly two Gift sends");
            } finally { ZCodeGift.setFixtureBase(null); ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests(); }
        }
        System.out.println("Responses Gift tool round trip PASS (" + count + " tools, stream=" + stream + ")");
    }

    static void giftResponsesAdmission() throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((r, n) -> {
            throw new AssertionError("unexpected upstream request");
        })) {
            JSONObject config = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
            config.getJSONObject("server").put("authKey", "fixture-auth");
            java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
            try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(config, up, false)) {
                gateway.gateway.setVendorConnectionsForTests(url -> { throw new AssertionError("unexpected paid request"); });
                gateway.gateway.setGiftTransportForTest(new GatewayServer.GiftTransport() {
                    public JSONObject summary(String jwt, String device) {
                        reads.incrementAndGet();
                        return new JSONObject().put("ok", false).put("status", 429).put("retryAfterMs", 3000);
                    }
                    public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed) {
                        throw new AssertionError("unknown balance must block Gift inference");
                    }
                });
                for (JSONObject body : Arrays.asList(responsesBody(false).put("store", true),
                        responsesBody(true).put("max_tool_calls", 1))) {
                    VendorPolicyGatewayHttpTest.Result refused = VendorPolicyGatewayHttpTest.post(gateway, "/v1/responses", body);
                    check(refused.status == 400 && reads.get() == 0, "native-only fields rejected before balance lookup");
                }
                for (boolean stream : new boolean[]{false, true}) {
                    VendorPolicyGatewayHttpTest.Result refused = VendorPolicyGatewayHttpTest.post(gateway, "/v1/responses", responsesBody(stream));
                    check(refused.status == 429 && refused.body.contains("未改用付费 Plan"), "unknown Gift balance reported before HTTP stream commit");
                }
                check(reads.get() == 2 && up.requests.isEmpty(), "no inference when balance is uncertain");
            }
        }
        System.out.println("Responses Gift admission PASS");
    }

    static void giftResponsesStreamProjectionDiagnostics() throws Exception {
        java.nio.file.Path ledgerDir = java.nio.file.Files.createTempDirectory("zcode-gift-resp-proj-");
        UsageLedger.init(ledgerDir.toFile());
        final String[] upstreamMode = {"ok"};
        try {
            try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((request, round) -> {
                String mode = upstreamMode[0];
                if ("ok".equals(mode)) {
                    return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", ZCodeGiftUsageHttpTest.stream("full", true));
                }
                if ("dup_tool_id".equals(mode)) {
                    String b0 = new JSONObject().put("type", "tool_use").put("id", "dup-call-1").put("name", "fixture_0").put("input", new JSONObject()).toString();
                    String b1 = new JSONObject().put("type", "tool_use").put("id", "dup-call-1").put("name", "fixture_1").put("input", new JSONObject()).toString();
                    String sse = ZCodeGiftUsageHttpTest.event("message_start", ",\"message\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + ZCodeGiftUsageHttpTest.UPSTREAM + "\",\"content\":[],\"usage\":{\"input_tokens\":5}}")
                            + ZCodeGiftUsageHttpTest.event("content_block_start", ",\"index\":0,\"content_block\":" + b0)
                            + ZCodeGiftUsageHttpTest.event("content_block_delta", ",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"x\\\":1}\"}")
                            + ZCodeGiftUsageHttpTest.event("content_block_stop", ",\"index\":0")
                            + ZCodeGiftUsageHttpTest.event("content_block_start", ",\"index\":1,\"content_block\":" + b1)
                            + ZCodeGiftUsageHttpTest.event("content_block_delta", ",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"y\\\":2}\"}")
                            + ZCodeGiftUsageHttpTest.event("content_block_stop", ",\"index\":1")
                            + ZCodeGiftUsageHttpTest.event("message_delta", ",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":9}")
                            + ZCodeGiftUsageHttpTest.event("message_stop", "");
                    return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", sse);
                }
                if ("upstream_error".equals(mode)) {
                    String sse = ZCodeGiftUsageHttpTest.event("message_start", ",\"message\":{\"id\":\"m2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + ZCodeGiftUsageHttpTest.UPSTREAM + "\",\"content\":[]}")
                            + "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"upstream gift busy\"}}\n\n";
                    return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", sse);
                }
                if ("upstream_eof".equals(mode)) {
                    return new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", ZCodeGiftUsageHttpTest.stream("full", false));
                }
                throw new IllegalStateException("unknown mode " + mode);
            })) {
                ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests();
                ZCodeGift.setFixtureBase("http://127.0.0.1:" + up.server.getLocalPort());
                JSONObject cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                cfg.getJSONObject("server").put("authKey", "fixture-auth-8ch");
                ZCodeGiftBusyGatewayHttpTest.Transport transport = new ZCodeGiftBusyGatewayHttpTest.Transport();
                ZCodeGiftUsageHttpTest.Gateway g = new ZCodeGiftUsageHttpTest.Gateway(cfg, transport);
                g.gateway.setVendorConnectionsForTests(url -> { throw new AssertionError("Gift must not call paid transport"); });
                g.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
                try {
                    int port = g.getListeningPort();
                    String reqJson = responsesBody(true).toString();
                    java.lang.reflect.Method sendM = NanoHTTPD.Response.class.getDeclaredMethod("send", OutputStream.class);
                    sendM.setAccessible(true);

                    // helper to fetch latest row by requestId
                    java.util.function.Function<String, JSONObject> rowOf = rid -> {
                        JSONArray arr = UsageLedger.recentRequests(30);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.getJSONObject(i);
                            if (rid.equals(o.optString("requestId"))) return o;
                        }
                        throw new AssertionError("missing ledger row for " + rid);
                    };

                    // 1) Normal success -> response.completed, message_stop, terminalSeen=true, conversionStatus=ok, deliveryStatus=delivered
                    upstreamMode[0] = "ok";
                    NanoHTTPD.Response rOk = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridOk = rOk.getHeader("X-AllIn-Request-Id");
                    ByteArrayOutputStream okOut = new ByteArrayOutputStream();
                    sendM.invoke(rOk, okOut); rOk.close();
                    String okBody = okOut.toString("UTF-8");
                    check(okBody.contains("response.completed"), "Gift Resp ok missing response.completed: " + okBody);
                    JSONObject rowOk = rowOf.apply(ridOk);
                    check(rowOk.optInt("statusCode") == 200 && rowOk.optInt("upstreamStatus") == 200
                            && "message_stop".equals(rowOk.optString("lastSseEvent"))
                            && Boolean.TRUE.equals(rowOk.opt("terminalSeen"))
                            && "ok".equals(rowOk.optString("conversionStatus"))
                            && "delivered".equals(rowOk.optString("deliveryStatus")),
                            "Gift Resp ok ledger mismatch: " + rowOk);

                    // 2a) Native Messages ended normally (message_stop), final Responses projection failed, response.failed delivered
                    upstreamMode[0] = "dup_tool_id";
                    NanoHTTPD.Response rProj = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridProj = rProj.getHeader("X-AllIn-Request-Id");
                    ByteArrayOutputStream projOut = new ByteArrayOutputStream();
                    sendM.invoke(rProj, projOut); rProj.close();
                    String projBody = projOut.toString("UTF-8");
                    check(projBody.contains("response.failed") && !projBody.contains("response.completed"),
                            "Gift Resp proj fail must emit response.failed: " + projBody);
                    JSONObject rowProj = rowOf.apply(ridProj);
                    check(rowProj.optInt("statusCode") == 502 && rowProj.optInt("upstreamStatus") == 200
                            && "message_stop".equals(rowProj.optString("lastSseEvent"))
                            && Boolean.TRUE.equals(rowProj.opt("terminalSeen"))
                            && "failed".equals(rowProj.optString("conversionStatus"))
                            && "conversion".equals(rowProj.optString("failurePhase"))
                            && "conversion_validation_failed".equals(rowProj.optString("failureReason"))
                            && Boolean.TRUE.equals(rowProj.optBoolean("conversionValidationFailed"))
                            && "delivered".equals(rowProj.optString("deliveryStatus")),
                            "Gift Resp proj fail (response.failed delivered) mismatch: " + rowProj);

                    // 2b) Projection failed AND downstream write of response.failed fails -> deliveryStatus=failed, conversion attribution retained
                    NanoHTTPD.Response rProjDrop = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridProjDrop = rProjDrop.getHeader("X-AllIn-Request-Id");
                    OutputStream failingProjOut = new OutputStream() {
                        final ByteArrayOutputStream seen = new ByteArrayOutputStream();
                        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
                        @Override public void write(byte[] b, int off, int len) throws IOException {
                            seen.write(b, off, len);
                            if (seen.toString("UTF-8").contains("response.failed")) throw new IOException("client dropped response.failed");
                        }
                    };
                    try { sendM.invoke(rProjDrop, failingProjOut); } catch (Exception ignored) {}
                    rProjDrop.close();
                    JSONObject rowProjDrop = rowOf.apply(ridProjDrop);
                    check(rowProjDrop.optInt("statusCode") == 502
                            && "message_stop".equals(rowProjDrop.optString("lastSseEvent"))
                            && Boolean.TRUE.equals(rowProjDrop.opt("terminalSeen"))
                            && "failed".equals(rowProjDrop.optString("conversionStatus"))
                            && "conversion".equals(rowProjDrop.optString("failurePhase"))
                            && "conversion_validation_failed".equals(rowProjDrop.optString("failureReason"))
                            && "failed".equals(rowProjDrop.optString("deliveryStatus")),
                            "Gift Resp proj fail + write drop mismatch: " + rowProjDrop);

                    // 3a) Upstream failed first (event: error before message_stop) -> preserves upstream attribution, NOT overwritten as conversion failure
                    upstreamMode[0] = "upstream_error";
                    NanoHTTPD.Response rUpErr = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridUpErr = rUpErr.getHeader("X-AllIn-Request-Id");
                    ByteArrayOutputStream upErrOut = new ByteArrayOutputStream();
                    sendM.invoke(rUpErr, upErrOut); rUpErr.close();
                    check(upErrOut.toString("UTF-8").contains("response.failed"), "Gift Resp upstream error must emit response.failed");
                    JSONObject rowUpErr = rowOf.apply(ridUpErr);
                    check(rowUpErr.optInt("statusCode") == 502
                            && !Boolean.TRUE.equals(rowUpErr.opt("terminalSeen"))
                            && "read_response_body".equals(rowUpErr.optString("failurePhase"))
                            && "upstream_explicit_error".equals(rowUpErr.optString("failureReason"))
                            && "upstream_aborted".equals(rowUpErr.optString("conversionStatus"))
                            && "delivered".equals(rowUpErr.optString("deliveryStatus")),
                            "Gift Resp upstream explicit error mismatch: " + rowUpErr);

                    // 3b) Upstream failed first (premature EOF before message_stop) -> preserves premature_eof, NOT conversion failure
                    upstreamMode[0] = "upstream_eof";
                    NanoHTTPD.Response rUpEof = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridUpEof = rUpEof.getHeader("X-AllIn-Request-Id");
                    ByteArrayOutputStream upEofOut = new ByteArrayOutputStream();
                    sendM.invoke(rUpEof, upEofOut); rUpEof.close();
                    check(upEofOut.toString("UTF-8").contains("response.failed"), "Gift Resp upstream EOF must emit response.failed");
                    JSONObject rowUpEof = rowOf.apply(ridUpEof);
                    check(rowUpEof.optInt("statusCode") == 502
                            && !Boolean.TRUE.equals(rowUpEof.opt("terminalSeen"))
                            && "read_response_body".equals(rowUpEof.optString("failurePhase"))
                            && "premature_eof".equals(rowUpEof.optString("failureReason"))
                            && "upstream_aborted".equals(rowUpEof.optString("conversionStatus"))
                            && "delivered".equals(rowUpEof.optString("deliveryStatus")),
                            "Gift Resp upstream premature EOF mismatch: " + rowUpEof);

                    // 4) Native Messages ok + projection ok, downstream final frame write fails -> downstream_delivery, NOT delivered
                    upstreamMode[0] = "ok";
                    NanoHTTPD.Response rDownFail = g.gateway.serve(ResponsesGatewayOfflineTest.session(reqJson, "fixture-auth-8ch", "/v1/responses"));
                    String ridDownFail = rDownFail.getHeader("X-AllIn-Request-Id");
                    OutputStream failingCompletedOut = new OutputStream() {
                        final ByteArrayOutputStream seen = new ByteArrayOutputStream();
                        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
                        @Override public void write(byte[] b, int off, int len) throws IOException {
                            seen.write(b, off, len);
                            if (seen.toString("UTF-8").contains("response.completed")) throw new IOException("client dropped final completed frame");
                        }
                    };
                    try { sendM.invoke(rDownFail, failingCompletedOut); } catch (Exception ignored) {}
                    rDownFail.close();
                    JSONObject rowDownFail = rowOf.apply(ridDownFail);
                    check("message_stop".equals(rowDownFail.optString("lastSseEvent"))
                            && Boolean.TRUE.equals(rowDownFail.opt("terminalSeen"))
                            && "ok".equals(rowDownFail.optString("conversionStatus"))
                            && "downstream_delivery".equals(rowDownFail.optString("failurePhase"))
                            && !"delivered".equals(rowDownFail.optString("deliveryStatus")),
                            "Gift Resp downstream write fail mismatch: " + rowDownFail);

                    // Verify persisted ledger + reload keeps exact values across all scenarios
                    String csv = UsageLedger.csv(1);
                    check(csv.contains(ridProj) && csv.contains("conversion_validation_failed"), "CSV missing Gift projection failure");
                    UsageLedger.init(ledgerDir.toFile());
                    JSONObject reloadedProj = rowOf.apply(ridProj);
                    check("failed".equals(reloadedProj.optString("conversionStatus"))
                            && "conversion_validation_failed".equals(reloadedProj.optString("failureReason"))
                            && "delivered".equals(reloadedProj.optString("deliveryStatus")),
                            "Reloaded Gift projection failure mismatch: " + reloadedProj);
                    JSONObject reloadedUpErr = rowOf.apply(ridUpErr);
                    check("upstream_explicit_error".equals(reloadedUpErr.optString("failureReason"))
                            && "upstream_aborted".equals(reloadedUpErr.optString("conversionStatus"))
                            && "delivered".equals(reloadedUpErr.optString("deliveryStatus")),
                            "Reloaded Gift upstream error mismatch: " + reloadedUpErr);
                    check(up.requests.size() == 6 && transport.opens.get() == 6,
                            "expected exact 6 single-send Gift attempts without replay: up=" + up.requests.size() + " opens=" + transport.opens.get());
                } finally { g.stop(); ZCodeGift.setFixtureBase(null); ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests(); }
            }
        } finally {
            GatewayStreamReadOfflineTest.closeLedger();
            try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(ledgerDir)) {
                for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    java.nio.file.Files.deleteIfExists(p);
                }
            }
        }
        System.out.println("ZCode Gift streaming Responses ledger projection diagnostics PASS (all 6 scenarios)");
    }

    static void nativePlanIsolationControl() throws Exception {
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger sends = new java.util.concurrent.atomic.AtomicInteger();
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((request, n) -> {
            if (request.path.endsWith("/api/biz/subscription/list")) {
                reads.incrementAndGet();
                String key = request.headers.get("Authorization");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json",
                        "active-key".equals(key) ? "{\"data\":[{\"status\":\"VALID\"}]}" : "{\"data\":[]}");
            }
            sends.incrementAndGet();
            check(request.path.endsWith("/messages"), "native inference endpoint: " + request.path);
            check("active-key".equals(request.headers.get("x-api-key")), "native plan credential");
            check("thinking".equals(request.body.getJSONArray("messages").getJSONObject(0)
                    .getJSONArray("content").getJSONObject(0).optString("type")), "protected block reaches native upstream");
            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", ZCodeGiftUsageHttpTest.json("full"));
        })) {
            for (boolean active : new boolean[]{true, false}) {
                JSONObject cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                cfg.getJSONObject("server").put("authKey", "fixture-auth");
                JSONObject provider = cfg.getJSONArray("providers").getJSONObject(0).put("protocol", "anthropic");
                provider.getJSONArray("accounts").getJSONObject(0).put("id", active ? "active" : "free")
                        .put("token", active ? "active-key" : "free-key").put("plan", "fixture-plan");
                ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                gift.allowed = false;
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(cfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(gift);
                    JSONObject body = VendorPolicyGatewayHttpTest.body(ZCodeGiftUsageHttpTest.MODEL, false);
                    body.put("messages", new JSONArray().put(new JSONObject().put("role", "assistant").put("content", new JSONArray().put(
                            new JSONObject().put("type", "thinking").put("thinking", "fixture").put("signature", "fixture-signature"))))
                            .put(new JSONObject().put("role", "user").put("content", "hello")));
                    check(NativeAnthropicPolicy.requiresNative(body), "protected fixture requires native");
                    int priorReads = reads.get(), priorSends = sends.get();
                    VendorPolicyGatewayHttpTest.Result result = VendorPolicyGatewayHttpTest.post(gateway, "/v1/messages", body);
                    check(reads.get() == priorReads + 1, "entitlement read reached for " + active + ": " + result.body);
                    if (active) {
                        check(result.status == 200 && result.body.contains("hello"), "native positive control: " + result.status + " " + result.body);
                        check(sends.get() == priorSends + 1, "native positive control sends once");
                    } else {
                        check(result.status == 402 && result.body.contains("无有效 Coding Plan"), "native isolation reason: " + result.status + " " + result.body);
                        check(sends.get() == priorSends, "native no-plan sends zero inference requests");
                    }
                    check(gift.opens.get() == 0, "protected native request does not use Gift conversion");
                }
            }
        }
        System.out.println("ZCode native plan isolation positive/negative controls PASS");
    }

    static void groupGiftControl() throws Exception {
        java.util.concurrent.atomic.AtomicInteger paid = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger openaiCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger anthropicCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean failOpenai = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean failGiftUpstream = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean failPaidA = new java.util.concurrent.atomic.AtomicBoolean(false);
        List<String> paidCreds = java.util.Collections.synchronizedList(new ArrayList<String>());
        List<String> anthropicCreds = java.util.Collections.synchronizedList(new ArrayList<String>());

        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((request, n) -> {
            if (request.path.endsWith("/api/biz/subscription/list")) {
                String auth = request.headers.get("Authorization");
                if ("paid-a".equals(auth) || "paid-b".equals(auth) || "active-key".equals(auth)) {
                    return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", "{\"data\":[{\"status\":\"VALID\"}]}");
                }
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", "{\"data\":[]}");
            }
            if (request.path.startsWith("/openai/")) {
                openaiCalls.incrementAndGet();
                if (failOpenai.get()) return new VendorPolicyGatewayHttpTest.Reply(429, "application/json", "{\"error\":\"busy\"}");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", VendorPolicyGatewayHttpTest.CHAT);
            }
            if (request.path.startsWith("/claude/")) {
                anthropicCalls.incrementAndGet();
                anthropicCreds.add(request.headers.get("x-api-key"));
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", ZCodeGiftUsageHttpTest.json("full"));
            }
            if (request.path.contains("/messages")) {
                if (request.headers.containsKey("x-api-key") && "active-key".equals(request.headers.get("x-api-key"))) {
                    paid.incrementAndGet();
                    paidCreds.add("x-api-key:" + request.headers.get("x-api-key"));
                    return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", ZCodeGiftUsageHttpTest.json("full"));
                }
                if (failGiftUpstream.get()) return new VendorPolicyGatewayHttpTest.Reply(429, "application/json", "{\"code\":3008}");
                return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", ZCodeGiftUsageHttpTest.json("full"));
            }
            int paidOrdinal = paid.incrementAndGet();
            String auth = request.headers.get("Authorization");
            paidCreds.add(auth);
            if (failPaidA.get() && paidOrdinal == 1) {
                return new VendorPolicyGatewayHttpTest.Reply(429, "application/json", "{\"error\":\"rate_limited\"}");
            }
            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", VendorPolicyGatewayHttpTest.CHAT);
        })) {
            ZCodeGift.setFixtureBase("http://127.0.0.1:" + up.server.getLocalPort());
            ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests();
            try {
                // 1) Order control: ["openai/gpt-4o", "zcode/<model>"] — OpenAI first, Gift only on failover; never whole-group Gift-first.
                JSONObject cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                cfg.getJSONObject("server").put("authKey", "fixture-auth");
                cfg.put("failover", new JSONObject().put("enabled", true).put("maxTargets", 4).put("maxAttempts", 6));
                cfg.put("routing", new JSONObject().put("groupsEnabled", true));
                cfg.getJSONArray("providers").put(new JSONObject().put("id", "openai").put("protocol", "openai")
                        .put("enabled", true).put("baseUrl", "http://127.0.0.1:" + up.server.getLocalPort() + "/openai")
                        .put("keys", new JSONArray().put("sk-openai-1")).put("models", new JSONArray().put("gpt-4o")));
                cfg.getJSONArray("providers").put(new JSONObject().put("id", "openai-backup").put("protocol", "openai")
                        .put("enabled", true).put("baseUrl", "http://127.0.0.1:" + up.server.getLocalPort() + "/openai")
                        .put("keys", new JSONArray().put("sk-openai-backup")).put("models", new JSONArray().put("gpt-4o")));
                cfg.getJSONArray("providers").put(new JSONObject().put("id", "anthropic").put("protocol", "anthropic")
                        .put("enabled", true).put("baseUrl", "http://127.0.0.1:" + up.server.getLocalPort() + "/claude")
                        .put("keys", new JSONArray().put("claude-key")).put("models", new JSONArray().put("claude-sonnet-4")));
                cfg.put("groups", new JSONArray()
                        .put(new JSONObject().put("id", "openai-first").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put("openai/gpt-4o").put(ZCodeGiftUsageHttpTest.MODEL)))
                        .put(new JSONObject().put("id", "zcode-first").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL).put("openai-backup/gpt-4o")))
                        .put(new JSONObject().put("id", "sole-zcode").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL)))
                        .put(new JSONObject().put("id", "native-failover").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL).put("anthropic/claude-sonnet-4"))));
                // Pure gift-only ZCode account (enabled jwt, no plan, no static token).
                JSONObject zcAcc = cfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                zcAcc.put("id", "free-jwt-only").remove("token");
                zcAcc.remove("plan");
                cfg.getJSONArray("providers").getJSONObject(0).put("keys", new JSONArray());

                ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(cfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(gift);

                    // 1a) OpenAI succeeds -> Gift NOT called (respects group order)
                    failOpenai.set(false);
                    VendorPolicyGatewayHttpTest.Result r1 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/openai-first", false));
                    check(r1.status == 200 && openaiCalls.get() == 1 && gift.opens.get() == 0 && paid.get() == 0,
                            "group order violated: status=" + r1.status + " openai=" + openaiCalls + " gift=" + gift.opens + " paid=" + paid);

                    // 1b) OpenAI fails 429 -> fails over to Gift
                    failOpenai.set(true);
                    VendorPolicyGatewayHttpTest.Result r2 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/openai-first", false));
                    check(r2.status == 200 && openaiCalls.get() == 2 && gift.opens.get() == 1 && paid.get() == 0,
                            "group failover to Gift failed: status=" + r2.status + " openai=" + openaiCalls + " gift=" + gift.opens + " paid=" + paid);

                    // 2) Sole gift-only target (even with jwt-only account & no token): succeeds via Gift; 402 if Gift excludes model
                    VendorPolicyGatewayHttpTest.Result r3 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/sole-zcode", false));
                    check(r3.status == 200 && gift.opens.get() == 2 && paid.get() == 0,
                            "sole gift-only group target failed: status=" + r3.status + " gift=" + gift.opens + " paid=" + paid);
                    check("group/sole-zcode".equals(new JSONObject(r3.body).optString("model")),
                            "group Gift response must echo requested group model: " + r3.body);

                    // 2b) /api/test-model on group/sole-zcode must report billing="gift"
                    gateway.gateway.setGiftTransportForTest(new GatewayServer.GiftTransport() {
                        public JSONObject summary(String jwt, String device) { return gift.summary(jwt, device); }
                        public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed) {
                            return ZCodeGift.openStream(jwt, device, site, model, body, "probe-session", 10000, dressed, null, null, null);
                        }
                    });
                    try {
                        HttpURLConnection probeConn = (HttpURLConnection) new URL("http://127.0.0.1:" + gateway.getListeningPort() + "/api/test-model").openConnection();
                        probeConn.setConnectTimeout(5000); probeConn.setReadTimeout(15000);
                        probeConn.setRequestMethod("POST"); probeConn.setDoOutput(true);
                        probeConn.setRequestProperty("Content-Type", "application/json");
                        probeConn.setRequestProperty("x-all-in-management", GatewayManagementCredential.get());
                        try (OutputStream o = probeConn.getOutputStream()) {
                            o.write(new JSONObject().put("model", "group/sole-zcode").toString().getBytes(StandardCharsets.UTF_8));
                        }
                        int probeStatus = probeConn.getResponseCode();
                        String probeBody = ZCodeGiftUsageHttpTest.read(probeStatus >= 400 ? probeConn.getErrorStream() : probeConn.getInputStream());
                        probeConn.disconnect();
                        JSONObject probeGiftJson = new JSONObject(probeBody);
                        check(probeStatus == 200 && probeGiftJson.optBoolean("ok")
                                        && "gift".equals(probeGiftJson.optString("billing")),
                                "/api/test-model group Gift must report billing=gift: " + probeBody);
                    } finally {
                        gateway.gateway.setGiftTransportForTest(gift);
                    }

                    gift.allowed = false;
                    VendorPolicyGatewayHttpTest.Result r4 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/sole-zcode", false));
                    check(r4.status == 402 && paid.get() == 0,
                            "sole gift-only excluded model must 402 with 0 paid: status=" + r4.status + " paid=" + paid + " body=" + r4.body);

                    // 3) Gift excluded/unsupported in gift-only group -> fails over to next non-ZCode target
                    failOpenai.set(false);
                    VendorPolicyGatewayHttpTest.Result r5 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/zcode-first", false));
                    check(r5.status == 200 && openaiCalls.get() == 3 && paid.get() == 0,
                            "gift-only unsupported failover failed: status=" + r5.status + " openai=" + openaiCalls + " paid=" + paid);

                    // 4) Native Anthropic in gift-only group: skips Gift, 0 paid, sole rejects 402, failover reaches anthropic/claude-sonnet-4
                    gift.allowed = true;
                    JSONObject nativeSole = VendorPolicyGatewayHttpTest.body("group/sole-zcode", false);
                    nativeSole.put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "assistant").put("content", new JSONArray().put(
                                    new JSONObject().put("type", "thinking").put("thinking", "t").put("signature", "sig"))))
                            .put(new JSONObject().put("role", "user").put("content", "hi")));
                    check(NativeAnthropicPolicy.requiresNative(nativeSole), "nativeSole requiresNative");
                    int giftBeforeNative = gift.opens.get();
                    VendorPolicyGatewayHttpTest.Result r6 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/messages", nativeSole);
                    check(r6.status == 402 && gift.opens.get() == giftBeforeNative && paid.get() == 0,
                            "gift-only native sole must 402 with 0 gift/paid: status=" + r6.status + " body=" + r6.body);

                    JSONObject nativeFo = new JSONObject(nativeSole.toString()).put("model", "group/native-failover");
                    VendorPolicyGatewayHttpTest.Result r7 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/messages", nativeFo);
                    check(r7.status == 200 && gift.opens.get() == giftBeforeNative && paid.get() == 0
                                    && anthropicCalls.get() == 1 && "claude-key".equals(anthropicCreds.get(0)),
                            "gift-only native failover failed: status=" + r7.status + " claude=" + anthropicCalls + " body=" + r7.body);
                }

                // 5) Multi-paid-account group: Gift dedup (at most 1 summary/attempt per zcode/<model> target),
                //    Gift 429 NEVER falls back to ZCode Coding Plan (fails over to OpenAI instead),
                //    and Gift-not-covered falls back ONLY to explicit plan accounts (paid-a -> paid-b).
                paid.set(0); paidCreds.clear(); openaiCalls.set(0); failOpenai.set(false);
                ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests();
                JSONObject multiCfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                multiCfg.getJSONObject("server").put("authKey", "fixture-auth");
                multiCfg.put("failover", new JSONObject().put("enabled", true).put("maxTargets", 4).put("maxAttempts", 6));
                multiCfg.put("routing", new JSONObject().put("groupsEnabled", true));
                JSONArray multiAccs = multiCfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts");
                multiAccs.getJSONObject(0).put("id", "free-session").put("token", "free-key");
                multiAccs.put(new JSONObject().put("id", "paid-a-acc").put("enabled", true).put("token", "paid-a").put("plan", "pro"));
                multiAccs.put(new JSONObject().put("id", "paid-b-acc").put("enabled", true).put("token", "paid-b").put("plan", "pro"));
                multiCfg.getJSONArray("providers").put(new JSONObject().put("id", "openai").put("protocol", "openai")
                        .put("enabled", true).put("baseUrl", "http://127.0.0.1:" + up.server.getLocalPort() + "/openai")
                        .put("keys", new JSONArray().put("sk-openai-2")).put("models", new JSONArray().put("gpt-4o")));
                multiCfg.put("groups", new JSONArray()
                        .put(new JSONObject().put("id", "zcode-first").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL).put("openai/gpt-4o")))
                        .put(new JSONObject().put("id", "sole-zcode").put("enabled", true).put("strategy", "order")
                                .put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL))));

                final java.util.concurrent.atomic.AtomicInteger summaryCalls = new java.util.concurrent.atomic.AtomicInteger();
                final java.util.concurrent.atomic.AtomicBoolean allowGift = new java.util.concurrent.atomic.AtomicBoolean(true);
                final ZCodeGiftBusyGatewayHttpTest.Transport baseGift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                GatewayServer.GiftTransport countingGift = new GatewayServer.GiftTransport() {
                    public JSONObject summary(String jwt, String device) {
                        summaryCalls.incrementAndGet();
                        baseGift.allowed = allowGift.get();
                        return baseGift.summary(jwt, device);
                    }
                    public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed) {
                        return baseGift.open(jwt, device, site, model, body, dressed);
                    }
                    public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed, ZCodeGift.Observer observer, String stableAccount) {
                        return baseGift.open(jwt, device, site, model, body, dressed, observer, stableAccount);
                    }
                };
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(multiCfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(countingGift);

                    // 5a) Gift 429 -> must NOT fall back into ZCode Coding Plan; must fail over to OpenAI
                    failGiftUpstream.set(true); allowGift.set(true);
                    VendorPolicyGatewayHttpTest.Result rRate = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/zcode-first", false));
                    check(rRate.status == 200 && paid.get() == 0 && openaiCalls.get() == 1 && summaryCalls.get() == 1,
                            "Gift 429 must skip ZCode Coding Plan and failover to OpenAI: status=" + rRate.status
                                    + " paid=" + paid + " openai=" + openaiCalls + " summaries=" + summaryCalls);

                    // 5b) Gift excludes model -> Gift summary queried ONCE (dedup across 2 paid accounts), paid-a 429 -> paid-b 200
                    failGiftUpstream.set(false); allowGift.set(false); failPaidA.set(true);
                    ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests();
                    int summariesBefore = summaryCalls.get();
                    VendorPolicyGatewayHttpTest.Result rMultiPaid = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body("group/sole-zcode", false));
                    check(rMultiPaid.status == 200 && summaryCalls.get() == summariesBefore + 1 && paid.get() == 2,
                            "Multi-paid dedup failed: status=" + rMultiPaid.status
                                    + " summariesDelta=" + (summaryCalls.get() - summariesBefore) + " paid=" + paid);
                    check(paidCreds.contains("Bearer paid-a") && paidCreds.contains("Bearer paid-b")
                                    && !paidCreds.contains("Bearer free-key"),
                            "Paid credentials leaked free account: " + paidCreds);
                }

                // 6) Native Anthropic group positive control with explicit paid Anthropic ZCode account
                paid.set(0); paidCreds.clear();
                JSONObject nativePaidCfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                nativePaidCfg.getJSONObject("server").put("authKey", "fixture-auth");
                nativePaidCfg.put("routing", new JSONObject().put("groupsEnabled", true));
                nativePaidCfg.getJSONArray("providers").getJSONObject(0).put("protocol", "anthropic");
                nativePaidCfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0)
                        .put("id", "active-native").put("token", "active-key").put("plan", "pro");
                nativePaidCfg.put("groups", new JSONArray().put(new JSONObject().put("id", "native-paid").put("enabled", true)
                        .put("strategy", "order").put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL))));
                ZCodeGiftBusyGatewayHttpTest.Transport nativeGift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(nativePaidCfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(nativeGift);
                    JSONObject nativePaidBody = VendorPolicyGatewayHttpTest.body("group/native-paid", false);
                    nativePaidBody.put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "assistant").put("content", new JSONArray().put(
                                    new JSONObject().put("type", "thinking").put("thinking", "t").put("signature", "sig"))))
                            .put(new JSONObject().put("role", "user").put("content", "hi")));
                    VendorPolicyGatewayHttpTest.Result rNativePaid = VendorPolicyGatewayHttpTest.post(gateway, "/v1/messages", nativePaidBody);
                    check(rNativePaid.status == 200 && nativeGift.opens.get() == 0 && paid.get() == 1
                                    && paidCreds.contains("x-api-key:active-key"),
                            "Native paid group positive control failed: status=" + rNativePaid.status
                                    + " gift=" + nativeGift.opens + " paid=" + paid + " creds=" + paidCreds);
                }

                // 7) Gift summary 401 preserves HTTP 401 (not 502); soft-disabled (off: true) JWT does not lock pool into gift-only
                JSONObject summary401Cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                summary401Cfg.getJSONObject("server").put("authKey", "fixture-auth");
                JSONObject s401Acc = summary401Cfg.getJSONArray("providers").getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                s401Acc.put("id", "free-401").remove("token");
                s401Acc.remove("plan");
                summary401Cfg.getJSONArray("providers").getJSONObject(0).put("keys", new JSONArray());
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(summary401Cfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(new GatewayServer.GiftTransport() {
                        public JSONObject summary(String jwt, String device) {
                            return new JSONObject().put("ok", false).put("status", 401);
                        }
                        public ZCodeGift.Stream open(String jwt, String device, String site, String model, JSONObject body, boolean dressed) {
                            throw new AssertionError("should not open on 401 summary");
                        }
                    });
                    VendorPolicyGatewayHttpTest.Result r401 = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body(ZCodeGiftUsageHttpTest.MODEL, false));
                    check(r401.status == 401, "gift summary 401 must return HTTP 401: status=" + r401.status + " body=" + r401.body);
                }

                // 8) off: true JWT account + static manual key: static key works normally (not locked by soft-disabled JWT)
                failPaidA.set(false); paid.set(0); paidCreds.clear();
                JSONObject offJwtCfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                offJwtCfg.getJSONObject("server").put("authKey", "fixture-auth");
                JSONObject offProv = offJwtCfg.getJSONArray("providers").getJSONObject(0);
                offProv.getJSONArray("accounts").getJSONObject(0).put("id", "off-jwt").put("off", true).remove("plan");
                offProv.put("keys", new JSONArray().put("manual-static-key"));
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(offJwtCfg, up, false)) {
                    VendorPolicyGatewayHttpTest.Result rOff = VendorPolicyGatewayHttpTest.post(gateway, "/v1/chat/completions",
                            VendorPolicyGatewayHttpTest.body(ZCodeGiftUsageHttpTest.MODEL, false));
                    check(rOff.status == 200 && paid.get() == 1 && paidCreds.contains("Bearer manual-static-key"),
                            "off:true JWT must not lock manual static key into gift-only: status=" + rOff.status + " creds=" + paidCreds);
                }

                // 9) ZCode re-login planChecked: refreshes missing plan and clears revoked plan on duplicate account
                JSONObject reloginCfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                reloginCfg.getJSONObject("server").put("authKey", "fixture-auth");
                JSONObject reloginProv = reloginCfg.getJSONArray("providers").getJSONObject(0);
                JSONObject reloginAcc = reloginProv.getJSONArray("accounts").getJSONObject(0);
                reloginAcc.put("id", "zc-relogin").put("uid", "u-relogin").put("site", "zai")
                        .put("token", "static-key-1").remove("plan");
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(reloginCfg, up, false)) {
                    ZCodeAuth.SignIn upgrade = new ZCodeAuth.SignIn();
                    upgrade.base = "https://api.z.ai/api/coding/paas/v4";
                    upgrade.key = "static-key-1";
                    upgrade.jwt = reloginAcc.optString("jwt");
                    upgrade.device = reloginAcc.optString("device");
                    upgrade.uid = "u-relogin";
                    upgrade.plan = "Coding Plan";
                    upgrade.planChecked = true;
                    java.lang.reflect.Method addM = GatewayServer.class.getDeclaredMethod("addZCodeAccount", String.class, ZCodeAuth.SignIn.class, String.class);
                    addM.setAccessible(true);
                    String id1 = (String) addM.invoke(gateway.gateway, "zai", upgrade, "ZCode User");
                    JSONObject live1 = MultiAccountGatewayOfflineTest.live(gateway.gateway).getJSONArray("providers")
                            .getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                    check("zc-relogin".equals(id1) && "Coding Plan".equals(live1.optString("plan")),
                            "re-login must update empty plan to Coding Plan: id=" + id1 + " acc=" + live1);
                    ZCodeAuth.SignIn downgrade = new ZCodeAuth.SignIn();
                    downgrade.base = upgrade.base;
                    downgrade.key = upgrade.key;
                    downgrade.jwt = upgrade.jwt;
                    downgrade.device = upgrade.device;
                    downgrade.uid = "u-relogin";
                    downgrade.plan = "";
                    downgrade.planChecked = true;
                    String id2 = (String) addM.invoke(gateway.gateway, "zai", downgrade, "ZCode User");
                    JSONObject live2 = MultiAccountGatewayOfflineTest.live(gateway.gateway).getJSONArray("providers")
                            .getJSONObject(0).getJSONArray("accounts").getJSONObject(0);
                    check("zc-relogin".equals(id2) && live2.optString("plan", "").isEmpty(),
                            "re-login with planChecked=true & empty plan must clear stale plan: id=" + id2 + " acc=" + live2);
                }

                System.out.println("ZCode group Gift order, failover, gift-only, dedup & native controls PASS");
            } finally { ZCodeGift.setFixtureBase(null); ZCodeGift.resetBusyForTests(); ZCodeGift.resetCooldownForTests(); }
        }
    }

    static void paidIsolationLoopback() throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream((request, n) -> {
            if (request.path.endsWith("/api/biz/subscription/list"))
                return new VendorPolicyGatewayHttpTest.Reply(503, "application/json", "{}");
            return new VendorPolicyGatewayHttpTest.Reply(200, "application/json", VendorPolicyGatewayHttpTest.CHAT);
        })) {
            for (int mode = 0; mode < 3; mode++) {
                JSONObject cfg = ZCodeGiftUsageHttpTest.config(up.server.getLocalPort());
                cfg.getJSONObject("server").put("authKey", "fixture-auth");
                cfg.put("routing", new JSONObject().put("groupsEnabled", true));
                cfg.put("groups", new JSONArray().put(new JSONObject().put("id", "g1").put("enabled", true)
                        .put("strategy", "order").put("targets", new JSONArray().put(ZCodeGiftUsageHttpTest.MODEL))));
                JSONObject provider = cfg.getJSONArray("providers").getJSONObject(0);
                JSONArray accounts = provider.getJSONArray("accounts");
                accounts.getJSONObject(0).put("id", "free").put("token", "free-key");
                if (mode == 1) accounts.put(new JSONObject().put("id", "paid").put("token", "paid-key").put("plan", "fixture-plan"));
                if (mode == 2) provider.remove("accounts");
                ZCodeGiftBusyGatewayHttpTest.Transport gift = new ZCodeGiftBusyGatewayHttpTest.Transport();
                gift.allowed = false;
                int before = up.requests.size();
                try (VendorPolicyGatewayHttpTest.Gateway gateway = new VendorPolicyGatewayHttpTest.Gateway(cfg, up, false)) {
                    gateway.gateway.setGiftTransportForTest(gift);
                    for (String model : new String[]{ZCodeGiftUsageHttpTest.MODEL, "group/g1"}) {
                        for (int i = 0; i < 3; i++) {
                            VendorPolicyGatewayHttpTest.Result result = VendorPolicyGatewayHttpTest.post(gateway,
                                    "/v1/chat/completions", VendorPolicyGatewayHttpTest.body(model, false));
                            if (mode == 0) check("group/g1".equals(model) ? result.status >= 400 : result.status == 402,
                                    "gift-only must reject " + model + ": " + result.status + " " + result.body);
                            else check(result.status == 200, "paid request " + model + ": " + result.status + " " + result.body);
                        }
                    }
                    if (mode == 0) {
                        JSONObject nativeBody = VendorPolicyGatewayHttpTest.body(ZCodeGiftUsageHttpTest.MODEL, false);
                        nativeBody.getJSONArray("messages").getJSONObject(0).put("content", new JSONArray().put(
                                new JSONObject().put("type", "fixture_protected").put("data", "opaque")));
                        check(NativeAnthropicPolicy.requiresNative(nativeBody), "fixture must require native forwarding");
                        VendorPolicyGatewayHttpTest.Result result = VendorPolicyGatewayHttpTest.post(gateway,
                                "/v1/messages", nativeBody);
                        check(result.status >= 400, "gift-only native must reject");
                        check(up.requests.size() == before, "gift-only must send zero paid requests");
                    } else {
                        check(up.requests.size() == before + 6, "exact paid request count");
                        for (int i = before; i < up.requests.size(); i++) {
                            String expected = mode == 1 ? "Bearer paid-key" : "Bearer fixture-key";
                            check(expected.equals(up.requests.get(i).headers.get("Authorization")), "paid credential isolation");
                        }
                    }
                }
            }
        }
        System.out.println("ZCode paid isolation loopback PASS");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "group-gift-control".equals(args[0])) { groupGiftControl(); return; }
        groupGiftControl();
        nativePlanIsolationControl();
        if (args.length == 1 && "native-control".equals(args[0])) return;
        paidIsolationLoopback();
        personalProjectAndList();
        checkNoPlanUntilConfirmedActive();
        checkSubscriptionGate();
        personalToolRoundTrip(false);
        personalToolRoundTrip(true);
        giftResponsesAdmission();
        giftResponsesToolRoundTrip(false, 1);
        giftResponsesToolRoundTrip(true, 35);
        giftResponsesStreamProjectionDiagnostics();
        List<String> failures = new ArrayList<>();
        for (boolean gift : new boolean[]{true, false}) for (String path : new String[]{"/v1/chat/completions", "/v1/messages", "/v1/responses"})
            for (boolean stream : new boolean[]{false, true}) for (boolean truncated : new boolean[]{false, true}) {
                String label = (gift ? "gift" : "plan") + " " + path + " stream=" + stream + " truncated=" + truncated;
                try { run(gift, path, stream, truncated); System.out.println("PASS " + label); }
                catch (Throwable e) { failures.add(label + ": " + e); System.out.println("FAIL " + label + ": " + e); }
            }
        if (!failures.isEmpty()) throw new AssertionError(failures.size() + " failures: " + failures);
    }
}
