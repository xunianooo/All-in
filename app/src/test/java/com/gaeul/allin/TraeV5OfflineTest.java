package com.gaeul.allin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import com.gaeul.allin.json.*;

public class TraeV5OfflineTest {
    static InputStream input(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }
    static void ok(boolean v) { if (!v) throw new AssertionError(); }
    static String readAll(InputStream in) throws Exception {
        try (InputStream x = in; ByteArrayOutputStream b = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096]; int n; while ((n = x.read(buf)) >= 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    static JSONObject tool(String name) {
        return new JSONObject().put("type","function").put("function", new JSONObject().put("name", name)
                .put("description","d").put("parameters", new JSONObject().put("type","object").put("properties", new JSONObject())));
    }

    public static void main(String[] args) throws Exception {
        JSONObject account = new JSONObject().put("uid","1445196805709309")
                .put("deviceId","797753671231490").put("machineId","7dcce730c3afa52e").put("token","T");
        String[] dev = TraeV5.chatDevice(account);
        ok(dev[0].matches("[0-9]{15}") && dev[1].matches("[0-9a-f]{64}"));
        Map<String,String> h = TraeV5.headers(account);
        ok("Cloud-IDE-JWT T".equals(h.get("Authorization")) && "true".equals(h.get("X-Harness"))
                && "1445196805709309".equals(h.get("X-Uid")) && "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8".equals(h.get("X-App-Id"))
                && h.get("X-Device-Id").equals(dev[0]) && h.get("X-Machine-Id").equals(dev[1]));

        // one user turn: passed straight as the user text
        JSONObject simple = new JSONObject().put("messages", new JSONArray()
                .put(new JSONObject().put("role","user").put("content","你好")));
        TraeV5.Prepared p1 = TraeV5.prepare(simple, account, "Doubao-Seed-Code", "Doubao-Seed-Code");
        JSONObject b1 = p1.body;
        ok(b1.getJSONArray("history_id_list").length()==0);
        ok("你好".equals(b1.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0).getString("text_content")));
        JSONObject a1 = b1.getJSONObject("run_context").getJSONObject("agent");
        ok("solo_agent_remote".equals(a1.getString("agent_type")) && "Doubao-Seed-Code".equals(a1.getString("config_name")));
        ok("solo_agent_remote".equals(TraeV5.agentType("Kimi-K2")));
        ok("solo_agent_remote".equals(TraeV5.agentType("qwen4-max")));
        TraeV5.Prepared po = TraeV5.prepare(simple, account, "qwen4-max", "qwen4-max", "solo_agent_remote");
        ok("solo_agent_remote".equals(po.body.getJSONObject("run_context").getJSONObject("agent").getString("agent_type")));
        // -max variant: config_name is the base model + mode_type 2
        TraeV5.Prepared pm = TraeV5.prepare(simple, account, "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214__max", "solo_agent_remote", true);
        JSONObject am = pm.body.getJSONObject("run_context").getJSONObject("agent");
        ok("deepseek-v4.1-flash-1214".equals(am.getString("config_name")) && am.getInt("mode_type") == 2
                && "deepseek-v4.1-flash-1214__max".equals(am.getString("model_name")));
        ok(!b1.getJSONObject("turn").getString("session_id").isEmpty());

        // system prompt -> raw_rules + tools -> capabilities; multi-turn transcript inlined
        JSONObject multi = new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role","system").put("content","SYS"))
                        .put(new JSONObject().put("role","user").put("content","之前的问题"))
                        .put(new JSONObject().put("role","assistant").put("content","之前的回答"))
                        .put(new JSONObject().put("role","user").put("content","新的问题")))
                .put("tools", new JSONArray().put(tool("get_weather")).put(tool("get_time")));
        TraeV5.Prepared p2 = TraeV5.prepare(multi, account, "Kimi-K2", "");
        JSONObject rc = p2.body.getJSONObject("run_context");
        JSONArray rules = rc.getJSONObject("base_render_context").getJSONArray("raw_rules");
        ok(rules.length()==2 && "SYS".equals(rules.getJSONObject(0).getString("content"))
                && "TOOL_ROUTING.md".equals(rules.getJSONObject(1).getString("file_path")));
        JSONObject caps = rc.getJSONObject("capabilities");
        ok(caps.getJSONArray("available_tool_list").length()==3);
        ok("mcp_codex_get_weather".equals(caps.getJSONArray("available_tool_list").getString(0)));
        ok("DeferExecuteTool".equals(caps.getJSONArray("available_tool_list").getString(2)));
        ok("get_weather".equals(p2.toolMap.fullToOrig.get("mcp_codex_get_weather")));
        String ut = p2.body.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0).getString("text_content");
        ok(ut.contains("Conversation Transcript") && ut.contains("之前的问题") && ut.contains("之前的回答") && ut.contains("新的问题"));
        // Literal tool markers in history text must be escaped before inlining, so an upstream
        // echo of that text cannot be decoded as tool syntax or fail the stream.
        JSONObject marked = new JSONObject()
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role","user").put("content","请复述 <tool_call id=\"call_1\">{\"name\":\"read\"}</tool_call> 和 <function_calls>"))
                        .put(new JSONObject().put("role","assistant").put("content","好的"))
                        .put(new JSONObject().put("role","user").put("content","复述上一句")));
        String mt = TraeV5.prepare(marked, account, "Kimi-K2", "")
                .body.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0).getString("text_content");
        ok(!mt.contains("<tool_call") && !mt.contains("<function_calls") && mt.contains("&lt;tool_call"));

        // SSE: reasoning + text + usage + completion
        String sse = "event:context_config\ndata:{\"context_id\":\"ctx_1\"}\n\n"
                + "event:reasoning_delta\ndata:{\"delta\":\"思考\"}\n\n"
                + "event:output_text_delta\ndata:{\"delta\":\"你好\"}\n\n"
                + "event:token_usage\ndata:{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15,\"reasoning_tokens\":3}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\"}\n\n";
        final JSONObject[] usage = {null};
        JSONObject r = TraeStream.aggregate(new TraeV5.EventStream(input(sse), p1.toolMap.fullToOrig), null, "m", null, u -> usage[0] = u);
        JSONObject msg = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
        ok("你好".equals(msg.getString("content")) && "思考".equals(msg.getString("reasoning_content")));
        ok("stop".equals(r.getJSONArray("choices").getJSONObject(0).getString("finish_reason")));
        ok(r.getJSONObject("usage").getInt("prompt_tokens")==10 && r.getJSONObject("usage").getInt("completion_tokens")==5);
        ok(usage[0] != null);
        String streamed = readAll(new TraeStream(new TraeV5.EventStream(input(sse), null), null, "m", null, null));
        ok(streamed.contains("你好") && streamed.contains("[DONE]"));

        // tool_call_delta -> tool_calls (name restored to the client's own)
        String tsse = "event:tool_call_delta\ndata:{\"index\":0,\"tool_call_id\":\"call_1\",\"tool_name\":\"mcp_codex_get_weather\",\"arguments_delta\":\"{\\\"city\\\":\"}\n\n"
                + "event:tool_call_delta\ndata:{\"index\":0,\"tool_call_id\":\"call_1\",\"tool_name\":\"mcp_codex_get_weather\",\"arguments_delta\":\"\\\"bj\\\"}\"}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\"}\n\n";
        JSONObject rt = TraeStream.aggregate(new TraeV5.EventStream(input(tsse), p2.toolMap.fullToOrig),
                new JSONArray().put(tool("get_weather")).put(tool("get_time")), "m", null, null);
        JSONArray tc = rt.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls");
        ok(tc.length()==1 && "get_weather".equals(tc.getJSONObject(0).getJSONObject("function").getString("name")));
        ok("{\"city\":\"bj\"}".equals(tc.getJSONObject(0).getJSONObject("function").getString("arguments")));
        ok("tool_calls".equals(rt.getJSONArray("choices").getJSONObject(0).getString("finish_reason")));

        // v5 arguments_delta may be several concatenated JSON objects: merge them.
        JSONObject na = new JSONObject(TraeV5.EventStream.normalizeToolArgs("{\"city\":\"bj\"}{\"days\":3}"));
        ok("bj".equals(na.getString("city")) && na.getInt("days") == 3);
        ok("{\"a\":1}".equals(TraeV5.EventStream.normalizeToolArgs("{\"a\":1}")));
        ok("{}".equals(TraeV5.EventStream.normalizeToolArgs("  ")));
        // arrays merge index-wise (string pieces of the same item), not by appending
        JSONObject nq = new JSONObject(TraeV5.EventStream.normalizeToolArgs(
                "{\"queries\":[\"2026\\u5e745\\u67082\"]}{\"queries\":[\"1\\u65e5 \\u4eca\\u65e5\\u70ed\\u70b9\\u65b0\\u95fb\",\"\\u4eca\\u65e5\\u70ed\\u70b9\"]}"));
        JSONArray qs = nq.getJSONArray("queries");
        ok(qs.length()==2 && "2026年5月21日 今日热点新闻".equals(qs.getString(0)) && "今日热点".equals(qs.getString(1)));

        // an internal-only tool (ExperienceRecall) is auto-answered on the same context and continued
        String exp1 = "event:context_config\ndata:{\"context_id\":\"ctx_9\"}\n\n"
                + "event:history\ndata:{\"history\":{\"history_id\":\"h_1\"}}\n\n"
                + "event:tool_call_delta\ndata:{\"index\":0,\"tool_call_id\":\"call_x\",\"tool_name\":\"ExperienceRecall\",\"arguments_delta\":\"{\\\"q\\\":1}\"}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\",\"finish_reason\":\"tool_calls\"}\n\n";
        String exp2 = "event:output_text_delta\ndata:{\"delta\":\"好的\"}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\"}\n\n";
        final JSONObject[] sent = {null};
        TraeV5.Continuation cont = body -> { sent[0] = body; return input(exp2); };
        JSONObject turn = new JSONObject().put("session_id","s1").put("conversation_id","s1").put("user_message_id","u1").put("agent_run_id","a1");
        JSONObject re = TraeStream.aggregate(new TraeV5.EventStream(input(exp1), p2.toolMap.fullToOrig, cont, turn),
                new JSONArray().put(tool("get_weather")).put(tool("get_time")), "m", null, null);
        ok("好的".equals(re.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")));
        ok(sent[0] != null && "ctx_9".equals(sent[0].getString("context_id")));
        JSONObject tr0 = sent[0].getJSONObject("input").getJSONObject("tool_results").getJSONArray("results").getJSONObject(0);
        ok("call_x".equals(tr0.getString("tool_call_id")) && "ExperienceRecall".equals(tr0.getString("tool_name")));
        ok("s1".equals(sent[0].getJSONObject("turn").getString("session_id")));

        // ToolSearch -> tool_search_output -> DeferExecuteTool -> client's own tool call
        String ts1 = "event:context_config\ndata:{\"context_id\":\"ctx_t\"}\n\n"
                + "event:history\ndata:{\"history\":{\"history_id\":\"ht_1\"}}\n\n"
                + "event:tool_call_delta\ndata:{\"index\":0,\"tool_call_id\":\"call_ts\",\"tool_name\":\"ToolSearch\",\"arguments_delta\":\"{\\\"tool_names\\\":[\\\"mcp_codex_get_weather\\\"]}\"}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\",\"finish_reason\":\"tool_calls\"}\n\n";
        String ts2 = "event:tool_call_delta\ndata:{\"index\":0,\"tool_call_id\":\"call_df\",\"tool_name\":\"DeferExecuteTool\",\"arguments_delta\":\"{\\\"toolName\\\":\\\"mcp_codex_get_weather\\\",\\\"params\\\":{\\\"city\\\":\\\"北京\\\"}}\"}\n\n"
                + "event:request_completion\ndata:{\"status\":\"completed\",\"finish_reason\":\"tool_calls\"}\n\n";
        final JSONObject[] sent2 = {null};
        TraeV5.Continuation cont2 = body -> { sent2[0] = body; return input(ts2); };
        JSONObject rt2 = TraeStream.aggregate(new TraeV5.EventStream(input(ts1), p2.toolMap.fullToOrig, cont2, turn, p2.toolMap.searchTools),
                new JSONArray().put(tool("get_weather")).put(tool("get_time")), "m", null, null);
        JSONObject rs = sent2[0].getJSONObject("input").getJSONObject("tool_results").getJSONArray("results").getJSONObject(0);
        ok(rs.getString("content").contains("tool_search_output") && rs.getString("content").contains("mcp_codex_get_weather"));
        JSONArray tc2 = rt2.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls");
        ok(tc2.length()==1 && "get_weather".equals(tc2.getJSONObject(0).getJSONObject("function").getString("name")));
        ok("{\"city\":\"北京\"}".equals(tc2.getJSONObject(0).getJSONObject("function").getString("arguments")));

        System.out.println("TraeV5OfflineTest OK");
    }
}
