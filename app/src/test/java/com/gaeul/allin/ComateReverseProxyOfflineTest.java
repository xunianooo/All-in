package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

/**
 * WPS Comate 反代纯逻辑离线测试：Cookie 归一、请求体整理、图片整形、标题预算、
 * 失败分类与模型清单解析。全部为合成输入，无网络。
 */
public final class ComateReverseProxyOfflineTest {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    static void cookie() {
        check("wps_sid=bare-value".equals(ComateUpstream.normalizeCookie("bare-value")), "bare value gains wps_sid");
        check("wps_sid=abc".equals(ComateUpstream.normalizeCookie("  wps_sid=abc  ")), "explicit pair kept");
        check("a=b; wps_sid=abc".equals(ComateUpstream.normalizeCookie("Cookie: a=b; wps_sid=abc")), "Cookie prefix stripped");
        check("a=b; wps_sid=abc".equals(ComateUpstream.normalizeCookie("a=b; wps_sid=abc")), "full cookie kept");
        boolean rejected = false;
        try { ComateUpstream.normalizeCookie("bad\nvalue"); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "control characters rejected");
        rejected = false;
        try { ComateUpstream.normalizeCookie("   "); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "blank cookie rejected");
        check(ComateUpstream.describeCookie("a=b; wps_sid=c").contains("2"), "cookie summary counts names only");
        check(!ComateUpstream.describeCookie("a=b; wps_sid=c").contains("=c"), "cookie summary never echoes values");
    }

    static JSONObject chatPayload() {
        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", "Create a concise title for this conversation."))
                .put(new JSONObject().put("role", "developer").put("content", "synthetic instructions"))
                .put(new JSONObject().put("role", "user").put("content", "hello"));
        JSONArray tools = new JSONArray().put(new JSONObject().put("type", "function")
                .put("function", new JSONObject().put("name", "lookup").put("parameters", new JSONObject().put("type", "object"))));
        return new JSONObject().put("model", "41000207/deepseek/deepseek-v4-flash//public")
                .put("stream", false).put("max_tokens", 64)
                .put("messages", messages).put("tools", tools)
                .put("tool_choice", new JSONObject().put("type", "function")
                        .put("function", new JSONObject().put("name", "lookup")));
    }

    static void chatBody() {
        JSONObject source = chatPayload();
        String before = source.toString();
        ComateUpstream.Prepared prepared = ComateUpstream.prepareChat(source, true);
        check(before.equals(source.toString()), "input payload unchanged");
        JSONObject out = prepared.payload;
        check(out.getBoolean("stream"), "stream forced");
        JSONArray messages = out.getJSONArray("messages");
        check("system".equals(messages.getJSONObject(1).getString("role")), "developer rewritten to system");
        check("lookup".equals(out.getString("tool_choice")), "function tool_choice flattened to name");
        check(out.getInt("max_tokens") == ComateUpstream.TITLE_MAX_TOKENS, "title budget raised");
        // 非标题请求不动预算
        JSONObject normal = chatPayload();
        normal.getJSONArray("messages").getJSONObject(0).put("content", "You are a coding agent.");
        normal.put("max_tokens", 64);
        check(ComateUpstream.prepareChat(normal, true).payload.getInt("max_tokens") == 64, "normal request keeps budget");
        // Guard 开启时不改预算
        JSONObject guarded = chatPayload();
        check(ComateUpstream.prepareChat(guarded, false).payload.getInt("max_tokens") == 64, "guard budget wins");
        // tool_choice: none 去掉工具；auto/required 保留字符串
        JSONObject none = new JSONObject().put("tool_choice", new JSONObject().put("type", "none"))
                .put("tools", new JSONArray().put(new JSONObject().put("type", "function")));
        ComateUpstream.normalizeToolChoice(none);
        check(!none.has("tool_choice") && !none.has("tools"), "none drops tools");
        JSONObject required = new JSONObject().put("tool_choice", new JSONObject().put("type", "required"));
        ComateUpstream.normalizeToolChoice(required);
        check("required".equals(required.getString("tool_choice")), "required kept as string");
        JSONObject unknown = new JSONObject().put("tool_choice", new JSONObject().put("type", "something-else"));
        ComateUpstream.normalizeToolChoice(unknown);
        check(!unknown.has("tool_choice"), "unknown tool_choice removed");
        JSONObject stringNone = new JSONObject().put("tool_choice", "none").put("functions", new JSONArray());
        ComateUpstream.normalizeToolChoice(stringNone);
        check(!stringNone.has("tool_choice") && !stringNone.has("functions"), "string none drops functions");
    }

