package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WPS Comate 反代策略（纯函数，无网络、无 I/O）。
 *
 * <p>移植自 {@code dsh-connect-comate}（MIT，DiEr-TouShou）的 upstream / multimodal /
 * title-fix / bridge 四个模块。原项目在桌面端以「安全 loopback shim」形态把本机已登录的
 * WPS Comate 账号接入 DSH；手机端没有桌面端登录态可读，所以这里只保留反代真正需要的
 * 那部分：把 All In 收到的 OpenAI 兼容请求整理成 llmproxy 认的请求体，并给失败归类。
 *
 * <p>上游事实（2026-09 原项目本机实测）：
 * <ul>
 *   <li>端点 {@code https://comate.wps.cn/llmproxy/v1/user/chat/completions}，OpenAI 兼容 SSE；</li>
 *   <li>鉴权是 {@code Cookie: wps_sid=…}（桌面端还会带 Authorization，但 apiKey 是占位符）；</li>
 *   <li>附加头 {@code X-Comate-Scene / X-Comate-Version / X-Request-Id / X-Session-Id}；</li>
 *   <li>网关只认真 base64 的 {@code image_url} 对象形状，裸字符串会被静默丢弃。</li>
 * </ul>
 *
 * <p>本类只做「把静默失败变成能用的请求」与「把上游报错翻成可操作的中文」，不猜测任何
 * 未验证的上游行为；模型目录不在这里生成（Comate 没有远端目录接口，模型 ID 由用户维护）。
 */
final class ComateUpstream {
    private ComateUpstream() {}

    /** 官方站点；用于 Origin / Referer，不参与路由。 */
    static final String ORIGIN = "https://comate.wps.cn";
    /** 官方根地址（config 的 baseUrl 默认值，也是文档里的口径）。 */
    static final String BASE_URL = "https://comate.wps.cn/llmproxy/v1/user";
    /** 与桌面端同一客户端标识，避免上游按 UA 分流。 */
    static final String USER_AGENT = "WPSComate/2.0 (compatible; dsh-connect-comate)";
    /** 桌面端 sdk-v2-adapter 报的场景与版本（原项目 README 标注为待实机复核的第一项）。 */
    static final String SCENE = "localChat";
    static final String VERSION = "2.0";
    /** 原项目默认输出预算；Comate 配置不暴露 max output 字段。 */
    static final int DEFAULT_MAX_TOKENS = 32000;
    /** 标题请求的预算下限（原项目真机验证 1024 足够）。 */
    static final int TITLE_MAX_TOKENS = 1024;
    static final int MAX_COOKIE_CHARS = 4096;
    static final int MAX_MODEL_CHARS = 256;

    /** 上游认的图片类型（桌面端 SUPPORTED_IMAGE_MIME_TYPES）。集合外的类型会得到空正文。 */
    private static final Set<String> SUPPORTED_IMAGE_MIME_TYPES = new HashSet<String>(Arrays.asList(
            "image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp", "image/x-icon", "image/avif"));

    /** {@code data:image/*;base64,<http(s) URL>} —— 假 base64 套 URL，取回真实 URL。 */
    private static final Pattern FAKE_BASE64_IMAGE_URL = Pattern.compile(
            "^data:image/[^;,\\s]+(?:;[^,]*)*;base64,(https?://.*)$", Pattern.CASE_INSENSITIVE);
    /** {@code data:<mime>;<params>,<payload>}。 */
    private static final Pattern DATA_URL = Pattern.compile(
            "^data:([a-z0-9.+-]+/[a-z0-9.+-]+)((?:;[^,]*)*),([\\s\\S]*)$", Pattern.CASE_INSENSITIVE);
    /** DSH 标题请求的 system 文案片段。 */
    private static final Pattern TITLE_SYSTEM = Pattern.compile("create\\s+a\\s+concise\\s+title", Pattern.CASE_INSENSITIVE);

    /** 额度不足标记（ASCII 小写 + 中文原文）。 */
    private static final String[] HARD_CREDIT_MARKERS = {
            "insufficient credit", "no credit", "credit exhausted", "out of credit",
            "quota exceeded", "quota exhaust", "payment required", "credit not enough",
            "not enough credit", "积分不足", "额度不足", "余额不足", "积分用完", "额度用尽", "没有积分"};
    /** 登录态失效标记。 */
    private static final String[] SESSION_DEAD_MARKERS = {
            "Offline user session not found", "12153", "session expired", "not logged in", "unauthorized"};

    /** 一次图片整理看到/改动的数量，仅供诊断与测试。 */
    static final class ImageStats {
        int seen, repaired, stripped, dropped;
        JSONObject toJson() {
            return new JSONObject().put("seen", seen).put("repaired", repaired)
                    .put("stripped", stripped).put("dropped", dropped);
        }
    }

    /** prepareChat 的结果：整理后的请求体与诊断计数。 */
    static final class Prepared {
        final JSONObject payload;
        final ImageStats images;
        Prepared(JSONObject payload, ImageStats images) { this.payload = payload; this.images = images; }
    }

    /** 失败分类；status 是给客户端的建议 HTTP 状态，type 是 OpenAI 风格错误类型。 */
    static final class Failure {
        final String kind, message, type;
        final int status, upstreamStatus;
        Failure(String kind, String message, String type, int status, int upstreamStatus) {
            this.kind = kind; this.message = message; this.type = type;
            this.status = status; this.upstreamStatus = upstreamStatus;
        }
    }

    // ===================== Cookie（wps_sid） =====================

    /**
     * 把用户粘贴的凭据归一成 Cookie 头的值。
     *
     * <p>接受三种写法：完整 Cookie 串（{@code a=b; wps_sid=…}）、{@code wps_sid=…}、以及
     * 只复制了值的裸 {@code wps_sid}。带 {@code Cookie:} 前缀也能识别。只做形状校验，
     * 不联网验证；验证要花一次真实请求，交给用户第一次调用或模型测试。
     */
    static String normalizeCookie(String raw) {
        if (raw == null) throw new IllegalArgumentException("请粘贴 wps_sid Cookie");
        String value = raw.trim();
        if (value.regionMatches(true, 0, "cookie:", 0, 7)) value = value.substring(7).trim();
        if (value.isEmpty()) throw new IllegalArgumentException("wps_sid Cookie 不能为空");
        if (value.length() > MAX_COOKIE_CHARS) throw new IllegalArgumentException("Cookie 过长（上限 " + MAX_COOKIE_CHARS + " 字符）");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c > 0x7e) throw new IllegalArgumentException("Cookie 只能包含单行 ASCII，请重新复制");
        }
        if (value.indexOf('=') >= 0) return value;
        return "wps_sid=" + value;
    }

    /** 面板/日志用的脱敏摘要：只暴露 Cookie 里有哪些键，不暴露值。 */
    static String describeCookie(String cookie) {
        if (cookie == null || cookie.isEmpty()) return "未配置";
        List<String> names = new ArrayList<String>();
        for (String part : cookie.split(";")) {
            int at = part.indexOf('=');
            String name = (at > 0 ? part.substring(0, at) : part).trim();
            if (!name.isEmpty() && !names.contains(name)) names.add(name);
        }
        return names.isEmpty() ? "已配置" : "已配置（" + names.size() + " 个键）";
    }

    // ===================== 请求体整理 =====================

    /**
     * 把客户端请求整理成 Comate llmproxy 认的形状。
     *
     * <p>五件事，全部来自原项目实测：强制 {@code stream:true}（桌面端只走 SSE）、
     * {@code developer} 角色改写为 {@code system}、{@code tool_choice} 压平成字符串、
     * 图片内容块整形（见 {@link #sanitizeImages}）、标题请求的预算下限。
     *
     * @param payload 网关已填好 upstream 模型名的请求体（不会被原地修改）
     * @param allowTitleBudgetRaise Guard 关闭时才允许把标题请求的 max_tokens 提到 1024；
     *                              Guard 开启时预算由本地 Guard 说了算
     */
    static Prepared prepareChat(JSONObject payload, boolean allowTitleBudgetRaise) {
        JSONObject out = new JSONObject(payload.toString());
        out.put("stream", true);
        JSONArray messages = out.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject message = messages.optJSONObject(i);
                if (message != null && "developer".equals(message.optString("role", ""))) message.put("role", "system");
            }
        }
        normalizeToolChoice(out);
        ImageStats stats = new ImageStats();
        if (messages != null) sanitizeImages(messages, stats);
        if (allowTitleBudgetRaise) applyTitleBudget(out, messages);
        return new Prepared(out, stats);
    }

    /**
     * OpenAI 的 {@code tool_choice} 有对象写法（{@code {type:function,function:{name}}}），
     * Comate 网关只认字符串；{@code none} 连 tools 一起去掉。逐条对应原项目
     * {@code normalizeToolChoice}。
     */
    static void normalizeToolChoice(JSONObject body) {
        if (!body.has("tool_choice")) return;
        Object choice = body.opt("tool_choice");
        if (choice instanceof String) {
            if ("none".equalsIgnoreCase(((String) choice).trim())) {
                body.remove("tool_choice");
                body.remove("tools");
                body.remove("functions");
            }
            return;
        }
        if (choice instanceof JSONObject) {
            JSONObject wrapped = (JSONObject) choice;
            String type = wrapped.optString("type", "").trim().toLowerCase(Locale.ROOT);
            if ("none".equals(type)) {
                body.remove("tool_choice");
                body.remove("tools");
                body.remove("functions");
            } else if ("auto".equals(type) || "required".equals(type)) {
                body.put("tool_choice", type);
            } else if ("function".equals(type)) {
                JSONObject fn = wrapped.optJSONObject("function");
                String name = fn == null ? "" : fn.optString("name", "");
                if (name.isEmpty()) name = wrapped.optString("name", "");
                name = name.trim();
                body.put("tool_choice", name.isEmpty() ? "auto" : name);
            } else {
                body.remove("tool_choice");
            }
            return;
        }
        body.remove("tool_choice");
    }

    /**
     * 图片内容块整形（原项目 multimodal 的三种「静默失败 → 可用请求」）：
     * 裸字符串 {@code image_url} 归一成对象、假 base64 前缀剥回 URL、
     * 网关不认的媒体类型换成一条文字说明（否则正文为空，用户拿不到任何理由）。
     */
    static void sanitizeImages(JSONArray messages, ImageStats stats) {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            Object content = message.opt("content");
            if (!(content instanceof JSONArray)) continue;
            JSONArray parts = (JSONArray) content;
            for (int p = 0; p < parts.length(); p++) {
                JSONObject part = parts.optJSONObject(p);
                if (part == null) continue;
                String type = part.optString("type", "");
                boolean imageUrl = "image_url".equals(type);
                boolean inputImage = "input_image".equals(type);
                if (!imageUrl && !inputImage) continue;
                stats.seen++;
                Object raw = part.opt("image_url");
                String source = null;
                if (raw instanceof String) {
                    source = (String) raw;
                    stats.repaired++;
                } else if (raw instanceof JSONObject) {
                    source = ((JSONObject) raw).optString("url", "");
                } else if (inputImage) {
                    source = part.optString("image_url", "");
                    if (source.isEmpty()) source = part.optString("url", "");
                    stats.repaired++;
                }
                String verdict = imageSource(source);
                if (verdict == null) {
                    stats.dropped++;
                    parts.put(p, new JSONObject().put("type", "text")
                            .put("text", "[image omitted: unusable or unsupported image source]"));
                    continue;
                }
                if (!verdict.equals(source)) stats.stripped++;
                JSONObject image = new JSONObject().put("url", verdict);
                if (inputImage) stats.repaired++;
                parts.put(p, new JSONObject().put("type", "image_url").put("image_url", image));
            }
        }
    }

    /** 一张图片源是否可用；返回要发送的 URL，或 null 表示应当替换成文字。 */
    private static String imageSource(String source) {
        if (source == null) return null;
        String value = source.trim();
        if (value.isEmpty()) return null;
        Matcher fake = FAKE_BASE64_IMAGE_URL.matcher(value);
        if (fake.matches()) value = fake.group(1).trim();
        if (value.startsWith("http://") || value.startsWith("https://")) return value;
        Matcher data = DATA_URL.matcher(value);
        if (!data.matches()) return null;
        String mime = data.group(1).toLowerCase(Locale.ROOT);
        if (!SUPPORTED_IMAGE_MIME_TYPES.contains(mime)) return null;
        if (data.group(3).trim().isEmpty()) return null;
        return value;
    }

    /** 标题请求预算下限：只认 system 里的固定文案，普通任务一字不动。 */
    private static void applyTitleBudget(JSONObject body, JSONArray messages) {
        if (messages == null) return;
        boolean title = false;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || !"system".equals(message.optString("role", ""))) continue;
            if (TITLE_SYSTEM.matcher(messageText(message.opt("content"))).find()) { title = true; break; }
        }
        if (!title) return;
        Object raw = body.opt("max_tokens");
        long current = raw instanceof Number ? ((Number) raw).longValue() : 0L;
        if (current <= 0 || current >= TITLE_MAX_TOKENS) return;
        body.put("max_tokens", TITLE_MAX_TOKENS);
    }

    /** 消息 content 可能是字符串或内容块数组，统一取文本。 */
    static String messageText(Object content) {
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            StringBuilder text = new StringBuilder();
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part != null && "text".equals(part.optString("type", ""))) text.append(part.optString("text", ""));
            }
            return text.toString();
        }
        return "";
    }

    // ===================== 请求头 =====================

    /**
     * 每次请求都带上的固定头；Request/Session Id 每条请求独立。
     *
     * <p>不发 {@code Origin}：Android 的 HttpURLConnection 把 Origin 列为受限头，
     * 设了也会被静默丢弃（原项目用 fetch 才会真的发出去），与其留一个「以为发了」
     * 的假象，不如只发上游同样接受、且这里真实生效的 Referer。
     */
    static void applyHeaders(java.net.URLConnection conn, String cookie) {
        String requestId = UUID.randomUUID().toString();
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Referer", ORIGIN + "/");
        conn.setRequestProperty("X-Comate-Scene", SCENE);
        conn.setRequestProperty("X-Comate-Version", VERSION);
        conn.setRequestProperty("X-Request-Id", requestId);
        conn.setRequestProperty("X-Session-Id", requestId);
        conn.setRequestProperty("Cookie", cookie);
    }

    // ===================== 失败分类 =====================

    /** 按 HTTP 状态与正文片段给上游失败归类（与 upstream.ts 的 classifyUpstreamError 一致）。 */
    static Failure classify(int status, String body) {
        String text = body == null ? "" : body;
        String lower = text.toLowerCase(Locale.ROOT);
        if (status == 402 || containsAny(lower, text, HARD_CREDIT_MARKERS)) {
            return new Failure("hard_credit", "WPS Comate 积分或额度不足，请到 Comate 侧确认账户余额", "insufficient_quota", 402, status);
        }
        if (containsAny(lower, text, SESSION_DEAD_MARKERS)) {
            return new Failure("session_dead", "WPS Comate 登录态已失效：请重新获取 wps_sid 并更新账号", "authentication_error", 401, status);
        }
        // 反代只有 Cookie 一种凭据：401 就是登录态问题。上游报错体常常被网关的脱敏层
        // 换成占位（标记读不到），所以状态码本身也作为判据。
        if (status == 401) {
            return new Failure("session_dead", "WPS Comate 登录态已失效：请重新获取 wps_sid 并更新账号", "authentication_error", 401, status);
        }
        if (status == 429) {
            return new Failure("soft_rate", "WPS Comate 触发限流，请稍后重试", "rate_limit_error", 429, status);
        }
        if (status == 404) {
            return new Failure("not_found", "WPS Comate 未找到该模型或接口（HTTP 404）", "not_found", 404, status);
        }
        if (status >= 500) {
            return new Failure("server", "WPS Comate 上游服务异常（HTTP " + status + "）", "upstream_error", status, status);
        }
        if (status >= 400) {
            return new Failure("client", "WPS Comate 拒绝了该请求（HTTP " + status + "）", "invalid_request_error", status, status);
        }
        return new Failure("client", "WPS Comate 请求失败（HTTP " + status + "）", "invalid_request_error", status, status);
    }

    private static boolean containsAny(String lower, String original, String[] markers) {
        for (String marker : markers) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT)) || original.contains(marker)) return true;
        }
        return false;
    }

    /** 客户端可见的错误体；只放本地的中文提示，绝不回显上游正文（可能带凭据片段）。 */
    static JSONObject errorJson(Failure failure) {
        return new JSONObject().put("error", new JSONObject()
                .put("message", failure.message)
                .put("type", failure.type)
                .put("code", failure.kind)
                .put("upstream_status", failure.upstreamStatus));
    }

    // ===================== 模型清单 =====================

    /**
     * 解析用户粘贴的模型清单（每行一个，也接受逗号/分号分隔）。
     * Comate 的模型 ID 形如 {@code 41000207/deepseek/deepseek-v4-flash//public}，
     * 账号/地区不同会变，所以不内置静态表。内部空白一律拒绝，避免把写错的 ID
     * 悄悄拆成两个能“入库”的名字。
     */
    static JSONArray parseModels(String text) {
        JSONArray models = new JSONArray();
        if (text == null) return models;
        Set<String> seen = new LinkedHashSet<String>();
        for (String token : text.split("[\\r\\n,;]+")) {
            String id = token.trim();
            if (id.isEmpty()) continue;
            if (id.length() > MAX_MODEL_CHARS) throw new IllegalArgumentException("模型 ID 过长：" + id.substring(0, 32) + "…");
            for (int i = 0; i < id.length(); i++) {
                char c = id.charAt(i);
                if (c <= 0x20 || c == 0x7f) throw new IllegalArgumentException("模型 ID 不可包含空白或控制字符");
            }
            if (id.startsWith("/") || id.indexOf('?') >= 0 || id.indexOf('#') >= 0) {
                throw new IllegalArgumentException("模型 ID 无效：" + id);
            }
            if (seen.add(id)) models.put(id);
        }
        return models;
    }

    /** 账号显示名缺省值：优先账号名，其次 Cookie 的键数摘要，最后固定名。 */
    static String accountLabel(String name, String cookie) {
        if (name != null && !name.trim().isEmpty() && !"免Key账号".equals(name.trim())) return name.trim();
        return "WPS Comate";
    }

    /** 供 dashboard 的模型清单展示：去重并保持顺序。 */
    static List<String> uniqueModels(JSONArray models) {
        List<String> list = new ArrayList<String>();
        if (models == null) return list;
        Set<String> seen = new LinkedHashSet<String>();
        for (int i = 0; i < models.length(); i++) {
            String id = models.optString(i, "").trim();
            if (!id.isEmpty() && seen.add(id)) list.add(id);
        }
        return list;
    }

    /** JSONObject 里是否有该键且非 null（json 库的 has 对显式 null 也返回 true）。 */
    static boolean present(JSONObject object, String key) {
        if (object == null || !object.has(key)) return false;
        Object value = object.opt(key);
        return value != null && value != JSONObject.NULL;
    }

    /** 迭代键，保持插入顺序（json 库的实现顺序）。 */
    static List<String> keys(JSONObject object) {
        List<String> list = new ArrayList<String>();
        if (object == null) return list;
        for (Iterator<String> it = object.keys(); it.hasNext(); ) list.add(it.next());
        return list;
    }
}
