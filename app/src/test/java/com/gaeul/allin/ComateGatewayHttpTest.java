package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;

import java.nio.file.Files;
import java.util.List;

/**
 * WPS Comate 反代端到端 HTTP 测试：网关与上游都跑回环 HTTP，全部凭据与内容为合成值。
 *
 * <p>验证的是「发出的请求字节」与「客户端最后拿到的响应」：官方路径、Cookie 鉴权（无 Bearer）、
 * Comate 固定头、强制流式、tool_choice 压平、developer→system、图片整形、错误分类，
 * 以及账号入池 / 手动模型清单两条管理接口。
 */
public final class ComateGatewayHttpTest {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static final String MODEL = "41000207/deepseek/deepseek-v4-flash//public";
    static final String COOKIE = "wps_sid=fixture-sid";

    static JSONObject provider() {
        JSONObject p = VendorPolicyGatewayHttpTest.provider("comate", "openai", ComateUpstream.BASE_URL, MODEL);
        p.put("keys", new JSONArray());
        p.put("accounts", new JSONArray().put(new JSONObject().put("id", "a")
                .put("name", "fixture account").put("token", COOKIE).put("enabled", true)));
        return p;
    }

    static JSONObject config(JSONObject p) {
        return VendorPolicyGatewayHttpTest.config(p)
                .put("setup", new JSONObject().put("done", true))
                .put("guard", new JSONObject().put("enabled", false))
                .put("privacy", new JSONObject().put("enabled", false));
    }

