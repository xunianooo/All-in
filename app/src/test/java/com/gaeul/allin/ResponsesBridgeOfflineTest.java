package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class ResponsesBridgeOfflineTest {
    static void check(boolean value, String why) { if (!value) throw new AssertionError(why); }
    static void rejects(String json, String part) throws Exception {
        try { ResponsesBridge.toChat(new JSONObject(json)); throw new AssertionError("accepted " + part); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().contains(part), expected.getMessage()); }
    }
    private static final class StreamEvents implements ResponsesBridge.StreamObserver {
        final List<String> events = new ArrayList<>();
        boolean terminal;
        String failure;
        String lastEvent;

        @Override public void onEvent(String type, JSONObject event) {
            events.add(type + (event == null ? " (metadata)" : ""));
        }
        @Override public void onTerminal(boolean seen, String type) {
            terminal = seen;
            lastEvent = type;
        }
        @Override public void onFailure(String reason, String type, Throwable cause, String rawError) {
            failure = reason;
            check(type.equals(lastEvent), "failure and terminal event attribution differ");
        }
    }

    private static String convertResponsesStream(String wire, StreamEvents observer) throws Exception {
        int[] closes = {0};
        InputStream upstream = new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)) {
            @Override public void close() { closes[0]++; }
        };
        long budget = BoundedSseReader.activeBytes();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream stream = ResponsesBridge.responsesStreamToChat(upstream, "m", observer)) {
            byte[] buffer = new byte[7];
            int count;
            while ((count = stream.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        check(closes[0] == 1, "bridge did not close its upstream exactly once");
        check(BoundedSseReader.activeBytes() == budget, "bridge did not release its framing budget");
        return output.toString("UTF-8");
    }

    private static void responsesEventFraming() throws Exception {
        String delta = "data:{\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n";
        String complete = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n";
        StreamEvents success = new StreamEvents();
        String chat = convertResponsesStream(": keepalive\r\n\r\n"
                + "data: {\"type\":\"response.output_text.delta\",\r\n"
                + ": comment between data fields\r\n"
                + "event: response.output_text.delta\r\n"
                + "id: 1\r\n"
                + "data:\"delta\":\"hi\"}\r\n\r\n"
                + "event: response.completed\n" + complete + "\n"
                + "data:[DONE]\n\n", success);
        check(chat.contains("\"content\":\"hi\"") && chat.contains("\"finish_reason\":\"stop\"")
                && chat.endsWith("data: [DONE]\n\n") && chat.indexOf("[DONE]") == chat.lastIndexOf("[DONE]")
                && !chat.contains("\"error\""), "multiline Responses stream conversion: " + chat);
        check(success.events.equals(Arrays.asList("response.output_text.delta (metadata)", "response.output_text.delta",
                "response.completed (metadata)", "response.completed")), "event observer order: " + success.events);
        check(success.terminal && success.failure == null, "completed frame did not report success");

        String[] endings = {"", ": keepalive\n", "event: response.completed\n" + complete, "data: [DONE]\n\n"};
        for (String ending : endings) {
            StreamEvents premature = new StreamEvents();
            chat = convertResponsesStream(delta + ending, premature);
            String lastEvent = ending.contains("[DONE]") ? "[DONE]" : "response.output_text.delta";
            check(!premature.terminal && "premature_eof".equals(premature.failure) && lastEvent.equals(premature.lastEvent),
                    "premature EOF attribution: " + premature.failure + ", " + premature.lastEvent);
            check(chat.contains("\"content\":\"hi\"") && chat.contains("Responses stream ended before completion")
                    && !chat.contains("[DONE]"), "premature stream ending: " + chat);
        }
    }

    public static void main(String[] args) throws Exception {
        responsesEventFraming();
        JSONObject request = new JSONObject("{\"model\":\"p/m\",\"instructions\":\"rules\",\"input\":[{\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"look\"},{\"type\":\"input_image\",\"image_url\":\"data:image/png;base64,eA==\",\"detail\":\"high\"}]},{\"type\":\"function_call\",\"call_id\":\"c1\",\"name\":\"f\",\"arguments\":\"{}\"},{\"type\":\"function_call_output\",\"call_id\":\"c1\",\"output\":\"ok\"}],\"tools\":[{\"type\":\"function\",\"name\":\"f\",\"parameters\":{\"type\":\"object\"}}],\"tool_choice\":{\"type\":\"function\",\"name\":\"f\"},\"max_output_tokens\":33,\"reasoning\":{\"effort\":\"high\"}}");
        JSONObject chat = ResponsesBridge.toChat(request);
        JSONArray messages = chat.getJSONArray("messages");
        check(messages.length() == 4 && messages.getJSONObject(0).getString("content").equals("rules"), "instructions");
        check(messages.getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("detail").equals("high"), "image detail");
        check(messages.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).getString("id").equals("c1"), "call id");
        check(messages.getJSONObject(3).getString("tool_call_id").equals("c1"), "tool result id");
        check(chat.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name").equals("f"), "tool schema");
        check(chat.getInt("max_tokens") == 33 && chat.getString("reasoning_effort").equals("high"), "parameters");
        rejects("{\"input\":\"x\",\"previous_response_id\":\"r\"}", "previous_response_id");
        rejects("{\"input\":\"x\",\"store\":true}", "store=true");
        rejects("{\"input\":[{\"type\":\"web_search_call\"}]}", "web_search_call");
        rejects("{\"input\":[{\"role\":\"user\",\"content\":[{\"type\":\"input_image\",\"file_id\":\"x\"}]}]}", "file_id");
        JSONObject reply = new JSONObject("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"refusal\":\"no\"},\"finish_reason\":\"stop\"}]}");
        JSONObject converted = ResponsesBridge.chatResponseToResponses(reply,"m");
        check(converted.getJSONArray("output").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("refusal").equals("no"), "refusal json");
        check(ResponsesBridge.responsesResponseToChat(converted,"m").getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("refusal").equals("no"), "refusal roundtrip");
        String stream="data: {\"choices\":[{\"delta\":{\"refusal\":\"no\"},\"finish_reason\":null}]}\n\ndata: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        java.io.InputStream is=ResponsesBridge.chatStreamToResponses(new java.io.ByteArrayInputStream(stream.getBytes("UTF-8")),"m");
        java.io.ByteArrayOutputStream buf=new java.io.ByteArrayOutputStream(); int b; while((b=is.read())!=-1)buf.write(b);
        String events=buf.toString("UTF-8");
        check(events.contains("response.refusal.delta") && events.contains("response.refusal.done") && events.contains("response.completed"), "refusal SSE lifecycle");
        System.out.println("ResponsesBridgeOfflineTest OK");
    }
}
