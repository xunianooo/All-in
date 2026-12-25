package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

/** One WorkBuddy Chat reply. Match only a complete reasoning prefix, never tool arguments. */
final class WorkBuddyEcho {
    private static final int MAX = 65536;
    private final StringBuilder reasoning = new StringBuilder();
    private final StringBuilder pending = new StringBuilder();
    private String target;
    private boolean pass, stripped;
    private int matched;

    private String push(String s) {
        if (pass || s.isEmpty()) return s;
        if (target == null) {
            target = reasoning.toString().trim();
            if (target.length() < 16) { pass = true; return s; }
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (pending.length() >= MAX) return finish() + s.substring(i);
            pending.append(c);
            if (matched == 0 && Character.isWhitespace(c)) continue;
            if (c != target.charAt(matched)) return finish() + s.substring(i + 1);
            if (++matched == target.length()) {
                stripped = true;
                pending.setLength(0);
                matched = 0;
            }
        }
        return "";
    }

    private String finish() {
        pass = true;
        String text = pending.toString();
        pending.setLength(0);
        if (!stripped) return text;
        int i = 0;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        return text.substring(i);
    }

    boolean apply(JSONObject chunk) {
        if (pass) return false;
        JSONArray choices = chunk.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return false;
        if (choices.length() != 1) { if (pending.length()==0) pass=true; return false; }
        JSONObject c = choices.optJSONObject(0);
        if (c == null || c.optInt("index",0)!=0) return false;
        JSONObject d = c.optJSONObject("delta");
        boolean whole = d == null && c.optJSONObject("message") != null;
        if (whole) d = c.optJSONObject("message");
        if (d == null) return false;
        if (target == null) {
            String r = d.opt("reasoning_content") instanceof String ? d.optString("reasoning_content") : "";
            if (r.isEmpty() && d.opt("reasoning") instanceof String) r = d.optString("reasoning");
            if (r.length() > MAX - reasoning.length()) { pass=true; return false; }
            reasoning.append(r);
        }
        String old = d.opt("content") instanceof String ? d.getString("content") : "";
        String out = push(old);
        JSONArray tools = d.optJSONArray("tool_calls");
        if (whole || !c.isNull("finish_reason") || (tools!=null && tools.length()>0) || d.has("function_call"))
            out += finish();
        if (old.equals(out)) return false;
        d.put("content",out);
        return true;
    }

    String tail() {
        String left = finish();
        if (left.isEmpty()) return "";
        JSONObject c = new JSONObject().put("index",0).put("finish_reason",JSONObject.NULL)
                .put("delta",new JSONObject().put("content",left));
        return "data: "+new JSONObject().put("object","chat.completion.chunk")
                .put("choices",new JSONArray().put(c))+"\n\n";
    }
}
