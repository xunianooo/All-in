package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.gaeul.allin.WorkBuddyNativeGatewayHttpTest.*;

/** Socket-level checks of the model-window policy. All credentials and upstream answers are synthetic. */
public final class WorkBuddyQuotaGatewayHttpTest {
    private static final String MODEL = "deepseek-v4.1-flash", ALIAS = MODEL + "-sg", OTHER = "hy4free";
    private static final String CHAT = "/v1/chat/completions", RESPONSES = "/v1/responses", MESSAGES = "/v1/messages";
    private static final String CODE = "workbuddy_model_quota_exhausted";
    private static int checks;

    private static void expect(boolean ok, String reason) {
        checks++;
        check(ok, reason);
    }

    private static JSONObject account(String id) {
        return new JSONObject().put("id", id).put("type", "api").put("token", "ck_fixture_quota_" + id);
    }

    private static JSONObject setup(String provider, boolean second) {
        JSONObject cfg = config(provider, "openai", WorkBuddyAuth.origin(provider) + "/v2", MODEL);
        JSONArray accounts = new JSONArray().put(account("A"));
        if (second) accounts.put(account("B"));
        cfg.getJSONArray("providers").getJSONObject(0).put("keys", new JSONArray()).put("accounts", accounts)
                .put("models", new JSONArray().put(MODEL).put(ALIAS).put(OTHER));
        cfg.getJSONObject("failover").put("maxTargets", 1);
        return cfg;
    }

    private static JSONObject input(String model, String path, boolean stream) {
        JSONObject body = new JSONObject().put("model", model).put("stream", stream);
        if (RESPONSES.equals(path)) return body.put("input", "hello").put("max_output_tokens", 1024);
        return body.put("max_tokens", 1024)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", "hello")));
    }

