package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Adapts the CatPaw plugin's text-only JSON tool protocol to OpenAI tool calls.
 * This is a textual convention: CatPaw does not execute or acknowledge tools natively, so the bridge can only
 * recognize a whole JSON reply and validate the schema subset it understands. A valid envelope does not prove
 * that a tool ran. A new reply's calls are checked against the declared type and required keys (including nested
 * object/array values); keywords such as enum, format, pattern, numeric bounds, and conditional schemas are
 * outside this validator. A past call in the history is only rendered as prompt text and is not schema-checked.
 * Tool extraction requires the npm reader's [DONE] terminal; legacy text EOF fallback remains available
 * when tools are disabled. A complete-looking cumulative JSON snapshot is not a confirmed turn.
 */
public final class CatPawToolBridge {
    private CatPawToolBridge() {}

    private static final class Choice {
        String mode = "auto";
        String name;
    }

    private static Choice choice(Object value) {
        Choice c = new Choice();
        if (value == null || value == JSONObject.NULL) return c;
        if (value instanceof String) {
            String s = (String) value;
            if ("none".equals(s) || "auto".equals(s) || "required".equals(s) || "any".equals(s)) c.mode = s;
            else { c.mode = "named"; c.name = s; }
        } else if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            c.mode = o.optString("type", "auto");
            if ("tool".equals(c.mode) || "function".equals(c.mode)) {
                JSONObject f = o.optJSONObject("function");
                c.name = f == null ? o.optString("name", "") : f.optString("name", "");
                c.mode = "named";
            }
        } else throw new IllegalArgumentException("invalid tool_choice");
        if ("any".equals(c.mode)) c.mode = "required";
        if (!"auto".equals(c.mode) && !"none".equals(c.mode)
                && !"required".equals(c.mode) && !"named".equals(c.mode))
            throw new IllegalArgumentException("invalid tool_choice");
        if ("named".equals(c.mode) && (c.name == null || c.name.trim().isEmpty()))
            throw new IllegalArgumentException("missing tool name");
        return c;
    }

    private static JSONObject functionOf(JSONObject tool) {
        JSONObject function = tool.optJSONObject("function");
        return function == null ? tool : function;
    }

    private static String nameOf(JSONObject tool) { return functionOf(tool).optString("name", ""); }

    private static JSONObject schemaOf(JSONObject tool) {
        JSONObject function = functionOf(tool);
        JSONObject schema = function.optJSONObject("parameters");
        if (schema == null) schema = tool.optJSONObject("input_schema");
        if (schema == null) schema = tool.optJSONObject("parameters");
        return schema == null ? new JSONObject() : schema;
    }

    private static Map<String, JSONObject> declarations(JSONArray tools) {
        Map<String, JSONObject> known = new HashMap<>();
        if (tools == null) return known;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.optJSONObject(i);
            if (tool == null || (tool.has("type") && !"function".equals(tool.optString("type"))))
                throw new IllegalArgumentException("invalid tool declaration");
            String name = nameOf(tool);
            if (name.trim().isEmpty() || known.put(name.toLowerCase(Locale.ROOT), tool) != null)
                throw new IllegalArgumentException("invalid or duplicate tool name");
            validateSchemaDefinition(schemaOf(tool), 0);
        }
        return known;
    }

    private static Choice validate(JSONArray tools, Object rawChoice) {
        Choice c = choice(rawChoice);
        Map<String, JSONObject> known = declarations(tools);
        if (("required".equals(c.mode) || "named".equals(c.mode)) && known.isEmpty())
            throw new IllegalArgumentException("tool choice requires tools");
        if ("named".equals(c.mode)) {
            JSONObject declaration = known.get(c.name.toLowerCase(Locale.ROOT));
            if (declaration == null) throw new IllegalArgumentException("unknown forced tool");
            c.name = nameOf(declaration);
        }
        return c;
    }

    /** Reject schema constructs whose declared type/required constraints cannot be checked here. */
    private static void validateSchemaDefinition(JSONObject schema, int depth) {
        if (depth > 32) throw new IllegalArgumentException("tool schema too deep");
        Object type = schema.opt("type");
        if (type != null && type != JSONObject.NULL) {
            if (type instanceof String) validateTypeName((String) type);
            else if (type instanceof JSONArray) {
                JSONArray types = (JSONArray) type;
                if (types.length() == 0) throw new IllegalArgumentException("empty schema type");
                for (int i = 0; i < types.length(); i++) {
                    Object item = types.opt(i);
                    if (!(item instanceof String)) throw new IllegalArgumentException("invalid schema type");
                    validateTypeName((String) item);
                }
            } else throw new IllegalArgumentException("invalid schema type");
        }
        Object requiredValue = schema.opt("required");
        if (requiredValue != null && requiredValue != JSONObject.NULL) {
            if (!(requiredValue instanceof JSONArray)) throw new IllegalArgumentException("invalid schema required");
            Set<String> required = new HashSet<>();
            JSONArray list = (JSONArray) requiredValue;
            for (int i = 0; i < list.length(); i++) {
                Object item = list.opt(i);
                if (!(item instanceof String) || !required.add((String) item))
                    throw new IllegalArgumentException("invalid schema required");
            }
        }
        Object propertiesValue = schema.opt("properties");
        if (propertiesValue != null && propertiesValue != JSONObject.NULL) {
            if (!(propertiesValue instanceof JSONObject)) throw new IllegalArgumentException("invalid schema properties");
            JSONObject properties = (JSONObject) propertiesValue;
            Iterator<String> keys = properties.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject child = properties.optJSONObject(key);
                if (child == null) throw new IllegalArgumentException("invalid property schema");
                validateSchemaDefinition(child, depth + 1);
            }
        }
        Object itemsValue = schema.opt("items");
        if (itemsValue != null && itemsValue != JSONObject.NULL) {
            if (!(itemsValue instanceof JSONObject)) throw new IllegalArgumentException("invalid schema items");
            validateSchemaDefinition((JSONObject) itemsValue, depth + 1);
        }
        Object additional = schema.opt("additionalProperties");
        if (additional instanceof JSONObject) validateSchemaDefinition((JSONObject) additional, depth + 1);
        else if (additional != null && additional != JSONObject.NULL && !(additional instanceof Boolean))
            throw new IllegalArgumentException("invalid additionalProperties");
    }

    private static void validateTypeName(String type) {
        if (!"object".equals(type) && !"array".equals(type) && !"string".equals(type)
                && !"number".equals(type) && !"integer".equals(type)
                && !"boolean".equals(type) && !"null".equals(type))
            throw new IllegalArgumentException("unsupported schema type");
    }

    private static String textContent(Object value) {
        if (value instanceof String) return (String) value;
        if (!(value instanceof JSONArray)) throw new IllegalArgumentException("CatPaw supports text content only");
        JSONArray parts = (JSONArray) value;
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null || !"text".equals(part.optString("type")) || !(part.opt("text") instanceof String))
                throw new IllegalArgumentException("CatPaw supports text content only");
            String fragment = part.optString("text");
            if (fragment.startsWith("data:image/"))
                throw new IllegalArgumentException("CatPaw supports text content only");
            text.append(fragment);
        }
        return text.toString();
    }

    private static void requireCallId(Object id) {
        if (!(id instanceof String) || ((String) id).trim().isEmpty())
            throw new IllegalArgumentException("missing tool call id");
    }

    /**
     * The arguments of a past call as the prompt shows them: the text the model wrote,
     * or the JSON value it produced. No schema check — a history entry is prompt text,
     * not a call anything executes.
     */
    private static String renderArguments(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return "{}";
        if (raw instanceof String) {
            String text = ((String) raw).trim();
            return text.isEmpty() ? "{}" : text;
        }
        if (raw instanceof JSONObject || raw instanceof JSONArray) return raw.toString();
        if (raw instanceof Number || raw instanceof Boolean) return String.valueOf(raw);
        throw new IllegalArgumentException("invalid tool arguments");
    }

    private static JSONObject parseArguments(Object raw) {
        if (raw instanceof JSONObject) return (JSONObject) raw;
        if (raw instanceof String) {
            try { new BoundedStrictJson((String) raw).run(); return new JSONObject((String) raw); }
            catch (Exception e) { throw new IllegalArgumentException("invalid tool arguments JSON"); }
        }
        throw new IllegalArgumentException("tool arguments must be an object");
    }

    private static boolean typeMatches(Object value, String type) {
        if ("null".equals(type)) return value == null || value == JSONObject.NULL;
        if (value == null || value == JSONObject.NULL) return false;
        if ("object".equals(type)) return value instanceof JSONObject;
        if ("array".equals(type)) return value instanceof JSONArray;
        if ("string".equals(type)) return value instanceof String;
        if ("boolean".equals(type)) return value instanceof Boolean;
        if ("number".equals(type)) return value instanceof Number && Double.isFinite(((Number) value).doubleValue());
        if ("integer".equals(type)) return value instanceof Number
                && Double.isFinite(((Number) value).doubleValue())
                && ((Number) value).doubleValue() == Math.rint(((Number) value).doubleValue());
        return false;
    }

    private static boolean matchesDeclaredType(Object value, Object declared) {
        if (declared instanceof String) return typeMatches(value, (String) declared);
        JSONArray types = (JSONArray) declared;
        for (int i = 0; i < types.length(); i++) if (typeMatches(value, types.optString(i))) return true;
        return false;
    }

    private static void validateValue(Object value, JSONObject schema, int depth) {
        if (depth > 32) throw new IllegalArgumentException("tool arguments too deep");
        Object declared = schema.opt("type");
        if ((declared == null || declared == JSONObject.NULL) && (schema.has("properties") || schema.has("required"))) declared = "object";
        if (declared != null && declared != JSONObject.NULL && !matchesDeclaredType(value, declared))
            throw new IllegalArgumentException("tool argument type mismatch");

        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            JSONArray required = schema.optJSONArray("required");
            if (required != null) for (int i = 0; i < required.length(); i++) {
                String key = required.optString(i, "");
                if (key.isEmpty() || !object.has(key)) throw new IllegalArgumentException("missing required tool argument");
            }
            JSONObject properties = schema.optJSONObject("properties");
            Object additional = schema.opt("additionalProperties");
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject property = properties == null ? null : properties.optJSONObject(key);
                if (property != null) validateValue(object.opt(key), property, depth + 1);
                else if (Boolean.FALSE.equals(additional)) throw new IllegalArgumentException("unexpected tool argument");
                else if (additional instanceof JSONObject) validateValue(object.opt(key), (JSONObject) additional, depth + 1);
            }
        } else if (value instanceof JSONArray) {
            JSONObject items = schema.optJSONObject("items");
            if (items != null) {
                JSONArray array = (JSONArray) value;
                for (int i = 0; i < array.length(); i++) validateValue(array.opt(i), items, depth + 1);
            }
        }
    }

    private static void validateArguments(JSONObject args, JSONObject declaration) {
        validateValue(args, schemaOf(declaration), 0);
    }

    private static String instruction(JSONArray tools, Choice choice) {
        StringBuilder out = new StringBuilder();
        out.append("You can call tools using a strict JSON text response. When calling tools, return JSON only, without prose. ")
                .append("Use exactly: {\"tool_calls\":[{\"name\":\"ToolName\",\"arguments\":{\"arg\":\"value\"}}]}.\n");
        if ("required".equals(choice.mode)) out.append("tool_choice=required: a tool call is required now; plain text is invalid.\n");
        else if ("named".equals(choice.mode)) out.append("tool_choice forces tool \"").append(choice.name)
                .append("\": call ONLY this tool; plain text is invalid.\n");
        else out.append("Call tools when the request needs them; answer normally for pure conversation.\n");
        out.append("Available tools:\n");
        for (int i = 0; i < tools.length(); i++) {
            JSONObject tool = tools.getJSONObject(i);
            JSONObject function = functionOf(tool);
            out.append("- ").append(nameOf(tool)).append(": ")
                    .append(function.optString("description", tool.optString("description", "No description")))
                    .append("; parameters ").append(schemaOf(tool).toString()).append('\n');
        }
        return out.toString();
    }

    /** Validate and flatten the text-only message history before any upstream request. */
    public static JSONArray prepare(JSONArray messages, JSONArray tools, Object toolChoice) throws Exception {
        Choice selected = validate(tools, toolChoice);
        if (messages == null || messages.length() == 0) throw new IllegalArgumentException("missing messages");
        Map<String, JSONObject> known = declarations(tools);
        Set<String> pending = new HashSet<>();
        Set<String> seenIds = new HashSet<>();
        JSONArray flattened = new JSONArray();
        boolean addInstruction = tools != null && tools.length() > 0 && !"none".equals(selected.mode);
        /* The plugin brackets the history with the instruction: once before it and once
         * after, so the model reads the protocol again right before it answers. */
        String toolInstruction = addInstruction ? instruction(tools, selected) : "";
        if (addInstruction)
            flattened.put(new JSONObject().put("role", "system").put("content", toolInstruction));

        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) throw new IllegalArgumentException("invalid message");
            String role = message.optString("role", "");
            if ("tool".equals(role)) {
                Object id = message.opt("tool_call_id");
                requireCallId(id);
                String key = (String) id;
                if (!pending.remove(key)) throw new IllegalArgumentException("orphan or duplicate tool result");
                flattened.put(new JSONObject().put("role", "user")
                        .put("content", "Tool result for " + key + ":\n" + textContent(message.opt("content"))));
                continue;
            }
            if (message.has("tool_call_id")) throw new IllegalArgumentException("tool_call_id requires tool role");
            if (message.has("function_call")) throw new IllegalArgumentException("legacy function history unsupported");
            JSONArray calls = message.optJSONArray("tool_calls");
            if (message.has("tool_calls") && calls == null) throw new IllegalArgumentException("invalid tool_calls");
            if (calls != null && calls.length() > 0) {
                if (!"assistant".equals(role)) throw new IllegalArgumentException("tool calls require assistant role");
                if (!pending.isEmpty()) throw new IllegalArgumentException("unanswered tool call");
                String assistantText = "";
                Object content = message.opt("content");
                if (content != null && content != JSONObject.NULL) assistantText = textContent(content);
                StringBuilder historyText = new StringBuilder(assistantText);
                JSONArray historyCalls = new JSONArray();
                for (int j = 0; j < calls.length(); j++) {
                    JSONObject call = calls.optJSONObject(j);
                    if (call == null) throw new IllegalArgumentException("invalid tool call");
                    Object id = call.opt("id");
                    requireCallId(id);
                    String key = (String) id;
                    if (!seenIds.add(key) || !pending.add(key)) throw new IllegalArgumentException("duplicate tool call id");
                    if (call.has("type") && !"function".equals(call.optString("type")))
                        throw new IllegalArgumentException("invalid tool call type");
                    JSONObject function = call.optJSONObject("function");
                    if (function == null) throw new IllegalArgumentException("invalid function call");
                    String name = function.optString("name", "");
                    JSONObject declaration = known.get(name.toLowerCase(Locale.ROOT));
                    if (declaration == null) throw new IllegalArgumentException("unknown tool in history");
                    // The history is flattened to prompt text, never executed: the plugin renders
                    // the arguments the model wrote and only a new reply is schema-checked, so one
                    // past call that missed its schema does not fail every later turn.
                    Object rawArg = function.has("arguments") ? function.opt("arguments") : function.opt("input");
                    Object argNode;
                    if (rawArg instanceof JSONObject || rawArg instanceof JSONArray) {
                        argNode = rawArg;
                    } else if (rawArg instanceof String) {
                        String trimmed = ((String) rawArg).trim();
                        if (trimmed.isEmpty()) {
                            argNode = new JSONObject();
                        } else {
                            Object parsedArg = null;
                            try {
                                new BoundedStrictJson(trimmed).run();
                                com.gaeul.allin.json.JSONTokener tok = new com.gaeul.allin.json.JSONTokener(trimmed);
                                Object val = tok.nextValue();
                                if (tok.nextClean() == 0 && (val instanceof JSONObject || val instanceof JSONArray)) {
                                    parsedArg = val;
                                }
                            } catch (Exception ignored) { }
                            argNode = parsedArg != null ? parsedArg : renderArguments(rawArg);
                        }
                    } else {
                        argNode = new JSONObject();
                    }
                    historyCalls.put(new JSONObject().put("name", nameOf(declaration)).put("arguments", argNode));
                }
                if (historyText.length() > 0) historyText.append('\n');
                historyText.append(new JSONObject().put("tool_calls", historyCalls).toString());
                flattened.put(new JSONObject().put("role", "assistant").put("content", historyText.toString()));
                continue;
            }
            if (!pending.isEmpty()) throw new IllegalArgumentException("unanswered tool call");
            if (!"system".equals(role) && !"developer".equals(role)
                    && !"user".equals(role) && !"assistant".equals(role))
                throw new IllegalArgumentException("unsupported role");
            String content = textContent(message.opt("content"));
            String normalizedRole = "developer".equals(role) ? "system" : role;
            flattened.put(new JSONObject().put("role", normalizedRole).put("content", content));
        }
        if (!pending.isEmpty()) throw new IllegalArgumentException("unanswered tool call");
        if (addInstruction)
            flattened.put(new JSONObject().put("role", "system").put("content", toolInstruction));
        if (CatPawAuth.unsupportedReason(flattened, null) != null)
            throw new IllegalArgumentException("unsupported message");
        return flattened;
    }

    private static String callName(JSONObject call) {
        JSONObject function = call.optJSONObject("function");
        if (function != null && !function.optString("name", "").isEmpty()) return function.optString("name", "");
        String name = call.optString("name", "");
        return name.isEmpty() ? call.optString("tool", "") : name;
    }

    private static Object callArguments(JSONObject call) {
        Object args = call.opt("arguments");
        if (args == null || args == JSONObject.NULL) args = call.opt("input");
        if (args == null || args == JSONObject.NULL) args = call.opt("parameters");
        if (args == null || args == JSONObject.NULL) {
            JSONObject function = call.optJSONObject("function");
            if (function != null) args = function.opt("arguments");
        }
        return args;
    }

    private static JSONArray envelopeCalls(Object parsed, boolean amongProse) {
        if (!amongProse && parsed instanceof JSONArray) return (JSONArray) parsed;
        if (!(parsed instanceof JSONObject)) return null;
        JSONObject object = (JSONObject) parsed;
        JSONArray calls = object.optJSONArray("tool_calls");
        if (calls != null) return calls;
        calls = object.optJSONArray("tool_uses");
        if (calls != null) return calls;
        if (amongProse) return null;
        String name = callName(object);
        Object arguments = callArguments(object);
        if (!name.isEmpty() && arguments != null && arguments != JSONObject.NULL) return new JSONArray().put(object);
        return null;
    }

    /** 增量 JSON 闭合扫描缓存，避免大参数流式 O(N^2) 重扫。 */
    static final class ObjectMemo {
        int from = -1;
        int index = 0;
        int depth = 0;
        boolean inString = false;
        void reset() { from = -1; index = 0; depth = 0; inString = false; }
    }

    static final class SplitResult {
        final JSONArray calls;
        final String prose;
        SplitResult(JSONArray calls, String prose) {
            this.calls = calls == null ? new JSONArray() : calls;
            this.prose = prose == null ? "" : prose;
        }
    }

    static final class StreamStepResult {
        final String emit;
        final int next;
        final JSONArray calls;
        StreamStepResult(String emit, int next, JSONArray calls) {
            this.emit = emit == null ? "" : emit;
            this.next = next;
            this.calls = calls == null ? new JSONArray() : calls;
        }
    }

    private static final class Segment {
        final int start;
        final int end;
        final boolean open;
        final String body;
        Segment(int start, int end, boolean open, String body) {
            this.start = start;
            this.end = end;
            this.open = open;
            this.body = body;
        }
    }

    private static final int MAX_INLINE_ENVELOPE_CHARS = 4 * 1024 * 1024;

    private static int objectEnd(String text, int from, ObjectMemo memo) {
        int depth = 0;
        boolean inString = false;
        int i = from;
        if (memo != null && memo.from == from && memo.index >= from && memo.index <= text.length()) {
            depth = memo.depth;
            inString = memo.inString;
            i = memo.index;
        }
        int limit = Math.min(text.length(), from + MAX_INLINE_ENVELOPE_CHARS);
        for (; i < limit; i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (ch == '\\') {
                    if (i + 1 >= limit) {
                        if (limit < text.length()) {
                            if (memo != null) memo.reset();
                            return -2;
                        }
                        if (memo != null) { memo.from = from; memo.index = i; memo.depth = depth; memo.inString = true; }
                        return -1;
                    }
                    i++;
                } else if (ch == '"') {
                    inString = false;
                }
                continue;
            }
            if (ch == '"') {
                inString = true;
            } else if (ch == '{' || ch == '[') {
                depth++;
            } else if (ch == '}' || ch == ']') {
                depth--;
                if (depth == 0) {
                    if (memo != null) memo.reset();
                    return i;
                }
                if (depth < 0) {
                    if (memo != null) memo.reset();
                    return -2;
                }
            }
        }
        if (limit < text.length()) {
            if (memo != null) memo.reset();
            return -2;
        }
        if (memo != null) {
            memo.from = from;
            memo.index = i;
            memo.depth = depth;
            memo.inString = inString;
        }
        return -1;
    }

    private static Segment payloadAt(String text, int ls, ObjectMemo memo) {
        int len = text.length();
        int j = ls;
        while (j < len && (text.charAt(j) == ' ' || text.charAt(j) == '\t')) j++;
        int nl = text.indexOf('\n', j);
        int lineEnd = nl < 0 ? len : nl;
        String line = text.substring(j, lineEnd);
        if (nl < 0 && (line.isEmpty() || "```".startsWith(line))) {
            return new Segment(ls, len, true, null);
        }
        if (line.startsWith("```")) {
            if (nl < 0) return new Segment(ls, len, true, null);
            String info = line.substring(3).trim();
            if (!info.isEmpty() && !"json".equalsIgnoreCase(info)) return null;
            int searchFrom = lineEnd + 1;
            int bodyStart = searchFrom;
            while (bodyStart < len && (text.charAt(bodyStart) == ' ' || text.charAt(bodyStart) == '\t'
                    || text.charAt(bodyStart) == '\r' || text.charAt(bodyStart) == '\n')) {
                bodyStart++;
            }
            if (bodyStart < len && text.charAt(bodyStart) == '{') {
                int objEnd = objectEnd(text, bodyStart, memo);
                if (objEnd == -1) return new Segment(ls, len, true, null);
                if (objEnd > bodyStart) searchFrom = objEnd + 1;
            }
            int close = -1;
            int pos = searchFrom;
            while (pos < len) {
                int found = text.indexOf("```", pos);
                if (found < 0) break;
                int fLineStart = text.lastIndexOf('\n', found);
                int check = fLineStart < 0 ? 0 : fLineStart + 1;
                boolean leadingBlank = true;
                while (check < found) {
                    char ch = text.charAt(check++);
                    if (ch != ' ' && ch != '\t' && ch != '\r') { leadingBlank = false; break; }
                }
                int fAfter = text.indexOf('\n', found + 3);
                int fTailEnd = fAfter < 0 ? len : fAfter;
                if (leadingBlank && text.substring(found + 3, fTailEnd).trim().isEmpty()) {
                    close = found;
                    break;
                }
                pos = found + 3;
            }
            if (close < 0) {
                if (len - lineEnd > MAX_INLINE_ENVELOPE_CHARS) return null;
                return new Segment(ls, len, true, null);
            }
            int after = text.indexOf('\n', close + 3);
            int end = after < 0 ? len : after + 1;
            return new Segment(ls, end, false, text.substring(lineEnd + 1, close));
        }
        if (line.startsWith("{")) {
            int close = objectEnd(text, j, memo);
            if (close == -1) return new Segment(ls, len, true, null);
            if (close < 0) return null;
            int after = text.indexOf('\n', close + 1);
            if (after < 0 && text.substring(close + 1).trim().isEmpty()) {
                return new Segment(ls, len, true, null);
            }
            int lineTailEnd = after < 0 ? len : after;
            if (!text.substring(close + 1, lineTailEnd).trim().isEmpty()) return null;
            int end = after < 0 ? len : after + 1;
            return new Segment(ls, end, false, text.substring(j, close + 1));
        }
        return null;
    }

    private static JSONArray parseSegment(String candidate, JSONArray tools, Choice selected, boolean amongProse) {
        JSONArray empty = new JSONArray();
        if (candidate == null) return empty;
        String raw = candidate.trim();
        if (raw.isEmpty() || raw.length() > MAX_INLINE_ENVELOPE_CHARS) return empty;
        Object parsed;
        try {
            new BoundedStrictJson(raw).run();
            com.gaeul.allin.json.JSONTokener tokener = new com.gaeul.allin.json.JSONTokener(raw);
            parsed = tokener.nextValue();
            if (tokener.nextClean() != 0) return empty;
        } catch (Exception e) { return empty; }
        JSONArray calls = envelopeCalls(parsed, amongProse);
        if (calls == null || calls.length() == 0) return empty;
        Map<String, JSONObject> known;
        try { known = declarations(tools); } catch (Exception e) { return empty; }
        JSONArray pending = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            if (call == null) return empty;
            String rawName = callName(call);
            JSONObject declaration = known.get(rawName.toLowerCase(Locale.ROOT));
            if (declaration == null) return empty;
            String name = nameOf(declaration);
            if ("named".equals(selected.mode) && !name.equals(selected.name)) return empty;
            Object rawArgs = callArguments(call);
            if (rawArgs == null || rawArgs == JSONObject.NULL) return empty;
            JSONObject args;
            try {
                args = parseArguments(rawArgs);
                validateArguments(args, declaration);
            } catch (Exception invalid) { return empty; }
            pending.put(new JSONObject().put("id", "call_" + UUID.randomUUID().toString().replace("-", ""))
                    .put("type", "function")
                    .put("function", new JSONObject().put("name", name).put("arguments", args.toString())));
        }
        return pending;
    }

    /** 将回复拆分为工具调用与伴随正文（支持整段 JSON/fence 以及正文 + 独立行 JSON/fence 混排）。 */
    static SplitResult splitReply(String response, JSONArray tools, Object toolChoice) throws Exception {
        Choice selected = validate(tools, toolChoice);
        String raw = response == null ? "" : response;
        if ("none".equals(selected.mode) || tools == null || tools.length() == 0) {
            return new SplitResult(new JSONArray(), raw);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return new SplitResult(new JSONArray(), raw);
        String wholeBody = trimmed;
        if (wholeBody.matches("(?is)^```(?:json)?\\s*[\\s\\S]*?\\s*```$")) {
            wholeBody = wholeBody.replaceFirst("(?is)^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").trim();
        }
        JSONArray wholeCalls = parseSegment(wholeBody, tools, selected, false);
        if (wholeCalls.length() > 0) return new SplitResult(wholeCalls, "");

        String src = raw + "\n";
        JSONArray found = new JSONArray();
        StringBuilder kept = new StringBuilder(raw.length());
        int at = 0;
        int ls = 0;
        while (ls < raw.length()) {
            if (ls >= at) {
                Segment seg = payloadAt(src, ls, null);
                if (seg != null && !seg.open) {
                    JSONArray got = parseSegment(seg.body, tools, selected, true);
                    if (got.length() > 0) {
                        for (int i = 0; i < got.length(); i++) found.put(got.getJSONObject(i));
                        kept.append(raw, at, seg.start);
                        at = Math.min(seg.end, raw.length());
                        ls = at;
                        continue;
                    }
                }
            }
            int nl = src.indexOf('\n', ls);
            if (nl < 0) break;
            ls = nl + 1;
        }
        if (found.length() == 0) return new SplitResult(new JSONArray(), raw);
        kept.append(raw, at, raw.length());
        String prose = kept.toString().replaceAll("\\n{3,}", "\n\n").trim();
        return new SplitResult(found, prose);
    }

    /** 流式按行推进：常规正文零延迟吐出，行首独立 JSON/fence 挂起待闭合后判定为工具调用或原样吐出。 */
    static StreamStepResult streamStep(String text, int from, JSONArray tools, Object toolChoice, ObjectMemo memo) throws Exception {
        return streamStep(text, from, tools, toolChoice, memo, false);
    }

    /** 流式按行推进；当 {@code finalFlush=true} 时，尾部未闭合的 {@code {} 或围栏不再吞字，按行原样冲刷并继续向后扫描。 */
    static StreamStepResult streamStep(String text, int from, JSONArray tools, Object toolChoice, ObjectMemo memo, boolean finalFlush) throws Exception {
        Choice selected = validate(tools, toolChoice);
        if ("none".equals(selected.mode) || tools == null || tools.length() == 0) {
            return new StreamStepResult(text.substring(from), text.length(), new JSONArray());
        }
        int p = from;
        int len = text.length();
        StringBuilder emit = new StringBuilder();
        JSONArray calls = new JSONArray();
        while (p < len) {
            boolean atLineStart = (p == 0 || text.charAt(p - 1) == '\n');
            if (atLineStart) {
                Segment seg = payloadAt(text, p, memo);
                if (seg != null && seg.open) {
                    if (!finalFlush) break;
                    if (memo != null) memo.reset();
                } else if (seg != null) {
                    JSONArray got = parseSegment(seg.body, tools, selected, true);
                    if (got.length() > 0) {
                        for (int i = 0; i < got.length(); i++) calls.put(got.getJSONObject(i));
                    } else {
                        emit.append(text, p, seg.end);
                    }
                    p = seg.end;
                    continue;
                }
            }
            int nl = text.indexOf('\n', p);
            int end = nl < 0 ? len : nl + 1;
            emit.append(text, p, end);
            p = end;
        }
        return new StreamStepResult(emit.toString(), p, calls);
    }

    /** 解析妙手上行 SSE 原生 tool_use 块，严格复用 declarations + schema + tool_choice 校验。 */
    static JSONArray parseNativeToolUses(JSONArray uses, JSONArray tools, Object toolChoice) throws Exception {
        Choice selected = validate(tools, toolChoice);
        JSONArray result = new JSONArray();
        if ("none".equals(selected.mode) || tools == null || tools.length() == 0 || uses == null || uses.length() == 0) {
            return result;
        }
        Map<String, JSONObject> known = declarations(tools);
        for (int i = 0; i < uses.length(); i++) {
            JSONObject use = uses.optJSONObject(i);
            if (use == null) continue;
            String rawName = use.optString("name", "").trim();
            JSONObject declaration = known.get(rawName.toLowerCase(Locale.ROOT));
            if (declaration == null) continue;
            String name = nameOf(declaration);
            if ("named".equals(selected.mode) && !name.equals(selected.name)) continue;
            Object rawParams = use.has("params") ? use.opt("params") : new JSONObject();
            JSONObject args;
            try {
                args = parseArguments(rawParams);
                validateArguments(args, declaration);
            } catch (Exception invalid) { continue; }
            String callId = use.optString("id", "").trim();
            if (callId.isEmpty() || callId.length() > 64 || callId.matches(".*[\\x00-\\x20\\x7f].*")) {
                callId = "call_" + UUID.randomUUID().toString().replace("-", "");
            }
            result.put(new JSONObject().put("id", callId)
                    .put("type", "function")
                    .put("function", new JSONObject().put("name", name).put("arguments", args.toString())));
        }
        return result;
    }

    /**
     * Parse a JSON tool envelope (whole block, fenced block, or standalone JSON/fence lines among prose).
     * Checks declared types and required keys, including nested properties/items.
     */
    public static JSONArray parse(String response, JSONArray tools, Object toolChoice) throws Exception {
        return splitReply(response, tools, toolChoice).calls;
    }

    public static boolean required(Object value) { String mode = choice(value).mode; return "required".equals(mode) || "named".equals(mode); }

    static boolean offersTools(JSONArray tools, Object value) {
        return tools != null && tools.length() > 0 && !"none".equals(choice(value).mode);
    }

    static void unmaskArguments(JSONArray calls, PrivacyMasker.Session mask) throws Exception {
        for (int i = 0; calls != null && i < calls.length(); i++) {
            JSONObject function = calls.getJSONObject(i).getJSONObject("function");
            JSONObject args = new JSONObject(function.getString("arguments"));
            GatewayServer.unmaskJson(args, mask);
            function.put("arguments", args.toString());
        }
    }

    private static String forcedRetryMessage(Choice choice) {
        StringBuilder message = new StringBuilder("Your previous reply did not include a valid tool call.\n");
        if ("named".equals(choice.mode)) message.append("Return ONLY JSON tool_calls that invoke \"")
                .append(choice.name).append("\". Use arguments satisfying that tool's schema above. No markdown, no explanation.");
        else message.append("Return ONLY a JSON tool_calls payload now, with arguments satisfying the declared schema. No markdown, no explanation.");
        return message.toString();
    }

    private static void requireCompleteToolTurn(JSONObject response, JSONArray tools, Choice selected)
            throws CatPawAuth.Failure {
        if (!"none".equals(selected.mode) && tools != null && tools.length() > 0
                && !Boolean.TRUE.equals(response.opt("turnComplete")))
            throw new CatPawAuth.Failure(502, null, true);
    }

    public static JSONObject complete(String token, String model, JSONArray messages, JSONArray tools,
                                      Object toolChoice, Integer modelType, CatPawAuth.ChatTransport transport) throws Exception {
        final JSONArray prepared;
        final Choice selected;
        try {
            selected = validate(tools, toolChoice);
            prepared = prepare(messages, tools, toolChoice);
        } catch (Exception e) { throw new CatPawAuth.Failure(400, null, false); }

        JSONObject response = transport == null
                ? CatPawAuth.chatWithCatalogMetadata(token, model, prepared, modelType)
                : CatPawAuth.chatWithCatalogMetadata(token, model, prepared, modelType, transport);
        requireCompleteToolTurn(response, tools, selected);
        String answer = response.optString("text", "");
        JSONArray nativeCalls = parseNativeToolUses(response.optJSONArray("toolUses"), tools, toolChoice);
        // Reasoning-only turns (with neither visible text nor valid native tool_use) must fail and never replay.
        if (answer.trim().isEmpty() && nativeCalls.length() == 0) throw new CatPawAuth.Failure(502, null, true);
        SplitResult split = splitReply(answer, tools, toolChoice);
        JSONArray calls = nativeCalls.length() > 0 ? nativeCalls : split.calls;
        if (calls.length() == 0 && ("required".equals(selected.mode) || "named".equals(selected.mode))) {
            // Retry only after the first chat call returned normally. A transport failure is ambiguous and is never replayed.
            JSONArray retryMessages = new JSONArray(prepared.toString());
            retryMessages.put(new JSONObject().put("role", "assistant").put("content", response.optString("text", "")));
            retryMessages.put(new JSONObject().put("role", "user").put("content", forcedRetryMessage(selected)));
            JSONObject firstUsage=response.optJSONObject("usage");
            response = transport == null
                    ? CatPawAuth.chatWithCatalogMetadata(token, model, retryMessages, modelType)
                    : CatPawAuth.chatWithCatalogMetadata(token, model, retryMessages, modelType, transport);
            requireCompleteToolTurn(response, tools, selected);
            response.put("usage",CatPawUsage.bothTurns(firstUsage,response.optJSONObject("usage")));
            nativeCalls = parseNativeToolUses(response.optJSONArray("toolUses"), tools, toolChoice);
            split = splitReply(response.optString("text", ""), tools, toolChoice);
            calls = nativeCalls.length() > 0 ? nativeCalls : split.calls;
            if (calls.length() == 0) throw new CatPawAuth.Failure(502, null, true);
        }
        if (calls.length() > 0) response.put("text", split.prose);
        response.put("tool_calls", calls);
        return response;
    }

    /** Buffered completion: emit OpenAI tool-call deltas (preserving accompanying prose) after turn return. */
    public static String bufferedStream(JSONObject response, String model, String id, long created) throws Exception {
        StringBuilder out = new StringBuilder();
        appendChunk(out, model, id, created, new JSONObject().put("role", "assistant"), null);
        JSONArray calls = response.optJSONArray("tool_calls");
        String prose = response.optString("text", "");
        String reason = response.optString("reasoning", "");
        if (calls != null && calls.length() > 0) {
            if (!reason.isEmpty() || !prose.isEmpty()) {
                JSONObject delta = new JSONObject();
                if (!reason.isEmpty()) delta.put("reasoning_content", reason);
                if (!prose.isEmpty()) delta.put("content", prose);
                appendChunk(out, model, id, created, delta, null);
            }
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = new JSONObject(calls.getJSONObject(i).toString());
                call.put("index", i);
                appendChunk(out, model, id, created, new JSONObject().put("tool_calls", new JSONArray().put(call)), null);
            }
        } else {
            JSONObject delta = new JSONObject().put("content", prose);
            if (!reason.isEmpty()) delta.put("reasoning_content", reason);
            appendChunk(out, model, id, created, delta, null);
        }
        appendChunk(out, model, id, created, new JSONObject(), calls != null && calls.length() > 0 ? "tool_calls" : "stop");
        JSONObject usage=response.optJSONObject("usage");
        if(usage!=null)out.append("data: ").append(CatPawUsage.chunk(id,created,model,usage)).append("\n\n");
        return out.append("data: [DONE]\n\n").toString();
    }

    private static void appendChunk(StringBuilder out, String model, String id, long created,
                                    JSONObject delta, String finish) throws Exception {
        JSONObject choice = new JSONObject().put("index", 0).put("delta", delta)
                .put("finish_reason", finish == null ? JSONObject.NULL : finish);
        JSONObject frame = new JSONObject().put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model).put("choices", new JSONArray().put(choice));
        out.append("data: ").append(frame.toString()).append("\n\n");
    }
}