    static void images() {
        JSONArray messages = new JSONArray().put(new JSONObject().put("role", "user").put("content", new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", "look"))
                .put(new JSONObject().put("type", "image_url").put("image_url", "https://cdn.example/plain.png"))
                .put(new JSONObject().put("type", "image_url").put("image_url", "data:image/png;base64,https://cdn.example/fake.png"))
                .put(new JSONObject().put("type", "image_url").put("image_url", new JSONObject().put("url", "data:image/svg+xml;base64,AAAA")))
                .put(new JSONObject().put("type", "input_image").put("image_url", "data:image/png;base64,AQIDBA=="))
                .put(new JSONObject().put("type", "image_url").put("image_url", "   "))));
        JSONObject payload = new JSONObject().put("messages", messages);
        ComateUpstream.ImageStats stats = new ComateUpstream.ImageStats();
        ComateUpstream.sanitizeImages(payload.getJSONArray("messages"), stats);
        JSONArray parts = payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content");
        check("https://cdn.example/plain.png".equals(parts.getJSONObject(1).getJSONObject("image_url").getString("url")), "string image_url becomes object");
        check("https://cdn.example/fake.png".equals(parts.getJSONObject(2).getJSONObject("image_url").getString("url")), "fake base64 prefix stripped");
        check("text".equals(parts.getJSONObject(3).getString("type")), "unsupported mime replaced with text");
        check("image_url".equals(parts.getJSONObject(4).getString("type"))
                && "data:image/png;base64,AQIDBA==".equals(parts.getJSONObject(4).getJSONObject("image_url").getString("url")), "input_image converted");
        check("text".equals(parts.getJSONObject(5).getString("type")), "empty source replaced with text");
        check(stats.seen == 5 && stats.dropped == 2 && stats.stripped == 1, "image stats " + stats.toJson());
    }

    static void errors() {
        ComateUpstream.Failure credit = ComateUpstream.classify(402, "");
        check("hard_credit".equals(credit.kind) && credit.status == 402, "402 is hard credit");
        check("hard_credit".equals(ComateUpstream.classify(200, "{\"message\":\"积分不足\"}").kind), "chinese credit marker");
        ComateUpstream.Failure dead = ComateUpstream.classify(400, "{\"msg\":\"Offline user session not found\"}");
        check("session_dead".equals(dead.kind) && dead.status == 401, "session death maps to 401");
        check("authentication_error".equals(dead.type), "session death type");
        check("soft_rate".equals(ComateUpstream.classify(429, "").kind), "429 rate");
        check("not_found".equals(ComateUpstream.classify(404, "").kind), "404 not found");
        check("server".equals(ComateUpstream.classify(503, "").kind), "5xx server");
        check("client".equals(ComateUpstream.classify(400, "{\"error\":\"bad\"}").kind), "4xx client");
        JSONObject body = ComateUpstream.errorJson(dead);
        check(!body.toString().contains("Offline user session"), "upstream text not echoed");
        check(body.getJSONObject("error").optInt("upstream_status") == 400, "upstream status preserved");
    }

    static void models() {
        JSONArray parsed = ComateUpstream.parseModels("a/b//public\nc/d//public, a/b//public; e/f//public");
        check(parsed.length() == 3, "models deduped: " + parsed);
        boolean rejected = false;
        try { ComateUpstream.parseModels("bad id"); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "whitespace inside id rejected");
        rejected = false;
        try { ComateUpstream.parseModels("/leading-slash"); } catch (IllegalArgumentException e) { rejected = true; }
        check(rejected, "leading slash rejected");
        check("WPS Comate".equals(ComateUpstream.accountLabel("免Key账号", "wps_sid=x")), "default label replaced");
        check("My Account".equals(ComateUpstream.accountLabel(" My Account ", "wps_sid=x")), "custom label kept");
        check(ComateUpstream.messageText(new JSONArray().put(new JSONObject().put("type", "text").put("text", "abc"))).equals("abc"), "content parts text");
    }

    public static void main(String[] args) {
        cookie();
        chatBody();
        images();
        errors();
        models();
        System.out.println("ComateReverseProxyOfflineTest OK");
    }
}
