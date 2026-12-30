package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONArray;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Request headers for the two fixed WorkBuddy chat endpoints. */
public final class WorkBuddyPolicy {
    static final String CN_APP="5.13.2", CN_CLI="2.185.0";
    static final String AI_APP="5.12.5", AI_CLI="2.181.0";
    static final String AI_BUILD_COMMIT="fa32a818e8923b79bf4e17240ef9391f9ed128cb";
    static final String AI_BUILD_DATE="2026-12-14T16:40:20.316Z";
    static final String CLIENT_PLATFORM="macos";
    static final String STAINLESS_PACKAGE_VERSION="7.39.0";
    static final String STAINLESS_OS="MacOS";
    static final String STAINLESS_ARCH="arm64";
    static final String STAINLESS_RUNTIME_VERSION="v22.21.1";
    // ===== 国内版官方 Linux 客户端身份（WorkBuddy 5.11.8 / CLI 2.176.0）=====
    // 官方 Linux 版没有图灵盾设备令牌（SDK 只编译 macOS/Windows），上游靠
    // X-Client-Platform: linux + SDK 报错原文识别这类客户端。继续自称 macOS 5.13.2
    // 却不带设备令牌，就是「设备令牌丢失的可疑桌面端」。可在
    // providers[workbuddy].clientPlatform="macos" 关掉这项实验。
    static volatile boolean CN_LINUX_IDENTITY = true;
    static final String CN_LINUX_APP="5.11.8", CN_LINUX_CLI="2.176.0";
    static final String CN_LINUX_UA="WorkBuddy/"+CN_LINUX_APP+" WorkBuddy/"+CN_LINUX_APP+" CLI/"+CN_LINUX_CLI;
    static final String CN_LINUX_DEVICE_ERROR="Turing SDK is only supported on desktop macOS and Windows (curre";
    static final String CN_LINUX_HOST="www.workbuddy.cn";
    static final String CN_LINUX_SDK_VERSION="6.25.0";
    static final String CN_LINUX_STAINLESS_OS="Linux", CN_LINUX_STAINLESS_ARCH="x64";
    static void setCnLinuxIdentity(boolean on) { CN_LINUX_IDENTITY = on; }
    /** 官方 agent-harness 的 acp-connection-id：进程内固定的一条 UUIDv7 连接标识。 */
    static final String ACP_CONNECTION_ID = uuidV7();
    static String uuidV7() {
        long ms = System.currentTimeMillis();
        byte[] b = new byte[16]; new SecureRandom().nextBytes(b);
        b[0]=(byte)(ms>>>40); b[1]=(byte)(ms>>>32); b[2]=(byte)(ms>>>24);
        b[3]=(byte)(ms>>>16); b[4]=(byte)(ms>>>8); b[5]=(byte)ms;
        b[6]=(byte)((b[6]&0x0f)|0x70); b[8]=(byte)((b[8]&0x3f)|0x80);
        StringBuilder s=new StringBuilder(36);
        for(int i=0;i<16;i++) {
            if(i==4||i==6||i==8||i==10) s.append('-');
            s.append(String.format(Locale.ROOT,"%02x",b[i]&255));
        }
        return s.toString();
    }
    static final String CN_CHECKIN_UA="Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) WorkBuddy/"+CN_APP+" Chrome/138.0.7204.251 Electron/37.10.3 Safari/537.36";
    static final String AI_ELECTRON_UA="Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) WorkBuddyAI/5.12.5 workbuddy-ai/5.12.5 Chrome/138.0.7204.251 Electron/37.10.3 Safari/537.36";
    static String app(boolean ai) { return ai ? AI_APP : CN_APP; }
    /** 国内版 Turing Shield 设备风控头：一设备一账号一值，有则注入、无则降级，海外版不产该头。 */
    static String deviceToken(JSONObject account) {
        if (account == null) return "";
        String token = account.optString("deviceToken", "").trim();
        if (token.isEmpty()) token = account.optString("device_token", "").trim();
        return token.length() >= 32 && token.length() <= 4096 && safe(token) ? token : "";
    }
    static String agent(boolean ai) {
        return "WorkBuddy/"+app(ai)+" "+(ai?"workbuddy-ai":"WorkBuddy")+"/"+app(ai)+" CLI/"+(ai?AI_CLI:CN_CLI);
    }
    /** 后台服务（登录、刷新令牌、上报）的官方 UA：<app>/<ver> <app>/<ver> CLI/<cli>。 */
    static String daemonUserAgent(boolean ai) {
        String app=ai?"workbuddy-ai":"WorkBuddy";
        return app+"/"+app(ai)+" "+app+"/"+app(ai)+" CLI/"+(ai?AI_CLI:CN_CLI);
    }
    /** 官方内置 CLI 自动补齐的请求体字段；客户端已有的字段原样保留。 */
    static void injectOfficialBodyFields(JSONObject payload, boolean ai) {
        if(payload==null)return;
        if(!payload.has("cache_retention"))payload.put("cache_retention","long");
        if(!payload.has("reasoning_summary")&&hasReasoningEffort(payload))payload.put("reasoning_summary","auto");
        JSONArray messages=payload.optJSONArray("messages");
        if(messages==null)return;
        JSONObject extra=payload.optJSONObject("extra_vars");
        if(extra==null)extra=new JSONObject();
        if(!extra.has("harnessMetadata")) {
            JSONObject meta=new JSONObject().put("schemaVersion",1)
                    .put("harnessVersion",ai?AI_CLI:CN_CLI).put("stepIndex",0)
                    .put("agent",new JSONObject().put("depth",0));
            extra.put("harnessMetadata",meta.toString());
        }
        if(!extra.has("initiator")&&messages.length()>0) {
            JSONObject last=messages.optJSONObject(messages.length()-1);
            if(last!=null&&"user".equals(last.optString("role","")))extra.put("initiator","user");
        }
        payload.put("extra_vars",extra);
    }
    private static boolean hasReasoningEffort(JSONObject payload) {
        if(payload.opt("reasoning_effort") instanceof String)return true;
        JSONObject reasoning=payload.optJSONObject("reasoning");
        return reasoning!=null&&reasoning.opt("effort") instanceof String;
    }
    private static final byte[] SALT = new byte[32];
    static { new SecureRandom().nextBytes(SALT); }
    private WorkBuddyPolicy() {}