    private static String date(long time, String zone) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone(zone));
        return f.format(new Date(time));
    }

    private static String windowMessage(String provider, long reset) {
        String time = date(reset, "GMT+08:00") + " UTC+8";
        if ("workbuddy".equals(provider)) return "您的使用量已超出频率限制，将在 " + time + " 重置，您也可以切换其他模型继续使用。";
        return "usage exceeds frequency limit, but don't worry, your usage will reset at " + time
                + ", alternatively, you can switch to the other models to continue using it.";
    }

    private static String error(String message, String code) {
        return new JSONObject().put("error", new JSONObject().put("message", message).put("code", code)).toString();
    }

    private static Reply rejected(String body) {
        return new Reply(429, "application/json", body);
    }

    private static Reply answer() {
        return new Reply(200, "text/event-stream", DeepSeekHarnessGatewayHttpTest.sse().replace("hello", "quota fixture answer"));
    }

    private static String bearer(Request request) {
        return request.headers.get("Authorization");
    }

    
    
    
    
    
    private static void parserAndExpiry() {
        long now = 1795012800000L;
        long reset = now + 7200000;
        String cn = windowMessage("workbuddy", reset);
        String en = windowMessage("workbuddy-ai", reset);
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(cn, "quota_exceeded"), now) == reset, "Chinese UTC+8 exact");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(en.replace("UTC+8", "UTC+08:00"), "quota_exceeded"), now) == reset,
                "English UTC+08:00 exact");
        String offset = en.replace(date(reset, "GMT+08:00") + " UTC+8", date(reset, "GMT-05:30") + " GMT-05:30");
        expect(WorkBuddyQuotaCooldown.resetAt(429, new JSONObject().put("msg", offset).toString(), now) == reset, "signed non-hour offset");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(cn, "14018"), now) == 0, "explicit credits rejection wins over conflicting text");
        String nestedCredits = "{\"error\":{\"data\":{\"msg\":\"额度已用尽\",\"code\":14018,\"requestId\":\"r1\"},\"request_id\":\"r1\"}}";
        expect(WorkBuddyQuotaCooldown.creditExhausted(nestedCredits), "nested error.data.code numeric 14018 recognized as creditExhausted");
        JSONObject conflictingNested = new JSONObject(nestedCredits);
        conflictingNested.getJSONObject("error").put("data", new JSONObject().put("code", 14018).put("msg", cn));
        expect(WorkBuddyQuotaCooldown.resetAt(429, conflictingNested.toString(), now) == 0,
                "nested 14018 beats conflicting reset window text");
        expect(WorkBuddyQuotaCooldown.resetAt(403, error(cn, "quota_exceeded"), now) == 0, "429 evidence required");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(cn.replace(" UTC+8", ""), "quota_exceeded"), now) == 0, "offset required");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(cn.replace("UTC+8", "UTC+08:99"), "quota_exceeded"), now) == 0, "invalid offset");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(cn.replace(date(reset, "GMT+08:00").substring(0, 10), "2026-02-30"), "quota_exceeded"), now) == 0, "invalid civil date");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(windowMessage("workbuddy", now), "quota_exceeded"), now) == 0, "already reset");
        expect(WorkBuddyQuotaCooldown.resetAt(429, error(windowMessage("workbuddy", now + 172800000), "quota_exceeded"), now) == 0, "out of known window");
        expect(WorkBuddyQuotaCooldown.resetAt(429, new JSONObject().put("request", cn).toString(), now) == reset, "generic reset parser scans explicit reset phrase");
        WorkBuddyQuotaCooldown state = new WorkBuddyQuotaCooldown();
        state.observe("scope", reset, now);
        state.observe("scope", reset - 1000, now);
        expect(state.active("scope", reset - 1) == reset, "a concurrent observation cannot shorten a live hold");
        expect(state.active("scope", reset) == 0, "expiry requires no poll or timer");
        expect(new WorkBuddyQuotaCooldown().active("scope", now) == 0, "fresh state has no hold");
        expect(WorkBuddyQuotaCooldown.window("other", MODEL) == null && WorkBuddyQuotaCooldown.window("workbuddy", MODEL + "-other") == null,
                "known providers and exact upstream aliases only");
    }

    public static void main(String[] args) throws Exception {
        parserAndExpiry();
        genericRateLimitSwitching();
        priorityCreditExhaustionSwitching();
        System.out.println("WorkBuddyQuotaGatewayHttpTest PASS (reset parser + unified 429 failover)");
    }

    private static void priorityCreditExhaustionSwitching() throws Exception {
        String nested14018 = "{\"error\":{\"data\":{\"msg\":\"额度已用尽，请访问以下链接，购买加量包以获取更多额度：https://www.codebuddy.cn/profile/usage \","
                + "\"code\":14018,\"requestId\":\"95609ab2caeb481c9ebae63630b01d16\"},\"request_id\":\"95609ab2caeb481c9ebae63630b01d16\"}}";
        JSONObject cfg = setup("workbuddy", true);
        JSONObject provider = cfg.getJSONArray("providers").getJSONObject(0);
        provider.put("accountRouting", "priority");
        // accounts[0]=A 设为 prio2，accounts[1]=B 设为 prio1：验证先撞 B（优先级最高）再自动切 A，且后续不回头撞 B。
        provider.getJSONArray("accounts").getJSONObject(0).put("priority", 2);
        provider.getJSONArray("accounts").getJSONObject(1).put("priority", 1);
        cfg.getJSONObject("failover").put("enabled", true).put("maxTargets", 9);
        try (MockUpstream upstream = new MockUpstream((req, n) -> {
            if ("Bearer ck_fixture_quota_B".equals(bearer(req))) return rejected(nested14018);
            return answer();
        }); GatewayHarness gateway = new GatewayHarness(cfg, upstream)) {
            Result first = post(gateway.port(), CHAT, input("workbuddy/" + MODEL, CHAT, true), null);
            expect(first.status == 200 && first.body.contains("quota fixture answer"),
                    "priority-1 nested 14018 fails over to next priority account: " + first.status + " " + first.body);
            expect(upstream.requests.size() == 2, "one send to prio1 then one to prio2, no terminal 429");
            expect("Bearer ck_fixture_quota_B".equals(bearer(upstream.requests.get(0)))
                    && "Bearer ck_fixture_quota_A".equals(bearer(upstream.requests.get(1))), "prio1 tried then prio2");
            for (int turn = 0; turn < 2; turn++) {
                Result next = post(gateway.port(), CHAT, input("workbuddy/" + MODEL, CHAT, false), null);
                expect(next.status == 200, "subsequent request succeeds on priority-2 account");
            }
            expect(upstream.requests.size() == 4, "subsequent requests skip credit-exhausted prio1 account");
            Result otherModel = post(gateway.port(), CHAT, input("workbuddy/" + OTHER, CHAT, false), null);
            expect(otherModel.status == 200 && upstream.requests.size() == 5
                    && "Bearer ck_fixture_quota_A".equals(bearer(upstream.requests.get(4))),
                    "credit-exhausted account hold applies across models without hitting prio1 again");
        }
    }

    private static void genericRateLimitSwitching() throws Exception {
        long resetA = System.currentTimeMillis() / 1000 * 1000 + 3600000L;
        JSONObject cfg = setup("workbuddy-ai", true);
        cfg.getJSONObject("failover").put("enabled", true).put("maxTargets", 9);
        try (MockUpstream upstream = new MockUpstream((req, n) -> {
            String model = req.body.optString("model");
            if (OTHER.equals(model)) return answer();
            if ("Bearer ck_fixture_quota_A".equals(bearer(req))) return rejected(error(windowMessage("workbuddy-ai", resetA), "quota_exceeded"));
            return answer();
        }); GatewayHarness gateway = new GatewayHarness(cfg, upstream)) {
            Result first = post(gateway.port(), CHAT, input("workbuddy-ai/" + MODEL, CHAT, true), null);
            expect(first.status == 200 && first.body.contains("quota fixture answer"), "model 429 fails over to account B: " + first.body);
            expect(upstream.requests.size() == 2, "one send to A then one send to B, no local window hard-stop");
            expect("Bearer ck_fixture_quota_A".equals(bearer(upstream.requests.get(0)))
                    && "Bearer ck_fixture_quota_B".equals(bearer(upstream.requests.get(1))), "A tried then B tried in order");
            Result other = post(gateway.port(), CHAT, input("workbuddy-ai/" + OTHER, CHAT, false), null);
            expect(other.status == 200, "429 on one model does not block another model");
        }
    }

}