    static JSONObject chatBody() {
        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "Create a concise title for this conversation."))
                .put(new JSONObject().put("role", "developer").put("content", "synthetic rules"))
                .put(new JSONObject().put("role", "user").put("content", new JSONArray()
                        .put(new JSONObject().put("type", "text").put("text", "hello"))
                        .put(new JSONObject().put("type", "image_url")
                                .put("image_url", "data:image/png;base64,https://cdn.example/fake.png"))));
        return new JSONObject().put("model", "comate/" + MODEL).put("stream", false).put("max_tokens", 64)
                .put("messages", messages)
                .put("tools", new JSONArray().put(new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "lookup")
                                .put("parameters", new JSONObject().put("type", "object")))))
                .put("tool_choice", new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "lookup")));
    }

    static String serve(VendorPolicyGatewayHttpTest.Gateway g, String path, String method, String body) throws Exception {
        NanoHTTPD.Response response = g.serve(RoutingSetupOfflineTest.request("127.0.0.1", path, method, body, null));
        return ResponsesGatewayOfflineTest.read(response.getData());
    }

    /** 与 VendorPolicy 的 post 相同，但这是 OpenAI 端点：不发 anthropic-version 头。 */
    static VendorPolicyGatewayHttpTest.Result post(VendorPolicyGatewayHttpTest.Gateway g, String path, JSONObject body) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                "http://127.0.0.1:" + g.getListeningPort() + path).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Authorization", "Bearer fixture-auth");
        c.setRequestProperty("Accept-Encoding", "identity");
        try (java.io.OutputStream o = c.getOutputStream()) {
            o.write(body.toString().getBytes("UTF-8"));
        }
        VendorPolicyGatewayHttpTest.Result r = new VendorPolicyGatewayHttpTest.Result();
        r.status = c.getResponseCode();
        java.io.InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        if (in != null) try (java.io.InputStream i = in) {
            byte[] b = new byte[2048];
            int n;
            while ((n = i.read(b)) != -1) out.write(b, 0, n);
        }
        r.body = out.toString("UTF-8");
        c.disconnect();
        return r;
    }

    static void chat() throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream(
                (r, n) -> new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", VendorPolicyGatewayHttpTest.SSE));
             VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(config(provider()), up, false)) {
            VendorPolicyGatewayHttpTest.Result result = post(g, "/v1/chat/completions", chatBody());
            check(result.status == 200, "chat status " + result.status + " " + result.body);
            check(up.requests.size() == 1, "one upstream request, got " + up.requests.size());
            VendorPolicyGatewayHttpTest.Request sent = up.requests.get(0);
            check("/llmproxy/v1/user/chat/completions".equals(sent.path), "official path " + sent.path);
            check(COOKIE.equals(sent.headers.get("Cookie")), "wps_sid cookie sent");
            check(sent.headers.get("Authorization") == null, "no bearer for comate");
            check(ComateUpstream.SCENE.equals(sent.headers.get("X-Comate-Scene")), "scene header");
            check(ComateUpstream.VERSION.equals(sent.headers.get("X-Comate-Version")), "version header");
            check(sent.headers.get("X-Request-Id") != null && !sent.headers.get("X-Request-Id").isEmpty(), "request id present");
            check(sent.headers.get("Referer") != null && sent.headers.get("Referer").startsWith("https://comate.wps.cn"), "referer header");
            JSONObject body = sent.body;
            check(body.optBoolean("stream"), "upstream stream forced");
            check(body.optInt("max_tokens") == ComateUpstream.TITLE_MAX_TOKENS, "title budget raised to 1024, got " + body.optInt("max_tokens"));
            check("lookup".equals(body.optString("tool_choice")), "tool_choice flattened");
            JSONArray messages = body.getJSONArray("messages");
            check("system".equals(messages.getJSONObject(1).optString("role")), "developer rewritten to system");
            JSONArray content = messages.getJSONObject(2).getJSONArray("content");
            check("https://cdn.example/fake.png".equals(content.getJSONObject(1).optJSONObject("image_url").optString("url")), "image url stripped");
            check(result.body.contains("hello") || result.body.contains("ok"), "client content aggregated: " + result.body);

            NanoHTTPD.Response models = g.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/models", "GET", "", "fixture-auth"));
            check(ResponsesGatewayOfflineTest.read(models.getData()).contains("comate/" + MODEL), "model catalog lists comate model");
        }
    }

    static void failure(int upstreamStatus, String upstreamBody, int expectedStatus, String expectedCode, String expectedType) throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream(
                (r, n) -> new VendorPolicyGatewayHttpTest.Reply(upstreamStatus, "application/json", upstreamBody));
             VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(config(provider()), up, false)) {
            VendorPolicyGatewayHttpTest.Result result = post(g, "/v1/chat/completions", chatBody());
            check(result.status == expectedStatus, "failure " + upstreamStatus + " -> " + result.status + " " + result.body);
            JSONObject error = new JSONObject(result.body).getJSONObject("error");
            check(expectedCode.equals(error.optString("code")) || error.optString("message").contains("限流"),
                    "failure code " + expectedCode + " got " + error);
            check(expectedType.equals(error.optString("type")), "failure type " + expectedType + " got " + error);
            check(!result.body.contains("synthetic-upstream-secret"), "upstream body never echoed");
            check(up.requests.size() >= 1, "failure reached upstream");
        }
    }

    static void management() throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream(
                (r, n) -> new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", VendorPolicyGatewayHttpTest.SSE));
             VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(config(provider()), up, false)) {
            JSONObject sync = new JSONObject(serve(g, "/api/auth/comate/sync-models", "GET", ""));
            check(sync.optBoolean("ok"), "sync ok " + sync);
            check(sync.optString("message").contains("没有远端模型目录"), "sync explains manual catalog " + sync);

            JSONObject addModel = new JSONObject(serve(g, "/api/auth/comate/add-model", "POST",
                    new JSONObject().put("text", "vendor/model-a//public\nvendor/model-b//public").toString()));
            check(addModel.optBoolean("ok"), "add-model ok " + addModel);
            check(addModel.optInt("count") >= 2, "add-model count " + addModel);

            JSONObject addAccount = new JSONObject(serve(g, "/api/auth/comate/add", "POST",
                    new JSONObject().put("provider", "comate").put("token", "bare-sid").toString()));
            check(addAccount.optBoolean("ok"), "account add ok " + addAccount);
            check("WPS Comate".equals(addAccount.optString("name")), "default account label " + addAccount);

            java.lang.reflect.Field live = GatewayServer.class.getDeclaredField("configJson");
            live.setAccessible(true);
            JSONObject saved = new JSONObject(((JSONObject) live.get(g.gateway)).toString());
            JSONArray accounts = providerAccounts(saved, "comate");
            check(accounts != null && accounts.length() == 2, "account persisted");
            boolean normalized = false;
            for (int i = 0; i < accounts.length(); i++) {
                if ("wps_sid=bare-sid".equals(accounts.optJSONObject(i).optString("token", ""))) normalized = true;
            }
            check(normalized, "bare sid normalized to cookie " + accounts);

            NanoHTTPD.Response models = g.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/models", "GET", "", "fixture-auth"));
            String list = ResponsesGatewayOfflineTest.read(models.getData());
            check(list.contains("comate/vendor/model-a//public"), "added model listed " + list);
        }
    }

    static NanoHTTPD.Response act(VendorPolicyGatewayHttpTest.Gateway g, String action, JSONObject payload) throws Exception {
        return g.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/api/auth/comate/models", "POST",
                payload.put("action", action).toString(), null));
    }

    static JSONObject actJson(VendorPolicyGatewayHttpTest.Gateway g, String action, JSONObject payload) throws Exception {
        return new JSONObject(ResponsesGatewayOfflineTest.read(act(g, action, payload).getData()));
    }

    static boolean containsModel(JSONArray models, String id) {
        for (int i = 0; models != null && i < models.length(); i++) if (id.equals(models.optString(i, ""))) return true;
        return false;
    }

    /** Comate 手工清单的改名 / 删除 / 整表替换 / 清空，含冲突与未命中的错误分支。 */
    static void modelEditing() throws Exception {
        try (VendorPolicyGatewayHttpTest.Upstream up = new VendorPolicyGatewayHttpTest.Upstream(
                (r, n) -> new VendorPolicyGatewayHttpTest.Reply(200, "text/event-stream", VendorPolicyGatewayHttpTest.SSE));
             VendorPolicyGatewayHttpTest.Gateway g = new VendorPolicyGatewayHttpTest.Gateway(config(provider()), up, false)) {
            JSONObject listed = actJson(g, "list", new JSONObject());
            check(listed.optBoolean("ok") && listed.optInt("count") == 1 && containsModel(listed.optJSONArray("models"), MODEL),
                    "list returns stored catalog " + listed);

            JSONObject added = actJson(g, "add", new JSONObject().put("text", "vendor/model-a//public\nvendor/model-b//public"));
            check(added.optInt("count") == 3, "action add appends two " + added);

            String renamedId = "41000207/deepseek/renamed//public";
            NanoHTTPD.Response renamedResp = act(g, "rename", new JSONObject().put("model", MODEL).put("to", renamedId));
            JSONObject renamed = new JSONObject(ResponsesGatewayOfflineTest.read(renamedResp.getData()));
            check(renamedResp.getStatus().getRequestStatus() == 200 && renamed.optBoolean("changed")
                    && containsModel(renamed.optJSONArray("models"), renamedId) && !containsModel(renamed.optJSONArray("models"), MODEL),
                    "rename replaces one id in place " + renamed);

            NanoHTTPD.Response clashResp = act(g, "rename", new JSONObject().put("model", renamedId).put("to", "vendor/model-b//public"));
            check(clashResp.getStatus().getRequestStatus() == 409, "rename to existing id must be 409");
            NanoHTTPD.Response absentResp = act(g, "rename", new JSONObject().put("model", "vendor/missing//public").put("to", "vendor/other//public"));
            check(absentResp.getStatus().getRequestStatus() == 404, "rename unknown id must be 404");
            NanoHTTPD.Response badIdResp = act(g, "rename", new JSONObject().put("model", renamedId).put("to", "bad id"));
            check(badIdResp.getStatus().getRequestStatus() == 400, "invalid id must be 400");

            JSONObject deleted = actJson(g, "delete", new JSONObject().put("model", "vendor/model-a//public"));
            check(deleted.optInt("count") == 2 && !containsModel(deleted.optJSONArray("models"), "vendor/model-a//public"),
                    "delete removes one " + deleted);
            NanoHTTPD.Response deleteAbsent = act(g, "delete", new JSONObject().put("model", "vendor/missing//public"));
            check(deleteAbsent.getStatus().getRequestStatus() == 404, "delete unknown id must be 404");

            JSONObject bulk = actJson(g, "delete", new JSONObject().put("models",
                    new JSONArray().put(renamedId).put("vendor/model-b//public")));
            check(bulk.optInt("count") == 0 && bulk.optInt("removed") == 2, "bulk delete " + bulk);

            JSONObject replaced = actJson(g, "replace", new JSONObject().put("models",
                    new JSONArray().put("vendor/only//public")));
            check(replaced.optInt("count") == 1 && containsModel(replaced.optJSONArray("models"), "vendor/only//public"),
                    "replace whole catalog " + replaced);
            NanoHTTPD.Response catalog = g.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/v1/models", "GET", "", "fixture-auth"));
            check(ResponsesGatewayOfflineTest.read(catalog.getData()).contains("comate/vendor/only//public"), "catalog follows replace");

            JSONObject cleared = actJson(g, "replace", new JSONObject().put("models", new JSONArray()));
            check(cleared.optInt("count") == 0 && cleared.optBoolean("changed"), "replace with empty clears " + cleared);
            java.lang.reflect.Field live = GatewayServer.class.getDeclaredField("configJson");
            live.setAccessible(true);
            JSONObject saved = new JSONObject(((JSONObject) live.get(g.gateway)).toString());
            JSONArray persisted = null;
            JSONArray providers = saved.optJSONArray("providers");
            for (int i = 0; providers != null && i < providers.length(); i++) {
                JSONObject p = providers.optJSONObject(i);
                if (p != null && "comate".equals(p.optString("id", ""))) persisted = p.optJSONArray("models");
            }
            check(persisted != null && persisted.length() == 0, "cleared catalog persisted");

            JSONObject refilled = new JSONObject(serve(g, "/api/auth/comate/sync-models", "POST",
                    new JSONObject().put("text", "vendor/again//public").toString()));
            check(refilled.optInt("count") == 1, "sync-models explicit text writes catalog " + refilled);
            JSONObject syncedEmpty = new JSONObject(serve(g, "/api/auth/comate/sync-models", "POST",
                    new JSONObject().put("models", new JSONArray()).toString()));
            check(syncedEmpty.optInt("count") == 0, "sync-models explicit empty clears " + syncedEmpty);
            JSONObject query = new JSONObject(serve(g, "/api/auth/comate/sync-models", "GET", ""));
            check(query.optString("message").contains("没有远端模型目录") && query.optInt("count") == 0,
                    "sync-models without payload stays a query " + query);
        }
    }

    static JSONArray providerAccounts(JSONObject config, String id) {
        JSONArray providers = config.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p != null && id.equals(p.optString("id", ""))) return p.optJSONArray("accounts");
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        UsageLedger.init(Files.createTempDirectory("comate-gateway-ledger-").toFile());
        chat();
        failure(402, "{\"error\":{\"message\":\"synthetic-upstream-secret 积分不足\"}}", 402, "hard_credit", "insufficient_quota");
        failure(401, "{\"error\":{\"message\":\"Offline user session not found synthetic-upstream-secret\"}}", 401, "session_dead", "authentication_error");
        failure(429, "{\"error\":{\"message\":\"synthetic-upstream-secret rate\"}}", 429, "soft_rate", "rate_limit_error");
        failure(400, "{\"error\":{\"message\":\"synthetic-upstream-secret bad request\"}}", 400, "client", "invalid_request_error");
        management();
        modelEditing();
        System.out.println("ComateGatewayHttpTest OK");
    }
}