    /** 官方桌面端后台 AuthService（额度查询、签到）的请求头族；axios UA，不走请求框架。 */
    static Map<String,String> authServiceHeaders(String provider, JSONObject account) {
        boolean ai="workbuddy-ai".equals(provider);
        if(!ai && !"workbuddy".equals(provider))return Collections.emptyMap();
        String key=account==null?"":account.optString("access",account.optString("token","")).trim();
        if(!safe(key))return Collections.emptyMap();
        String uid=accountHeaderValue(account,"uid");
        Map<String,String> out=new LinkedHashMap<>();
        out.put("Accept","application/json");
        out.put("Accept-Encoding","identity");
        out.put("Content-Type","application/json");
        out.put("X-Request-ID",UUID.randomUUID().toString().replace("-",""));
        out.put("User-Agent","axios/1.16.1");
        out.put("Authorization","Bearer "+key);
        if(!uid.isEmpty())out.put("X-User-Id",uid);
        try{String enterprise=WorkBuddyLogin.enterpriseValue(account);if(!enterprise.isEmpty()){out.put("X-Enterprise-Id",enterprise);out.put("X-Tenant-Id",enterprise);}}
        catch(IOException invalid){return Collections.emptyMap();}
        String domain=ai?"www.workbuddy.ai":accountHeaderValue(account,"domain");
        if(!domain.isEmpty())out.put("X-Domain",domain);
        boolean linux=!ai && CN_LINUX_IDENTITY;
        out.put("X-Client-Version",linux?CN_LINUX_APP:app(ai));
        out.put("X-Client-Platform",linux?"linux":CLIENT_PLATFORM);
        out.put("X-Client-Product",ai?"workbuddy-ai":"WorkBuddy");
        if(!ai) {
            String dev=WorkBuddyPolicy.deviceToken(account);
            if(!dev.isEmpty()) out.put("X-Device-Token",dev);
            else if(linux) out.put("X-Device-Token-Error",CN_LINUX_DEVICE_ERROR);
        }
        return out;
    }

