package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONTokener;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Trae CN desktop 3.4.x agent transport: POST /api/agent/v5/generate.
 *
 * Unlike /api/agent/v3/llm_utils_chat (which answers this account with 4011), v5 is the
 * desktop agent protocol: a run_context with an agent_type + model, tools passed as MCP
 * capabilities, and an SSE stream of reasoning_delta / output_text_delta / tool_call_delta.
 *
 * This class builds a stateless request from an OpenAI chat payload (system prompt ->
 * base_render_context.raw_rules, whole transcript -> one user message) and adapts the v5
 * SSE back into the classic Trae frames the existing TraeStream decoder reads.
 */
public final class TraeV5 {
    static final String APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8";
    static final String IDE_VERSION = "3.4.38";
    static final String VERSION_CODE = "20261216";
    static final String MCP_SERVER = "codex";
    static final String MCP_PREFIX = "mcp_codex_";

    private TraeV5() {}

    static String sha256Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder();
        for (byte x : d) b.append(String.format(Locale.ROOT, "%02x", x & 255));
        return b.toString();
    }

    /** 15-digit device + 64-hex machine: the same derivation the official CN desktop client uses. */
    static String[] chatDevice(JSONObject account) throws Exception {
        String dev = account.optString("deviceId", ""), mid = account.optString("machineId", ""), uid = account.optString("uid", "");
        if (!dev.matches("[0-9]{15}")) {
            String digest = sha256Hex("trae-cn-device\0" + dev + "\0" + uid);
            BigInteger n = new BigInteger(digest.substring(0, 30), 16).mod(new BigInteger("900000000000000"));
            dev = n.add(new BigInteger("100000000000000")).toString();
        }
        if (!mid.matches("[0-9a-fA-F]{64}")) mid = sha256Hex("trae-cn-machine\0" + mid + "\0" + uid);
        else mid = mid.toLowerCase(Locale.ROOT);
        return new String[]{dev, mid};
    }

    static Map<String, String> headers(JSONObject account) throws Exception {
        String token = account.optString("token", "").trim();
        String uid = account.optString("uid", "").trim();
        String[] dev = chatDevice(account);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "text/event-stream");
        h.put("Content-Type", "application/json");
        h.put("User-Agent", "Trae/" + IDE_VERSION);
        h.put("Authorization", "Cloud-IDE-JWT " + token);
        h.put("X-Cloudide-Token", token);
        h.put("X-Ide-Token", token);
        h.put("X-Uid", uid);
        h.put("X-Machine-Id", dev[1]);
        h.put("X-Device-Id", dev[0]);
        h.put("X-App-Id", APP_ID);
        h.put("X-App-Version", IDE_VERSION);
        h.put("X-Ide-Version", IDE_VERSION);
        h.put("X-Ide-Version-Code", VERSION_CODE);
        h.put("X-App-Version-Code", VERSION_CODE);
        h.put("X-Ide-Version-Type", "stable");
        h.put("X-Device-Type", "windows");
        h.put("X-OS-Version", "Windows 11 Pro");
        h.put("Request-Traffic-Type", "prod");
        h.put("X-Trae-Request-ID", UUID.randomUUID().toString());
        h.put("X-Harness", "true");
        return h;
    }

    static String agentType(String modelKey) {
        // Upstream currently rejects solo_agent_lite with HTTP 403 / 4011 U002 across models.
        return "solo_agent_remote";
    }

    static String effortOf(JSONObject payload) {
        Object raw = payload.has("reasoning_effort") ? payload.opt("reasoning_effort") : payload.opt("reasoningEffort");
        if (!(raw instanceof String)) return null;
        String e = ((String) raw).trim().toLowerCase(Locale.ROOT);
        if (e.isEmpty()) return null;
        if (e.equals("none") || e.equals("off") || e.equals("disabled")) return "none";
        if (e.equals("minimal") || e.equals("light") || e.equals("low")) return "light";
        if (e.equals("medium") || e.equals("med") || e.equals("balanced")) return "medium";
        if (e.equals("high")) return "high";
        if (e.equals("xhigh") || e.equals("extra_high") || e.equals("ultra") || e.equals("max")) return "extra_high";
        return null;
    }

    /** OpenAI tool definitions -> v5 MCP capabilities, plus the bijective name map back to the client's names. */
    static final class ToolMap {
        JSONObject caps;
        final Map<String, String> fullToOrig = new HashMap<>();
        final JSONArray searchTools = new JSONArray();
    }

    static ToolMap buildCapabilities(JSONArray tools) {
        ToolMap tm = new ToolMap();
        if (tools == null || tools.length() == 0) return tm;
        Set<String> usedSafe = new HashSet<>(), seenOrig = new HashSet<>();
        JSONArray defs = new JSONArray(), names = new JSONArray(), avail = new JSONArray();
        for (int i = 0; i < tools.length(); i++) {
            JSONObject item = tools.optJSONObject(i);
            if (item == null) continue;
            JSONObject fn = item.optJSONObject("function");
            if (fn == null) fn = item;
            String orig = fn.optString("name", "").trim();
            if (orig.isEmpty() || !seenOrig.add(orig)) continue;
            String base = orig.replaceAll("[^A-Za-z0-9_]+", "_").replaceAll("^_+|_+$", "");
            if (base.isEmpty()) base = "tool";
            if (base.length() > 48) {
                String h;
                try { h = sha256Hex(orig).substring(0, 6); } catch (Exception e) { h = "000000"; }
                base = base.substring(0, 41) + "_" + h;
            }
            String cand = base; int n = 2;
            while (usedSafe.contains(cand)) { cand = base.substring(0, Math.min(44, base.length())) + "_" + (n++); }
            usedSafe.add(cand);
            String full = MCP_PREFIX + cand;
            tm.fullToOrig.put(full, orig);
            if (!tm.fullToOrig.containsKey(cand)) tm.fullToOrig.put(cand, orig);
            Object params = fn.opt("parameters");
            String schema = params == null || params == JSONObject.NULL ? "{\"type\":\"object\",\"properties\":{}}"
                    : params instanceof String ? (String) params : params.toString();
            defs.put(new JSONObject().put("name", cand).put("label", cand).put("full_label", full)
                    .put("description", fn.optString("description", "")).put("input_schema", schema));
            names.put(cand);
            avail.put(full);
            JSONObject po;
            try { po = params instanceof JSONObject ? (JSONObject) params : new JSONObject(schema); } catch (Exception e) { po = new JSONObject(); }
            tm.searchTools.put(new JSONObject().put("name", full).put("description", fn.optString("description", "")).put("parameters", po));
        }
        if (defs.length() == 0) return tm;
        // Declaring this makes v5 put the real MCP tools in allowed_deferred_tool_names and let the
        // model call them back as "DeferExecuteTool" (which we translate into the client's tool call).
        defs.put(new JSONObject().put("name", "DeferExecuteTool").put("label", "DeferExecuteTool")
                .put("full_label", "DeferExecuteTool").put("description", "Execute a tool discovered by ToolSearch.")
                .put("input_schema", "{\"type\":\"object\",\"properties\":{\"toolName\":{\"type\":\"string\"},\"params\":{\"type\":\"object\"}}}"));
        names.put("DeferExecuteTool"); avail.put("DeferExecuteTool");
        tm.caps = new JSONObject()
                .put("available_tool_list", avail)
                .put("mcp_tool_names", new JSONObject().put(MCP_SERVER, names))
                .put("mcp_tools", new JSONArray().put(new JSONObject()
                        .put("server_name", MCP_SERVER).put("server_label", MCP_SERVER)
                        .put("defer_loading", false).put("tools", defs)));
        return tm;
    }

    // TraeProtocol.Decoder reserves these literal strings for tool syntax even inside quoted prose,
    // and fails the stream on malformed or truncated ones. A multi-turn transcript inlines the whole
    // conversation into one user message, so escape them before an upstream echo can be misparsed.
    private static final String[] TRANSCRIPT_TOOL_MARKERS = {
        "<tool_call", "<toolcall", "</tool_call", "</toolcall",
        "<function_calls", "</function_calls", "<antml:function_calls", "</antml:function_calls",
        "<invoke", "<antml:invoke", "</antml:invoke", "<function=",
        "<｜DSML｜", "<|DSML|", "</｜DSML｜", "</|DSML|"
    };
    /** Flatten OpenAI message content (string, or array of text parts) into plain text. */
    static String textOf(Object content) {
        if (content == null || content == JSONObject.NULL) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            JSONArray a = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                Object p = a.opt(i);
                if (p instanceof JSONObject) {
                    JSONObject o = (JSONObject) p;
                    String t = o.optString("text", "");
                    if (t.isEmpty()) t = o.optString("content", "");
                    if (!t.isEmpty()) { if (sb.length() > 0) sb.append('\n'); sb.append(t); }
                } else if (p instanceof String) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append((String) p);
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    static String safeTranscriptText(String s) {
        if (s == null || s.isEmpty()) return s;
        String out = s;
        for (String m : TRANSCRIPT_TOOL_MARKERS) {
            if (out.contains(m)) out = out.replace(m, "&lt;" + m.substring(1));
        }
        return out;
    }

    // 纯文本内联上限：不再把长单条消息截到 8000、长会话只留 12 万字符尾段而丢掉前面的指令。
    private static final int MAX_TRANSCRIPT_BLOCK_CHARS = 64 * 1024;
    private static final int MAX_TRANSCRIPT_CHARS = 480 * 1024;

    static boolean toolChoiceNone(JSONObject payload) {
        if (payload == null) return false;
        Object raw = payload.opt("tool_choice");
        return raw instanceof String && "none".equalsIgnoreCase(((String) raw).trim());
    }

    private static boolean hasImagePart(Object content) {
        if (!(content instanceof JSONArray)) return false;
        JSONArray arr = (JSONArray) content;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p == null) continue;
            String type = p.optString("type", "").toLowerCase(Locale.ROOT);
            if ("image_url".equals(type) || "input_image".equals(type) || "image".equals(type)) return true;
        }
        return false;
    }

    /** Only images attached to the latest user turn are uploaded; history images stay text-only. */
    static java.util.List<String> currentTurnImageUrls(JSONObject payload) {
        java.util.List<String> out = new ArrayList<>();
        JSONArray msgs = payload == null ? null : payload.optJSONArray("messages");
        if (msgs == null || msgs.length() == 0) return out;
        int lastNonSys = -1;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String r = m.optString("role", "").trim().toLowerCase(Locale.ROOT);
            if ("system".equals(r) || "developer".equals(r)) continue;
            lastNonSys = i; break;
        }
        if (lastNonSys < 0) return out;
        JSONObject last = msgs.optJSONObject(lastNonSys);
        if (!"user".equals(last.optString("role", "").trim().toLowerCase(Locale.ROOT))) return out;
        Object content = last.opt("content");
        if (!(content instanceof JSONArray)) return out;
        JSONArray arr = (JSONArray) content;
        for (int i = 0; i < arr.length() && out.size() < 8; i++) {
            JSONObject part = arr.optJSONObject(i);
            if (part == null) continue;
            String t = part.optString("type", "").toLowerCase(Locale.ROOT);
            if (!("image_url".equals(t) || "input_image".equals(t) || "image".equals(t))) continue;
            String u = "";
            Object im = part.opt("image_url");
            if (im instanceof JSONObject) u = ((JSONObject) im).optString("url", "");
            else if (im instanceof String) u = (String) im;
            if (u.isEmpty()) u = part.optString("url", "");
            u = u.trim();
            if (!u.isEmpty()) out.add(u);
        }
        return out;
    }

    private static final java.util.Map<String, String> IMAGE_ID_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 256; }
            });

    private static final class UploadedPart { final String mime, ext; final byte[] data;
        UploadedPart(String m, String e, byte[] d) { mime = m; ext = e; data = d; } }

    interface HttpOpener { java.net.HttpURLConnection open(String url) throws Exception; }

    private static UploadedPart decodeImageInput(String u, TraeV5.HttpOpener opener) throws Exception {
        String mime = "", b64 = "";
        byte[] raw = null;
        if (u.startsWith("data:")) {
            int comma = u.indexOf(',');
            if (comma < 0) throw new IOException("invalid data URL");
            String meta = u.substring(5, comma).toLowerCase(Locale.ROOT);
            int semi = meta.indexOf(';');
            mime = (semi >= 0 ? meta.substring(0, semi) : meta).trim();
            if (comma < 12 || !u.substring(comma - 7, comma).equalsIgnoreCase(";base64")) throw new IOException("image data URL must be base64");
            raw = MediaBase64.decodeStandard(u.substring(comma + 1).replaceAll("\\s+", ""));
        } else if (u.startsWith("https://") || u.startsWith("http://")) {
            java.net.HttpURLConnection c = opener.open(u);
            try {
                c.setConnectTimeout(10000); c.setReadTimeout(15000);
                int st = c.getResponseCode();
                if (st < 200 || st >= 300) throw new IOException("HTTP " + st);
                mime = c.getContentType();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[8192]; int n;
                    while ((n = in.read(b)) != -1) { bos.write(b, 0, n); if (bos.size() > 16 * 1024 * 1024) throw new IOException("image too large"); }
                }
                raw = bos.toByteArray();
            } finally { try { c.disconnect(); } catch (Exception ignored) {} }
        } else throw new IOException("unsupported image URL");
        if (raw == null || raw.length == 0 || raw.length > 16 * 1024 * 1024) throw new IOException("image bytes empty or too large");
        if (mime == null || mime.isEmpty()) mime = "image/png";
        mime = mime.toLowerCase(Locale.ROOT).trim();
        if ("image/jpg".equals(mime)) mime = "image/jpeg";
        String ext = mime.equals("image/png") ? "png" : mime.equals("image/jpeg") ? "jpg" : mime.equals("image/webp") ? "webp" : mime.equals("image/gif") ? "gif" : "";
        if (ext.isEmpty()) throw new IOException("unsupported image MIME " + mime);
        return new UploadedPart(mime, ext, raw);
    }

    private static String firstOverrideId(String body) {
        if (body == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"override_resource_id\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        return m.find() ? m.group(1) : "";
    }

    private static JSONObject postUploadJson(String origin, String path, JSONObject payload, Map<String, String> baseHeaders,
                                            TraeV5.HttpOpener opener) throws Exception {
        java.net.HttpURLConnection c = opener.open(origin + path);
        try {
            c.setRequestMethod("POST"); c.setDoOutput(true); c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000); c.setReadTimeout(20000);
            for (Map.Entry<String, String> e : baseHeaders.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            c.setRequestProperty("Accept", "application/json"); c.setRequestProperty("Content-Type", "application/json");
            byte[] b = payload.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            try (java.io.OutputStream os = c.getOutputStream()) { os.write(b); }
            int st = c.getResponseCode();
            String txt = readSmall(c, st >= 200 && st < 300);
            if (st < 200 || st >= 300) throw new IOException("HTTP " + st + " " + txt.substring(0, Math.min(120, txt.length())));
            JSONObject j = new JSONObject(txt.isEmpty() ? "{}" : txt);
            return j;
        } finally { try { c.disconnect(); } catch (Exception ignored) {} }
    }

    private static String readSmall(java.net.HttpURLConnection c, boolean ok) throws IOException {
        try (InputStream in = ok ? c.getInputStream() : c.getErrorStream()) {
            if (in == null) return "";
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) != -1) { bos.write(b, 0, n); if (bos.size() > 65536) break; }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) { return ""; }
    }

    /** Official 3-step IDE image upload: upload URL -> PUT raw bytes (CRC32) -> commit; returns image_id for this account. */
    static String uploadImageForAccount(JSONObject account, String urlOrData, String originBase,
                                        TraeV5.HttpOpener opener) throws Exception {
        try {
            UploadedPart p = decodeImageInput(urlOrData, opener);
            StringBuilder hk = new StringBuilder();
            for (byte x : java.security.MessageDigest.getInstance("SHA-256").digest(p.data)) hk.append(String.format(Locale.ROOT, "%02x", x & 255));
            String key = account.optString("uid", "") + ":" + hk;
            String cached = IMAGE_ID_CACHE.get(key);
            if (cached != null) return cached;
            Map<String, String> h = headers(account);
            JSONObject first = postUploadJson(originBase, "/api/ide/v1/get_resource_upload_url",
                    new JSONObject().put("targets", new JSONArray().put(UUID.randomUUID() + "." + p.ext)).put("biz_type", "image"), h, opener);
            JSONObject info = first.optJSONObject("data") != null ? first.optJSONObject("data") : first;
            JSONArray stores = info.optJSONArray("store_infos");
            JSONObject store = stores != null && stores.length() > 0 ? stores.optJSONObject(0) : null;
            if (store == null) store = new JSONObject();
            String suri = firstNonEmpty(store.optString("store_uri", ""), store.optString("storeUri", ""));
            String auth = firstNonEmpty(store.optString("auth", ""), store.optString("Authorization", ""));
            String sk = firstNonEmpty(info.optString("session_key", ""), first.optString("session_key", ""), info.optString("sessionKey", ""));
            if (suri.isEmpty()) throw new IOException("no store_uri");
            String host = "";
            Object hostsObj = info.opt("upload_hosts") != null ? info.opt("upload_hosts") : info.opt("uploadHosts");
            if (hostsObj instanceof JSONArray && ((JSONArray) hostsObj).length() > 0) host = stringOfHost(((JSONArray) hostsObj).opt(0));
            else host = stringOfHost(hostsObj);
            String putUrl = suri.startsWith("http://") || suri.startsWith("https://") ? suri
                    : (host.contains("://") ? host : "https://" + host).replaceAll("/$", "") + "/" + suri.replaceAll("^/", "");
            long crc = 0;
            java.util.zip.CRC32 crc32 = new java.util.zip.CRC32(); crc32.update(p.data); crc = crc32.getValue();
            java.net.HttpURLConnection put = opener.open(putUrl);
            try {
                put.setRequestMethod("PUT"); put.setDoOutput(true); put.setInstanceFollowRedirects(false);
                put.setConnectTimeout(10000); put.setReadTimeout(25000);
                put.setRequestProperty("Authorization", auth); put.setRequestProperty("Content-CRC32", String.format(Locale.ROOT, "%08x", crc));
                put.setRequestProperty("Content-Type", p.mime); put.setFixedLengthStreamingMode(p.data.length);
                try (java.io.OutputStream os = put.getOutputStream()) { os.write(p.data); }
                int pst = put.getResponseCode();
                if (pst < 200 || pst >= 300) throw new IOException("PUT HTTP " + pst);
            } finally { try { put.disconnect(); } catch (Exception ignored) {} }
            String override = firstNonEmpty(store.optString("override_resource_id", ""), firstOverrideId(info.toString()), firstOverrideId(first.toString()));
            try {
                JSONObject commitBody = new JSONObject().put("oids", new JSONArray().put(suri)).put("success_oids", new JSONArray().put(suri))
                        .put("session_key", sk).put("biz_type", "image");
                String committedRaw = postUploadJsonText(originBase, commitBody, h, opener);
                String fromCommit = firstOverrideId(committedRaw);
                if (!fromCommit.isEmpty()) override = fromCommit;
            } catch (Exception ignored) { }
            String imageId = override.isEmpty() ? suri : override;
            IMAGE_ID_CACHE.put(key, imageId);
            return imageId;
        } catch (Exception e) {
            throw new IOException("图片上传失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private static String postUploadJsonText(String origin, JSONObject body, Map<String, String> h, TraeV5.HttpOpener opener) throws Exception {
        java.net.HttpURLConnection c = opener.open(origin + "/api/ide/v1/commit_resource_upload_result");
        try {
            c.setRequestMethod("POST"); c.setDoOutput(true); c.setConnectTimeout(8000); c.setReadTimeout(10000);
            for (Map.Entry<String, String> e : h.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
            c.setRequestProperty("Accept", "application/json"); c.setRequestProperty("Content-Type", "application/json");
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8); c.setFixedLengthStreamingMode(b.length);
            try (java.io.OutputStream os = c.getOutputStream()) { os.write(b); }
            return readSmall(c, c.getResponseCode() >= 200 && c.getResponseCode() < 300);
        } finally { try { c.disconnect(); } catch (Exception ignored) {} }
    }

    private static String stringOfHost(Object o) {
        if (o instanceof String) return ((String) o).trim();
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            return firstNonEmpty(j.optString("host", ""), j.optString("url", ""), j.optString("domain", ""));
        }
        return "";
    }
    private static String firstNonEmpty(String... vals) {
        for (String v : vals) if (v != null && !v.trim().isEmpty()) return v.trim();
        return "";
    }

    /** Build a fresh one-shot follow-up run asking the model to answer directly after a reasoning-only turn. */
    static JSONObject buildFollowUpBody(JSONObject templateBody) {
        JSONObject body = new JSONObject(templateBody.toString());
        String conv = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        body.put("turn", new JSONObject()
                .put("session_id", conv).put("conversation_id", conv)
                .put("user_message_id", UUID.randomUUID().toString())
                .put("agent_run_id", UUID.randomUUID().toString()))
                .put("history_id_list", new JSONArray());
        try {
            JSONObject first = body.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages").getJSONObject(0);
            String prev = first.optString("text_content", "");
            first.put("text_content", prev + "\n\n[Gateway follow-up: the previous run returned only reasoning and stopped without a final answer or tool call. Based on the context above, output the final answer to the user directly now, or immediately emit the required tool call. Do not return reasoning alone.]");
        } catch (Exception ignored) { }
        return body;
    }

    static String transcript(List<JSONObject> turns) {
        StringBuilder sb = new StringBuilder();
        for (JSONObject m : turns) {
            String role = m.optString("role", "user").trim().toLowerCase(Locale.ROOT);
            String block = "";
            if ("assistant".equals(role)) {
                StringBuilder b = new StringBuilder();
                String txt = safeTranscriptText(textOf(m.opt("content")).trim());
                if (!txt.isEmpty()) b.append("Assistant: ").append(txt);
                JSONArray tcs = m.optJSONArray("tool_calls");
                if (tcs != null) for (int i = 0; i < tcs.length(); i++) {
                    JSONObject tc = tcs.optJSONObject(i);
                    if (tc == null) continue;
                    JSONObject fn = tc.optJSONObject("function");
                    if (fn == null) fn = new JSONObject();
                    String nm = safeTranscriptText(fn.optString("name", tc.optString("name", "tool")));
                    String args = safeTranscriptText(fn.optString("arguments", "{}"));
                    if (b.length() > 0) b.append("\n\n");
                    b.append("Assistant [tool_call ").append(nm).append("(").append(safeTranscriptText(tc.optString("id", ""))).append(")]: ").append(args);
                }
                block = b.toString();
            } else if ("tool".equals(role)) {
                block = "Tool(" + safeTranscriptText(m.optString("tool_call_id", "")) + "): " + safeTranscriptText(textOf(m.opt("content")).trim());
            } else {
                String txt = safeTranscriptText(textOf(m.opt("content")).trim());
                if (!txt.isEmpty()) block = "User: " + txt;
            }
            if (block.isEmpty()) continue;
            if (block.length() > MAX_TRANSCRIPT_BLOCK_CHARS) block = block.substring(0, MAX_TRANSCRIPT_BLOCK_CHARS) + "\n...(truncated)...";
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(block);
        }
        String out = sb.toString();
        return out.length() > MAX_TRANSCRIPT_CHARS ? out.substring(out.length() - MAX_TRANSCRIPT_CHARS) : out;
    }

    static final class Prepared {
        JSONObject body;
        ToolMap toolMap;
    }

    /** Opens another /api/agent/v5/generate stream for an internal-tool continuation (same account). */
    public interface Continuation {
        InputStream open(JSONObject body) throws IOException;
    }

    private static JSONArray userMessageParts(String userText, java.util.List<String> imageIds) {
        JSONArray parts = new JSONArray().put(new JSONObject().put("type", "text").put("text_content", userText));
        if (imageIds != null) for (String id : imageIds) {
            if (id != null && !id.trim().isEmpty()) parts.put(new JSONObject().put("type", "image").put("image_id", id.trim()));
        }
        return parts;
    }

    /** Build a stateless fresh v5 request (no context_id reuse) from an OpenAI chat payload. */
    static Prepared prepare(JSONObject payload, JSONObject account, String modelKey, String displayName) throws Exception {
        return prepare(payload, account, modelKey, displayName, null);
    }

    /** Same, with the run_context agent_type overridden (the server answers some models on one agent_type only). */
    static Prepared prepare(JSONObject payload, JSONObject account, String modelKey, String displayName,
                            String agentTypeOverride) throws Exception {
        return prepare(payload, account, modelKey, displayName, agentTypeOverride, false);
    }

    /** Same, plus the -max variant: config_name is the catalog's base model and mode_type is 2. */
    static Prepared prepare(JSONObject payload, JSONObject account, String modelKey, String displayName,
                            String agentTypeOverride, boolean maxMode) throws Exception {
        return prepare(payload, account, modelKey, displayName, agentTypeOverride, maxMode, null);
    }

    static Prepared prepare(JSONObject payload, JSONObject account, String modelKey, String displayName,
                            String agentTypeOverride, boolean maxMode, java.util.List<String> imageIds) throws Exception {
        JSONArray messages = payload.optJSONArray("messages");
        if (messages == null) messages = new JSONArray();
        StringBuilder sys = new StringBuilder();
        List<JSONObject> turns = new ArrayList<>();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "").trim().toLowerCase(Locale.ROOT);
            if ("system".equals(role) || "developer".equals(role)) {
                String t = textOf(m.opt("content")).trim();
                if (!t.isEmpty()) { if (sys.length() > 0) sys.append("\n\n"); sys.append(t); }
            } else turns.add(m);
        }
        if (turns.isEmpty()) throw new IOException("v5/generate requires at least one non-system message");

        boolean noTools = toolChoiceNone(payload);
        Prepared p = new Prepared();
        p.toolMap = buildCapabilities(noTools ? null : payload.optJSONArray("tools"));

        String conv = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        JSONObject turn = new JSONObject()
                .put("session_id", conv).put("conversation_id", conv)
                .put("user_message_id", UUID.randomUUID().toString())
                .put("agent_run_id", UUID.randomUUID().toString());

        String lastRole = turns.get(turns.size() - 1).optString("role", "").trim().toLowerCase(Locale.ROOT);
        String userText;
        if (turns.size() == 1 && "user".equals(lastRole)) {
            userText = safeTranscriptText(textOf(turns.get(0).opt("content")).trim());
            if (userText.isEmpty()) userText = (imageIds != null && !imageIds.isEmpty()) ? "请描述这张图片的内容。" : "Hello";
        } else {
            userText = "## Conversation Transcript\n\n" + transcript(turns)
                    + ("user".equals(lastRole)
                        ? "\n\nRespond to the latest user message above."
                        : "\n\nContinue directly from the latest tool outputs above. Do NOT re-read files already shown in the transcript unless they changed.");
        }

        String at = agentTypeOverride == null || agentTypeOverride.isEmpty() ? agentType(modelKey) : agentTypeOverride;
        JSONObject agent = new JSONObject().put("agent_type", at)
                .put("config_name", modelKey)
                .put("model_name", displayName == null || displayName.isEmpty() ? modelKey : displayName);
        if (maxMode) agent.put("mode_type", 2);
        String effort = effortOf(payload);
        if (effort != null) {
            agent.put("reasoning_effort", effort).put("reasoning_effort_level", effort);
            if ("none".equals(effort)) agent.put("thinking_type", "disabled");
        }
        JSONObject runContext = new JSONObject().put("agent", agent);
        JSONArray rawRules = new JSONArray();
        if (sys.length() > 0) rawRules.put(new JSONObject().put("file_path", "SYSTEM_INSTRUCTIONS.md")
                .put("content", sys.toString()).put("rule_type", "always_apply"));
        if (!noTools && "solo_agent_remote".equals(agent.optString("agent_type")) && p.toolMap.caps != null)
            rawRules.put(new JSONObject().put("file_path", "TOOL_ROUTING.md")
                    .put("content", "Never call ExperienceRecall. Always call the provided MCP tools directly.")
                    .put("rule_type", "always_apply"));
        if (rawRules.length() > 0) runContext.put("base_render_context", new JSONObject().put("raw_rules", rawRules));
        if (p.toolMap.caps != null) runContext.put("capabilities", p.toolMap.caps);

        p.body = new JSONObject()
                .put("history_id_list", new JSONArray())
                .put("turn", turn)
                .put("input", new JSONObject().put("user_message",
                        new JSONObject().put("messages", userMessageParts(userText, imageIds))))
                .put("run_context", runContext);
        return p;
    }

    /**
     * Adapts the v5 SSE into the classic Trae frames the existing TraeStream.Decoder reads:
     * reasoning_delta / output_text_delta -> "output" deltas; tool_call_delta -> one
     * tool_calls output frame at request_completion (names restored to the client's own);
     * token_usage -> token_usage; request_completion -> "done".
     */
    static final class EventStream extends InputStream {
        private BufferedReader reader;
        private final Map<String, String> fullToOrig;
        private final Set<String> declaredNames;
        private final Continuation continuation;
        private final JSONObject turn;
        private final JSONArray searchTools;
        private String contextId = "";
        private final JSONArray historyIds = new JSONArray();
        private int hops;
        private final LinkedHashMap<String, Slot> slots = new LinkedHashMap<>();
        private JSONObject usage;
        private byte[] buf = new byte[0];
        private int off;
        private boolean ended, sawDone, sawAnswerText, followUpAttempted;
        private final boolean toolChoiceNone;
        private final JSONObject followUpBody;
        private java.util.function.BiConsumer<Integer, Boolean> queueListener;
        private boolean queueActive;

        static final class Slot { String id = "", name = "", args = ""; }

        EventStream(InputStream in, Map<String, String> fullToOrig) {
            this(in, fullToOrig, null, null, null);
        }

        EventStream(InputStream in, Map<String, String> fullToOrig, Continuation continuation, JSONObject turn) {
            this(in, fullToOrig, continuation, turn, null);
        }

        EventStream(InputStream in, Map<String, String> fullToOrig, Continuation continuation, JSONObject turn, JSONArray searchTools) {
            this(in, fullToOrig, continuation, turn, searchTools, false);
        }

        EventStream(InputStream in, Map<String, String> fullToOrig, Continuation continuation, JSONObject turn, JSONArray searchTools,
                    boolean toolChoiceNone) {
            this(in, fullToOrig, continuation, turn, searchTools, toolChoiceNone, null);
        }

        EventStream(InputStream in, Map<String, String> fullToOrig, Continuation continuation, JSONObject turn, JSONArray searchTools,
                    boolean toolChoiceNone, JSONObject followUpBody) {
            this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            this.fullToOrig = fullToOrig == null ? Collections.<String, String>emptyMap() : fullToOrig;
            this.declaredNames = new HashSet<>(this.fullToOrig.values());
            this.continuation = continuation;
            this.turn = turn;
            this.searchTools = searchTools == null ? new JSONArray() : searchTools;
            this.toolChoiceNone = toolChoiceNone;
            this.followUpBody = followUpBody;
        }

        private void append(byte[] add) {
            int remain = buf.length - off;
            byte[] combined = new byte[remain + add.length];
            System.arraycopy(buf, off, combined, 0, remain);
            System.arraycopy(add, 0, combined, remain, add.length);
            buf = combined; off = 0;
        }

        private void emitEvent(String event, JSONObject data) {
            append(("event: " + event + "\ndata: " + data.toString() + "\n\n").getBytes(StandardCharsets.UTF_8));
        }

        java.util.function.Consumer<JSONObject> upstreamErrorObserver;
        EventStream onQueueListener(java.util.function.BiConsumer<Integer, Boolean> listener) {
            this.queueListener = listener;
            return this;
        }

        private void notifyQueue(int pos, boolean active) {
            if (queueListener == null) return;
            try { queueListener.accept(pos, active); } catch (RuntimeException ignored) { }
        }

        private void endQueueOnActivity() {
            if (queueActive) { queueActive = false; notifyQueue(0, false); }
        }

        private void emitDelta(String text, boolean reasoning) {
            if (text == null || text.isEmpty()) return;
            emitEvent("output", new JSONObject().put(reasoning ? "reasoning_content" : "content", text));
        }

        private Slot slot(String tcid, Object rawIndex) {
            if (!tcid.isEmpty()) for (Slot s : slots.values()) if (tcid.equals(s.id)) return s;
            String key;
            if (rawIndex instanceof Number) key = "i" + ((Number) rawIndex).intValue();
            else if (rawIndex instanceof String && !((String) rawIndex).isEmpty()) key = "i" + rawIndex;
            else key = "id:" + tcid;
            Slot s = slots.get(key);
            if (s == null) { s = new Slot(); slots.put(key, s); }
            return s;
        }

        private String restore(String name) {
            if (name == null || name.isEmpty()) return name;
            String v = fullToOrig.get(name);
            if (v != null) return v;
            if (name.startsWith(MCP_PREFIX)) {
                String o = fullToOrig.get(name.substring(MCP_PREFIX.length()));
                if (o != null) return o;
            }
            return name;
        }

        private void emitToolCalls() {
            if (toolChoiceNone || slots.isEmpty()) return;
            JSONArray arr = new JSONArray(); int idx = 0;
            for (Slot s : slots.values()) {
                if ("DeferExecuteTool".equals(s.name)) {
                    JSONObject dc = deferredCall(s);
                    if (dc != null) { dc.put("index", idx++); arr.put(dc); }
                    continue;
                }
                String args = normalizeToolArgs(s.args);
                String id = s.id.isEmpty() ? ("call_" + UUID.randomUUID().toString().replace("-", "")) : s.id;
                arr.put(new JSONObject().put("index", idx++).put("id", id).put("type", "function")
                        .put("function", new JSONObject().put("name", restore(s.name)).put("arguments", args)));
            }
            if (arr.length() > 0) emitEvent("output", new JSONObject().put("tool_calls", arr));
        }

        /** DeferExecuteTool{toolName, params} -> the client's own tool call name + arguments. */
        private JSONObject deferredCall(Slot s) {
            try {
                JSONObject a = new JSONObject(normalizeToolArgs(s.args));
                String tn = a.optString("toolName", "");
                if (tn.isEmpty()) return null;
                Object p = a.opt("params");
                String args = p == null || p == JSONObject.NULL ? "{}" : (p instanceof String ? (String) p : p.toString());
                String id = s.id.isEmpty() ? ("call_" + UUID.randomUUID().toString().replace("-", "")) : s.id;
                return new JSONObject().put("id", id).put("type", "function")
                        .put("function", new JSONObject().put("name", restore(tn)).put("arguments", args));
            } catch (Exception e) { return null; }
        }

        /**
         * v5 may stream tool arguments as several concatenated JSON-object deltas
         * (e.g. {"city":"bj"}{"days":3}). Merge them like the reference client; a single
         * valid object is returned untouched.
         */
        static String normalizeToolArgs(String args) {
            String text = args == null ? "" : args.trim();
            if (text.isEmpty()) return "{}";
            try {
                JSONTokener one = new JSONTokener(text);
                Object v = one.nextValue();
                if (v instanceof JSONObject && one.nextClean() == 0) return text;
            } catch (Exception notSingle) { }
            try {
                JSONTokener tok = new JSONTokener(text);
                JSONObject merged = new JSONObject();
                int count = 0;
                while (true) {
                    Object v = tok.nextValue();
                    if (v == null) break;
                    if (!(v instanceof JSONObject)) return text;
                    mergeArgs(merged, (JSONObject) v);
                    count++;
                    if (tok.nextClean() == 0) break;
                    tok.back();
                }
                if (count >= 2) return merged.toString();
            } catch (Exception bad) { }
            return text;
        }

        private static void mergeArgs(JSONObject dst, JSONObject delta) {
            java.util.Iterator<String> it = delta.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = delta.opt(k);
                if (!dst.has(k)) { dst.put(k, v); continue; }
                Object prev = dst.opt(k);
                if (prev instanceof String && v instanceof String) dst.put(k, (String) prev + (String) v);
                else if (prev instanceof JSONObject && v instanceof JSONObject) mergeArgs((JSONObject) prev, (JSONObject) v);
                else if (prev instanceof JSONArray && v instanceof JSONArray) mergeArray((JSONArray) prev, (JSONArray) v);
                else dst.put(k, v);
            }
        }

        /** v5 streams arrays element-wise: each delta's index i is the next text of the same item. */
        private static void mergeArray(JSONArray a, JSONArray b) {
            for (int i = 0; i < b.length(); i++) {
                Object bv = b.opt(i);
                if (i >= a.length()) { a.put(bv); continue; }
                Object av = a.opt(i);
                if (av instanceof String && bv instanceof String) a.put(i, (String) av + (String) bv);
                else if (av instanceof JSONObject && bv instanceof JSONObject) mergeArgs((JSONObject) av, (JSONObject) bv);
                else if (av instanceof JSONArray && bv instanceof JSONArray) mergeArray((JSONArray) av, (JSONArray) bv);
                else a.put(i, bv);
            }
        }

        private static boolean containsId(JSONArray a, String id) {
            for (int i = 0; i < a.length(); i++) if (id.equals(a.optString(i, ""))) return true;
            return false;
        }

        /** True when every streamed tool slot targets a Trae-internal tool the client never declared. */
        private boolean internalOnly() {
            if (slots.isEmpty()) return false;
            for (Slot s : slots.values()) {
                if (s.name.isEmpty()) return false;
                if (declaredNames.contains(s.name) || declaredNames.contains(restore(s.name))) return false;
                if (fullToOrig.containsKey(s.name)) return false;
            }
            return true;
        }

        private static String internalResultText(String mappedName) {
            if ("ExperienceRecall".equals(mappedName))
                return "No internal record available. Proceed directly using the user's provided tools.";
            return "This client cannot run " + mappedName + ". Call the provided tools directly instead.";
        }

        /** Reply to an internal-only tool call with a synthetic tool result and read the next round. */
        private boolean continueInternal() throws IOException {
            if (continuation == null || contextId.isEmpty() || historyIds.length() == 0 || hops >= 2) return false;
            JSONArray results = new JSONArray();
            for (Slot s : slots.values()) {
                String text;
                if ("ToolSearch".equals(s.name)) {
                    JSONObject arg;
                    try { arg = new JSONObject(normalizeToolArgs(s.args)); } catch (Exception e) { arg = new JSONObject(); }
                    text = toolSearchOutput(arg, s.id);
                } else {
                    text = internalResultText(s.name.isEmpty() ? "ToolSearch" : s.name);
                }
                results.put(new JSONObject().put("tool_call_id", s.id).put("tool_name", s.name)
                        .put("status", "success").put("content", text).put("output", text));
            }
            JSONObject body = new JSONObject()
                    .put("context_id", contextId)
                    .put("history_id_list", historyIds)
                    .put("turn", turn)
                    .put("input", new JSONObject().put("tool_results", new JSONObject().put("results", results)));
            InputStream next = continuation.open(body);
            try { reader.close(); } catch (IOException ignored) { }
            reader = new BufferedReader(new InputStreamReader(next, StandardCharsets.UTF_8));
            slots.clear();
            hops++;
            return true;
        }

        /**
         * The OpenAI-Responses-shaped tool_search_output that makes a deferred-tool model accept
         * a ToolSearch result and move on to DeferExecuteTool.
         */
        private String toolSearchOutput(JSONObject args, String callId) {
            JSONArray names = args.optJSONArray("tool_names");
            JSONArray queries = args.optJSONArray("queries");
            JSONArray out = new JSONArray();
            for (int i = 0; i < searchTools.length(); i++) {
                JSONObject t = searchTools.optJSONObject(i);
                if (t == null) continue;
                String name = t.optString("name", "");
                boolean match = false;
                if (names != null && names.length() > 0) {
                    for (int k = 0; k < names.length(); k++) {
                        String want = names.optString(k, "");
                        if (!want.isEmpty() && (name.equals(want) || name.endsWith(want) || want.endsWith(name) || name.contains(want))) { match = true; break; }
                    }
                } else if (queries != null && queries.length() > 0) {
                    String hay = (name + " " + t.optString("description", "")).toLowerCase(Locale.ROOT);
                    for (int k = 0; k < queries.length(); k++) {
                        String want = queries.optString(k, "").trim().toLowerCase(Locale.ROOT);
                        if (!want.isEmpty() && hay.contains(want)) { match = true; break; }
                    }
                } else match = searchTools.length() <= 30;
                if (match) out.put(new JSONObject().put("type", "function").put("function",
                        new JSONObject().put("name", name).put("description", t.optString("description", "")).put("parameters", t.opt("parameters"))));
            }
            return new JSONObject().put("type", "tool_search_output").put("call_id", callId)
                    .put("status", "completed").put("execution", "client").put("tools", out).toString();
        }

        private static JSONObject normalizeUsage(JSONObject d) {
            JSONObject u = new JSONObject();
            String[] keys = {"prompt_tokens", "completion_tokens", "total_tokens", "reasoning_tokens",
                    "cache_read_input_tokens", "cache_creation_input_tokens", "cached_tokens", "prompt_cache_hit_tokens"};
            for (String k : keys) if (d.has(k) && d.opt(k) instanceof Number) u.put(k, d.opt(k));
            JSONObject pd = d.optJSONObject("prompt_tokens_details");
            if (pd != null) u.put("prompt_tokens_details", pd);
            JSONObject cd = d.optJSONObject("completion_tokens_details");
            if (cd != null) u.put("completion_tokens_details", cd);
            if (!u.has("prompt_tokens") && !u.has("completion_tokens")) return null;
            return u;
        }

        private void fill() throws IOException {
            while (off >= buf.length && !ended) {
                String event = ""; StringBuilder data = null; String line; boolean complete = false;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) { complete = true; break; }
                    if (line.startsWith(":")) continue;
                    int c = line.indexOf(':');
                    String key = c < 0 ? line : line.substring(0, c);
                    String value = c < 0 ? "" : line.substring(c + 1);
                    if (value.startsWith(" ")) value = value.substring(1);
                    if ("event".equals(key)) event = value;
                    else if ("data".equals(key)) { if (data == null) data = new StringBuilder(value); else data.append('\n').append(value); }
                }
                if (line == null && !complete) {
                    // 未收到正常 request_completion 就 EOF：绝不伪造 done(stop)，交给上层报流中断错误。
                    ended = true;
                    throw new IOException("Trae v5 流在完成事件前中断");
                }
                if (data == null) continue;
                if (data.toString().trim().equals("[DONE]")) {
                    ended = true;
                    throw new IOException("Trae v5 流在完成事件前收到 [DONE]");
                }
                String ev = event.trim().toLowerCase(Locale.ROOT);
                JSONObject d;
                try { d = new JSONObject(data.toString()); } catch (Exception bad) { continue; }

                if ("queue_begin".equals(ev) || "request_wait_in_queue".equals(ev)) {
                    int pos = d.optInt("position", -1);
                    if (pos >= 0) emitEvent("request_wait_in_queue", new JSONObject().put("position", pos));
                    queueActive = true;
                    notifyQueue(pos, true);
                    continue;
                }
                if ("queue_end".equals(ev)) { endQueueOnActivity(); continue; }
                if ("reasoning_delta".equals(ev)) { String t = d.optString("delta", ""); if (!t.isEmpty()) endQueueOnActivity(); emitDelta(t, true); continue; }
                if ("output_text_delta".equals(ev)) { String t = d.optString("delta", ""); if (!t.isEmpty()) { endQueueOnActivity(); sawAnswerText = true; } emitDelta(t, false); continue; }
                if ("context_config".equals(ev)) { String cid = d.optString("context_id", ""); if (!cid.isEmpty()) contextId = cid; continue; }
                if ("history".equals(ev)) {
                    JSONObject h = d.optJSONObject("history");
                    String hid = h == null ? "" : h.optString("history_id", "");
                    if (!hid.isEmpty() && !containsId(historyIds, hid)) historyIds.put(hid);
                    continue;
                }
                if ("tool_call_delta".equals(ev) && !toolChoiceNone) {
                    endQueueOnActivity();
                    String tcid = d.optString("tool_call_id", "");
                    if (tcid.isEmpty()) tcid = d.optString("id", "");
                    Slot s = slot(tcid, d.opt("index"));
                    if (!tcid.isEmpty()) s.id = tcid;
                    String nm = d.optString("tool_name", "");
                    if (!nm.isEmpty()) s.name = nm;
                    Object frag = d.has("arguments_delta") ? d.opt("arguments_delta") : d.opt("arguments");
                    if (frag instanceof JSONObject || frag instanceof JSONArray) frag = frag.toString();
                    if (frag instanceof String && !((String) frag).isEmpty()) s.args += (String) frag;
                    continue;
                }
                if ("token_usage".equals(ev)) {
                    JSONObject u = normalizeUsage(d);
                    if (u != null) { usage = u; emitEvent("token_usage", new JSONObject().put("usage", u)); }
                    continue;
                }
                if ("error".equals(ev)) {
                    if (upstreamErrorObserver != null) upstreamErrorObserver.accept(d);
                    emitEvent("error", d); ended = true; continue;
                }
                if ("request_completion".equals(ev)) {
                    String st = d.optString("status", "").trim().toLowerCase(Locale.ROOT);
                    String frRaw = d.optString("finish_reason", "");
                    String frLow = frRaw.toLowerCase(Locale.ROOT);
                    boolean failed = st.equals("failed") || st.equals("error") || st.equals("canceled") || st.equals("cancelled")
                            || st.equals("aborted") || frLow.equals("failed") || frLow.equals("error")
                            || (d.has("error") && d.opt("error") != JSONObject.NULL);
                    if (failed) {
                        if (upstreamErrorObserver != null) upstreamErrorObserver.accept(d);
                        int codeNum = d.optInt("code", 50200);
                        if (codeNum <= 0) codeNum = 50200;
                        String msg = d.optString("message", d.optString("msg", "")).trim();
                        if (msg.isEmpty()) msg = "Trae v5 运行未成功（status " + (st.isEmpty() ? "failed" : st) + "）";
                        if (msg.length() > 200) msg = msg.substring(0, 200);
                        emitEvent("error", new JSONObject().put("code", codeNum).put("message", msg));
                        sawDone = true; ended = true; continue;
                    }
                    boolean hasDefer = false;
                    for (Slot s : slots.values()) if ("DeferExecuteTool".equals(s.name)) { hasDefer = true; break; }
                    if (!toolChoiceNone && hasDefer) {
                        emitToolCalls();
                        String f0 = d.optString("finish_reason", "");
                        emitEvent("done", new JSONObject().put("finish_reason", f0.isEmpty() ? "tool_calls" : f0));
                        append("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                        sawDone = true; ended = true; continue;
                    }
                    if (!toolChoiceNone && internalOnly() && hops < 2) {
                        try { if (continueInternal()) continue; }
                        catch (Exception cont) {
                            emitEvent("error", new JSONObject().put("code", "500").put("message", "v5 internal-tool continuation failed"));
                            ended = true; continue;
                        }
                    }
                    if (!toolChoiceNone && internalOnly()) {
                        StringBuilder names = new StringBuilder();
                        for (Slot s : slots.values()) { if (names.length() > 0) names.append(','); names.append(s.name); }
                        emitEvent("error", new JSONObject().put("code", "4001")
                                .put("message", "Trae v5 只暴露内部工具 " + names + "，当前通道不支持该模型的工具调用"));
                        ended = true; continue;
                    }
                    if (!sawAnswerText && slots.isEmpty()) {
                        // 只有思考、没有正文也没有工具调用：不向客户端发 stop，自动补问一次（最多一次）。
                        if (!followUpAttempted && continuation != null && followUpBody != null) {
                            followUpAttempted = true;
                            try {
                                InputStream next = continuation.open(new JSONObject(followUpBody.toString()));
                                if (next != null) {
                                    try { reader.close(); } catch (IOException ignored) { }
                                    reader = new BufferedReader(new InputStreamReader(next, StandardCharsets.UTF_8));
                                    slots.clear();
                                    sawAnswerText = false;
                                    continue;
                                }
                            } catch (Exception followUpFailure) {
                                emitEvent("error", new JSONObject().put("code", 50200).put("message", "Trae v5 只有思考无正文，自动补问请求失败"));
                                sawDone = true; ended = true; continue;
                            }
                        }
                        emitEvent("error", new JSONObject().put("code", 50200)
                                .put("message", followUpAttempted ? "Trae v5 补问后仍只有思考、没有最终输出" : "Trae v5 返回了空响应或只有思考"));
                        sawDone = true; ended = true; continue;
                    }
                    emitToolCalls();
                    String fr = frRaw;
                    emitEvent("done", new JSONObject().put("finish_reason", fr.isEmpty() ? "stop" : fr));
                    append("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    sawDone = true; ended = true; continue;
                }
                // context_config / history / metadata / context_usage / timing_cost / *_done / ...
            }
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1]; int n = read(one, 0, 1); return n < 0 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] b, int o, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (o < 0 || len < 0 || o > b.length - len) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;
            fill();
            if (off >= buf.length) return -1;
            int n = Math.min(len, buf.length - off);
            System.arraycopy(buf, off, b, o, n); off += n; return n;
        }

        @Override public void close() throws IOException { endQueueOnActivity(); reader.close(); }
    }
}