    /** Account catalog authentication shares the selected account's scope, never client headers. */
    public static Map<String,String> catalogHeaders(String provider,String url,String credential,JSONObject account) {
        boolean ai="workbuddy-ai".equals(provider);
        if(!ai && !"workbuddy".equals(provider))return Collections.emptyMap();
        String host=ai?"www.workbuddy.ai":"copilot.tencent.com";
        try {
            URI u=new URI(url);
            if(!"https".equalsIgnoreCase(u.getScheme()) || !host.equalsIgnoreCase(u.getHost()) || u.getPort()!=-1
                    || u.getRawUserInfo()!=null || u.getRawQuery()!=null || u.getRawFragment()!=null || !"/v3/config".equals(u.getRawPath()))
                return Collections.emptyMap();
        } catch(Exception invalid) {return Collections.emptyMap();}
        String key=credential==null?"":credential.trim();
        if(!safe(key) || (credential!=null && !safe(credential)))return Collections.emptyMap();
        String uid=accountHeaderValue(account,"uid"), domain=accountHeaderValue(account,"domain");
        boolean oauth=account!=null && "oauth".equals(account.optString("type"));
        boolean api=(ai && !oauth) || (account!=null && "api".equals(account.optString("type"))) || key.startsWith("ck_") || key.startsWith("pt_");
        Map<String,String> out=new LinkedHashMap<>();out.put("Authorization","Bearer "+key);
        boolean linux=!ai && CN_LINUX_IDENTITY;
        if(api){out.put("X-API-Key",key);if(uid.isEmpty())uid="anonymous_"+key.substring(Math.max(0,key.length()-8));}
        else out.put("X-Domain",domain.isEmpty()?host:domain);
        if(!uid.isEmpty())out.put("X-User-Id",uid);
        try {String enterprise=WorkBuddyLogin.enterpriseValue(account);if(!enterprise.isEmpty()){out.put("X-Enterprise-Id",enterprise);out.put("X-Tenant-Id",enterprise);}}
        catch(java.io.IOException invalid){throw new IllegalArgumentException("Invalid WorkBuddy enterprise identity");}
        out.put("User-Agent",linux?CN_LINUX_UA:agent(ai));
        if(ai)out.put("Accept-Language","en");
        out.put("X-Client-Version",linux?CN_LINUX_APP:app(ai));
        out.put("X-Client-Platform",linux?"linux":CLIENT_PLATFORM);
        out.put("X-Client-Product",ai?"workbuddy-ai":"WorkBuddy");
        if(!ai) {
            String dev=deviceToken(account);
            if(!dev.isEmpty()) out.put("X-Device-Token",dev);
            else if(linux) out.put("X-Device-Token-Error",CN_LINUX_DEVICE_ERROR);
        }
        out.put("X-Requested-With","XMLHttpRequest");out.put("X-Product","SaaS");out.put("X-IDE-Type","WorkBuddy");
        out.put("X-IDE-Name","WorkBuddy");out.put("X-IDE-Version",linux?CN_LINUX_APP:app(ai));out.put("X-Agent-Intent","craft");
        out.put("X-Agent-Purpose","conversation");out.put("X-Agent-Type","main");out.put("X-Auth-Refresh-Source","workbuddy");
        out.put("Accept","application/json");out.put("Accept-Encoding","identity");
        return out;
    }
    private static String accountHeaderValue(JSONObject account,String field) {
        String raw=account==null?"":account.optString(field,"");
        if(!raw.isEmpty() && !safe(raw))throw new IllegalArgumentException("Invalid WorkBuddy account identity");
        return raw.trim();
    }

    public static Map<String, String> headers(String provider, String url, String credential,
                                               JSONObject account, String explicitSession,
                                               String logicalRequestId) {
        return headers(provider, url, credential, account, explicitSession, logicalRequestId, null);
    }

    /** The payload must be the final outbound body. A trustworthy explicit session is required:
     * without one we use a random turn ID, avoiding cross-client history collisions. IDs last
     * only for this process; models deliberately do not participate in the turn identity. */
    public static Map<String, String> headers(String provider, String url, String credential,
                                               JSONObject account, String explicitSession,
                                               String logicalRequestId, JSONObject outboundPayload) {
        return endpointHeaders(provider, url, credential, account, explicitSession, outboundPayload, false);
    }

    /** Native Messages authentication is restricted to the fixed CN origin and exact path. */
    public static Map<String, String> nativeHeaders(String provider, String url, String credential,
            JSONObject account, String explicitSession, JSONObject outboundPayload) {
        return endpointHeaders(provider, url, credential, account, explicitSession, outboundPayload, true, false);
    }

    /** Image generation/edit authentication is restricted to the fixed WorkBuddy image endpoints. */
    public static Map<String, String> imageHeaders(String provider, String url, String credential,
            JSONObject account) {
        return endpointHeaders(provider, url, credential, account, null, null, false, true);
    }

    private static Map<String, String> endpointHeaders(String provider, String url, String credential,
            JSONObject account, String explicitSession, JSONObject outboundPayload, boolean nativeMessages) {
        return endpointHeaders(provider, url, credential, account, explicitSession, outboundPayload, nativeMessages, false);
    }

    private static Map<String, String> endpointHeaders(String provider, String url, String credential,
            JSONObject account, String explicitSession, JSONObject outboundPayload, boolean nativeMessages, boolean imageRoute) {
        boolean ai = "workbuddy-ai".equals(provider);
        if ((!ai && !"workbuddy".equals(provider)) || (nativeMessages && ai)) return Collections.emptyMap();
        boolean linux = !ai && CN_LINUX_IDENTITY && !imageRoute && !nativeMessages;
        String expectedHost = ai ? "www.workbuddy.ai" : "copilot.tencent.com";
        try {
            URI u = new URI(url);
            String path = u.getRawPath();
            boolean validPath = imageRoute
                    ? (WorkBuddyImages.GENERATIONS_PATH.equals(path) || WorkBuddyImages.EDITS_PATH.equals(path))
                    : (nativeMessages ? "/v1/messages" : "/v2/chat/completions").equals(path);
            boolean hostOk = expectedHost.equalsIgnoreCase(u.getHost())
                    || (linux && CN_LINUX_HOST.equalsIgnoreCase(u.getHost()));
            if (!"https".equalsIgnoreCase(u.getScheme()) || !hostOk
                    || u.getRawUserInfo() != null || u.getPort() != -1 || u.getRawQuery() != null
                    || u.getRawFragment() != null || !validPath)
                return Collections.emptyMap();
        } catch (Exception e) { return Collections.emptyMap(); }
        String key = credential == null ? "" : credential.trim();
        if (!safe(key)) return Collections.emptyMap();
        String uid = accountHeaderValue(account, "uid");
        String domain = accountHeaderValue(account, "domain");
        boolean oauth=account!=null && "oauth".equals(account.optString("type"));
        boolean apiKey = (ai && !oauth) || (account!=null && "api".equals(account.optString("type")))
                || key.startsWith("ck_") || key.startsWith("pt_");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + key);
        Object rawEnterprise=account==null?null:account.opt("enterpriseId");
        if(rawEnterprise!=null && rawEnterprise!=JSONObject.NULL) {
            if(!(rawEnterprise instanceof String)) throw new IllegalArgumentException("Invalid WorkBuddy enterprise identity");
            if(!((String)rawEnterprise).isEmpty() && !safe((String)rawEnterprise)) throw new IllegalArgumentException("Invalid WorkBuddy enterprise identity");
            String enterprise=((String)rawEnterprise).trim();
            if(!enterprise.isEmpty()) {
                if(!safe(enterprise)) throw new IllegalArgumentException("Invalid WorkBuddy enterprise identity");
                h.put("X-Enterprise-Id",enterprise); h.put("X-Tenant-Id",enterprise);
            }
        }
        if (apiKey) {
            h.put("X-API-Key", key);
            if (uid.isEmpty()) uid = "anonymous_" + key.substring(Math.max(0, key.length() - 8));
        } else if (ai) {
            h.put("X-Domain", "www.workbuddy.ai");
        } else if (!domain.isEmpty()) {
            h.put("X-Domain", domain);
        } else if (imageRoute) {
            h.put("X-Domain", expectedHost);
        }
        if (linux && !h.containsKey("X-Domain")) h.put("X-Domain", CN_LINUX_HOST);
        if (!uid.isEmpty()) h.put("X-User-Id", uid);
        h.put("User-Agent", imageRoute && ai ? AI_ELECTRON_UA : linux ? CN_LINUX_UA : agent(ai));
        if(ai){h.put("Accept-Language","en");h.put("X-Client-Commit",AI_BUILD_COMMIT);h.put("X-Client-Release-Date",AI_BUILD_DATE);}
        h.put("X-Client-Version", linux ? CN_LINUX_APP : app(ai));
        h.put("X-Client-Platform", linux ? "linux" : CLIENT_PLATFORM);
        h.put("X-Client-Product", ai?"workbuddy-ai":"WorkBuddy");
        if(!ai) {
            String dev=WorkBuddyPolicy.deviceToken(account);
            if(!dev.isEmpty()) h.put("X-Device-Token",dev);
            else if(linux) h.put("X-Device-Token-Error",CN_LINUX_DEVICE_ERROR);
        }
        h.put("X-Requested-With", "XMLHttpRequest");
        h.put("X-Product", "SaaS");
        h.put("X-IDE-Type", "WorkBuddy");
        h.put("X-IDE-Name", "WorkBuddy");
        h.put("X-IDE-Version", linux ? CN_LINUX_APP : app(ai));
        String model = outboundPayload == null ? "" : outboundPayload.optString("model","");
        boolean custom = model.startsWith("custom:") || model.startsWith("custom-local:");
        if (imageRoute || !custom) h.put("X-Agent-Intent", "craft");
        if (!imageRoute && !custom) h.put("X-Private-Data", linux ? "false" : "true");
        h.put("X-Agent-Purpose", "conversation");
        h.put("X-Agent-Type", "main");
        h.put("X-Agent-Runtime", "local-agent");
        h.put("Accept", nativeMessages ? "text/event-stream" : "application/json");
        if (nativeMessages) h.put("anthropic-version", "2023-06-01");
        h.put("Accept-Encoding", "identity");
        h.put("X-Stainless-Retry-Count", "0");
        h.put("X-Stainless-Timeout", "1200");
        h.put("X-Stainless-Lang", "js");
        h.put("X-Stainless-Package-Version", linux ? CN_LINUX_SDK_VERSION : imageRoute ? "6.25.0" : "7.39.0");
        h.put("X-Stainless-OS", linux ? CN_LINUX_STAINLESS_OS : STAINLESS_OS);
        h.put("X-Stainless-Arch", linux ? CN_LINUX_STAINLESS_ARCH : "arm64");
        h.put("X-Stainless-Runtime", "node");
        h.put("X-Stainless-Runtime-Version", STAINLESS_RUNTIME_VERSION);
        String session = explicitSession == null ? "" : explicitSession.trim();
        // Account identity must survive credential refresh and be scoped for every session,
        // including UUIDs. Without a trusted account/session, do not correlate requests.
        String stableUid = value(account, "uid");
        String accountId = value(account, "id");
        boolean stableKey = key.startsWith("ck_") || key.startsWith("pt_")
                || (ai && (account == null || !"oauth".equals(account.optString("type"))));
        String identity = !stableUid.isEmpty() ? "uid:" + stableUid : !accountId.isEmpty() ? "id:" + accountId : stableKey ? "key:" + key : "";
        String id = !identity.isEmpty() && !session.isEmpty() && session.length() <= 1024 && safe(session)
                ? scoped("conversation", provider, identity, value(account,"enterpriseId"), domain, session)
                : UUID.randomUUID().toString();
        h.put("X-Conversation-ID", id);
        String turn = turnId(provider, key, account, session, outboundPayload);
        h.put("X-Conversation-Request-ID", turn);
        String message = UUID.randomUUID().toString().replace("-", "");
        h.put("X-Conversation-Message-ID", message);
        h.put("X-Request-ID", message);
        // 官方客户端携带的链路头；trace id 复用本轮 32 位 hex 标识。
        String trace = turn.toLowerCase(Locale.ROOT);
        String span = randomId().substring(0,16);
        h.put("X-Trace-ID", trace);
        h.put("X-B3-TraceId", trace);
        h.put("X-B3-SpanId", span);
        h.put("X-B3-Sampled", "1");
        h.put("traceparent", "00-"+trace+"-"+span+"-01");
        if (linux) {
            // 官方 Linux CLI 的模型调用是会话 span 的子 span，并带 ACP 连接与 baggage。
            String parent = trace.length() >= 16 ? trace.substring(0, 16) : trace;
            h.put("X-B3-ParentSpanId", parent);
            h.put("b3", trace+"-"+span+"-1-"+parent);
            h.put("X-Root-Request-ID", turn);
            h.put("acp-connection-id", ACP_CONNECTION_ID);
            h.put("x-codebuddy-request", "1");
            h.put("baggage", "buddyId=,buddyName=,codebuddy.session_id="+id
                    +",codebuddy.conversation_request_id="+turn);
        } else {
            h.put("b3", trace+"-"+span+"-1");
        }
        return h;
    }

    private static String turnId(String provider, String key, JSONObject account,
                                 String session, JSONObject payload) {
        // Token refresh must not change identity. Without a stable account identity, only
        // recognizable API keys can serve as an account identity; unknown OAuth falls back.
        String uid = value(account, "uid"), enterprise = value(account, "enterpriseId");
        String domain = value(account, "domain");
        boolean stableAccount = !uid.isEmpty();
        boolean stableKey = key.startsWith("ck_") || key.startsWith("pt_")
                || ("workbuddy-ai".equals(provider) && (account == null || !"oauth".equals(account.optString("type"))));
        String identity = stableAccount ? uid : stableKey ? key : "";
        if (session.isEmpty() || session.length() > 1024 || !safe(session) || identity.isEmpty() || payload == null)
            return randomId();
        JSONArray messages = payload.optJSONArray("messages");
        if (messages == null || messages.length() > 10000) return randomId();
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) return randomId();
            if (!"user".equals(message.optString("role", ""))) continue;
            if (answeredBefore(messages, i)) continue;
            Object content = message.opt("content");
            StringBuilder signature = new StringBuilder();
            if (!userContent(content, signature)) return randomId();
            return scoped("turn", provider, stableAccount ? "account" : "key", identity,
                    enterprise, domain, session, Integer.toString(i), signature.toString()).replace("-", "");
        }
        return randomId();
    }

    // Match upstream's continuation detection: text accompanying a tool result,
    // and user messages following tool replies/calls, still belong to the prior turn.
    private static boolean answeredBefore(JSONArray messages, int index) {
        if (hasBlock(messages.optJSONObject(index), "tool_result")) return true;
        int j = index - 1;
        while (j >= 0) {
            JSONObject previous = messages.optJSONObject(j);
            if (previous == null || !"system".equals(previous.optString("role", ""))) break;
            j--;
        }
        JSONObject previous = j >= 0 ? messages.optJSONObject(j) : null;
        if (previous == null) return false;
        String role = previous.optString("role", "");
        if ("tool".equals(role)) return true;
        if ("user".equals(role) && hasBlock(previous, "tool_result")) return true;
        if (!"assistant".equals(role)) return false;
        JSONArray calls = previous.optJSONArray("tool_calls");
        return (calls != null && calls.length() > 0) || hasBlock(previous, "tool_use");
    }

    private static boolean hasBlock(JSONObject message, String type) {
        JSONArray parts = message == null ? null : message.optJSONArray("content");
        if (parts == null || parts.length() > 1024) return false;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null) continue;
            String actual = part.optString("type", "");
            if (type.equals(actual) || ("tool_result".equals(type) && "tool-result".equals(actual))) return true;
        }
        return false;
    }

    private static String randomId() { return UUID.randomUUID().toString().replace("-", ""); }

    // Plain adjacent text blocks have one length-prefixed representation, independent
    // of string versus block format. Metadata and non-text blocks retain their order.
    private static boolean userContent(Object content, StringBuilder out) {
        if (content instanceof String) {
            String text = (String) content;
            return !text.isEmpty() && canonical(text, out, 0);
        }
        if (!(content instanceof JSONArray)) return false;
        JSONArray parts = (JSONArray) content;
        if (parts.length() > 1024) return false;
        StringBuilder text = new StringBuilder();
        boolean found = false;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null) return false;
            String type = part.optString("type", "");
            if ("tool_result".equals(type) || "tool-result".equals(type)) continue;
            boolean isText = type.isEmpty() || "text".equals(type) || "input_text".equals(type);
            if (isText) {
                Object value = part.opt("text");
                if (!(value instanceof String)) return false;
                if (part.length() <= (part.has("type") ? 2 : 1)) {
                    if (text.length() + ((String) value).length() > 1048576) return false;
                    text.append((String) value);
                    continue;
                }
            } else if (!"image".equals(type) && !"image_url".equals(type)
                    && !"input_image".equals(type) && !"document".equals(type)
                    && !"file".equals(type)) return false;
            if (text.length() > 0) {
                if (!canonical(text.toString(), out, 0)) return false;
                text.setLength(0);
                found = true;
            }
            if (!canonical(part, out, 0)) return false;
            found = true;
        }
        if (text.length() > 0) {
            if (!canonical(text.toString(), out, 0)) return false;
            found = true;
        }
        return found;
    }

    private static boolean canonical(Object value, StringBuilder out, int depth) {
        if (depth > 16 || out.length() > 1048576) return false;
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            ArrayList<String> keys = new ArrayList<>();
            Iterator<String> it = obj.keys();
            while (it.hasNext()) { keys.add(it.next()); if (keys.size() > 1024) return false; }
            Collections.sort(keys);
            out.append('{');
            for (String key : keys) {
                if (!canonical(key, out, depth + 1) || !canonical(obj.opt(key), out, depth + 1)) return false;
            }
            out.append('}');
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            if (array.length() > 1024) return false;
            out.append('[');
            for (int i = 0; i < array.length(); i++) if (!canonical(array.opt(i), out, depth + 1)) return false;
            out.append(']');
        } else if (value instanceof String) {
            String text = (String) value;
            if (text.length() > 1048576 - out.length()) return false;
            out.append('s').append(text.length()).append(':').append(text);
        } else if (value == null || value == JSONObject.NULL) out.append('n');
        else if (value instanceof Number || value instanceof Boolean) out.append('v').append(value.toString()).append(';');
        else return false;
        return out.length() <= 1048576;
    }

    private static boolean safe(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < 32 || s.charAt(i) == 127) return false;
        return true;
    }
    private static String value(JSONObject obj, String name) {
        String s = obj == null ? "" : obj.optString(name, "").trim();
        return safe(s) ? s : "";
    }
    private static String scoped(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(SALT);
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update((byte)(bytes.length >>> 24)); digest.update((byte)(bytes.length >>> 16));
                digest.update((byte)(bytes.length >>> 8)); digest.update((byte)bytes.length); digest.update(bytes);
            }
            byte[] b = digest.digest();
            b[6] = (byte)((b[6] & 15) | 0x40); b[8] = (byte)((b[8] & 63) | 0x80);
            long a = 0, c = 0;
            for (int i = 0; i < 8; i++) a = (a << 8) | (b[i] & 255L);
            for (int i = 8; i < 16; i++) c = (c << 8) | (b[i] & 255L);
            return new UUID(a, c).toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
