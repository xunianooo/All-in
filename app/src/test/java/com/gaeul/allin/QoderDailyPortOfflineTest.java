package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

/** Qoder-Daily 移植（中国版）：每日活动分类、10:00 窗口、旧签到、Pro 升级包、claim 判定。 */
public final class QoderDailyPortOfflineTest {
    static void ok(boolean value) { if (!value) throw new AssertionError(); }
    static void ok(boolean value, String message) { if (!value) throw new AssertionError(message); }

    static final TimeZone CN = TimeZone.getTimeZone("GMT+08:00");
    static long at(int hour, int minute) {
        Calendar c = Calendar.getInstance(CN);
        c.set(2026, Calendar.NOVEMBER, 20, hour, minute, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    static JSONObject dailyCampaign(long start, long end) {
        return new JSONObject("{\"campaignId\":\"daily-1\",\"actionType\":\"CLAIM_BENEFIT\",\"campaignKey\":\"daily_signin\","
                + "\"title\":\"每日签到\",\"startAt\":" + start + ",\"endAt\":" + end + ",\"claimStatus\":\"CLAIMABLE\","
                + "\"benefit\":{\"kind\":\"CREDITS\",\"amount\":100,\"validity\":{\"days\":30},"
                + "\"modelScope\":{\"modelSeries\":{\"key\":\"ALL_MODELS\"}}}}");
    }

    static final class Mock {
        final HttpServer server;
        final Map<String, String> bodies = new HashMap<>();
        final Map<String, Integer> status = new HashMap<>();
        final AtomicInteger quotaCalls = new AtomicInteger();
        int quotaBefore = 500, quotaAfter = 1500;

        Mock() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String body = bodies.get(path);
                int code = status.getOrDefault(path, 200);
                if (path.equals("/api/v2/quota/usage")) {
                    long remaining = quotaCalls.getAndIncrement() == 0 ? quotaBefore : quotaAfter;
                    body = "{\"userQuota\":{\"remaining\":" + remaining + "},\"addOnQuota\":{\"remaining\":0}}";
                }
                if (body == null) { code = 404; body = "{\"errorCode\":\"NotFound\"}"; }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(code, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
            });
            server.start();
        }

        GatewayServer.VendorConnectionFactory factory() {
            return url -> (HttpURLConnection) new URL("http://127.0.0.1:" + server.getAddress().getPort() + new URL(url).getPath()).openConnection();
        }

        void set(String path, String body) { bodies.put(path, body); status.put(path, 200); }
        void set(String path, String body, int code) { bodies.put(path, body); status.put(path, code); }
        void clear(String path) { bodies.remove(path); status.remove(path); }
        void stop() { server.stop(0); }
    }

    private static final String CAMPAIGNS = "/sash/api/v1/me/campaigns";
    private static final String DAILY = "/sash/api/v1/me/daily-check-in/status";
    private static final String DAILY_CLAIM = "/sash/api/v1/me/daily-check-in/claim";
    private static final String PRO_ELIG = "/sash/api/v1/me/pro-upgrade/eligibility";
    private static final String PRO_CLAIM = "/sash/api/v1/me/pro-upgrade/claim";

    public static void main(String[] args) throws Exception {
        JSONObject account = new JSONObject().put("id", "q1").put("deviceToken", "dt-test").put("token", "dt-test");
        long open = at(10, 5), closed = at(9, 0);

        // 1) 分类判据（Qoder-Daily campaign_is_daily / looks_like_pro_upgrade）
        JSONObject d = dailyCampaign(open, open + 86400000L);
        ok(QoderCheckin.campaignIsDaily(d));
        JSONObject unlimited = new JSONObject(d.toString()).put("title", "限时奖励");
        unlimited.getJSONObject("benefit").put("amount", 50);
        ok(!QoderCheckin.campaignIsDaily(unlimited), "no daily title and not 100/30d shape -> not daily");
        JSONObject coupon = new JSONObject(d.toString()).put("campaignId", "c2").put("title", "每日礼");
        coupon.getJSONObject("benefit").put("kind", "COUPON");
        ok(!QoderCheckin.campaignIsDaily(coupon), "non-CREDITS is not daily");
        JSONObject limited = new JSONObject(d.toString()).put("campaignId", "c3");
        limited.getJSONObject("benefit").getJSONObject("modelScope").put("modelSeries", new JSONObject().put("key", "QODER_ONLY"));
        ok(!QoderCheckin.campaignIsDaily(limited), "limited modelScope is not daily");
        JSONObject pro = new JSONObject("{\"campaignId\":\"p1\",\"actionType\":\"CLAIM_BENEFIT\",\"title\":\"Pro 升级礼包\","
                + "\"claimStatus\":\"CLAIMABLE\",\"startAt\":" + open + ",\"endAt\":" + (open + 86400000L) + ","
                + "\"benefit\":{\"kind\":\"CREDITS\",\"amount\":1200}}");
        ok(QoderCheckin.campaignLooksLikeProUpgrade(pro));
        ok(!QoderCheckin.campaignIsDaily(pro));
        JSONObject bigDaily = new JSONObject(d.toString()).put("campaignId", "d-big");
        bigDaily.getJSONObject("benefit").put("amount", 1000);
        ok(QoderCheckin.campaignIsDaily(bigDaily), "title 每日 still wins over amount");

        Mock mock = new Mock();
        try {
            GatewayServer.VendorConnectionFactory f = mock.factory();

            // 2) 每日活动：10:00 后领取，claim 结果解析，claim 后积分
            mock.set(CAMPAIGNS, new JSONObject().put("campaigns", new com.gaeul.allin.json.JSONArray().put(d)).toString());
            mock.set(DAILY, "{\"status\":\"DISABLED\",\"rewardCredits\":100}");
            JSONObject st = QoderCheckin.status(account, open, f);
            ok("claimable".equals(st.optString("outcome")) && "daily-1".equals(st.optString("campaignId")) && st.optBoolean("claimPossible"));
            mock.set(CAMPAIGNS + "/daily-1/claim", "{\"status\":\"CLAIMED\",\"benefit\":{\"amount\":100}}");
            JSONObject cl = QoderCheckin.claim(account, "daily-1", f);
            ok("claimed".equals(cl.optString("outcome")) && cl.optBoolean("verified") && cl.getInt("credit") == 100);

            // 3) 10:00 前不碰上一实例（即使活动窗口仍 active）
            JSONObject early = dailyCampaign(at(8, 30), at(8, 30) + 86400000L);
            mock.set(CAMPAIGNS, new JSONObject().put("campaigns", new com.gaeul.allin.json.JSONArray().put(early)).toString());
            st = QoderCheckin.status(account, closed, f);
            ok("not_checked".equals(st.optString("outcome")) && !st.has("campaignId") && "daily_window_not_open".equals(st.optString("reasonCode")));

            // 4) 旧 /daily-check-in：CLAIMABLE → 显式领取；CLAIMED 今天 → done
            mock.set(CAMPAIGNS, "{\"campaigns\":[]}");
            mock.set(DAILY, "{\"status\":\"CLAIMABLE\",\"rewardCredits\":100}");
            mock.clear(DAILY_CLAIM);
            st = QoderCheckin.status(account, open, f);
            ok("claimable".equals(st.optString("outcome")) && QoderCheckin.LEGACY_CAMPAIGN_ID.equals(st.optString("campaignId")));
            mock.set(DAILY_CLAIM, "{\"data\":{\"success\":true,\"rewardCredits\":100}}");
            cl = QoderCheckin.claim(account, QoderCheckin.LEGACY_CAMPAIGN_ID, f);
            ok("claimed".equals(cl.optString("outcome")) && cl.optBoolean("verified") && cl.getInt("credit") == 100);
            mock.set(DAILY_CLAIM, "{}", 409);
            cl = QoderCheckin.claim(account, QoderCheckin.LEGACY_CAMPAIGN_ID, f);
            ok("done".equals(cl.optString("outcome")) && cl.optBoolean("verified"));
            mock.set(DAILY, "{\"status\":\"CLAIMED\",\"rewardCredits\":100,\"lastClaimedAt\":" + (open - 1000) + "}");
            st = QoderCheckin.status(account, open, f);
            ok("done".equals(st.optString("outcome")) && st.optBoolean("verified") && st.getInt("credit") == 100);

            // 5) Pro 升级包：eligibility → claim + 额度回读（500 → 1500）
            mock.set(DAILY, "{\"status\":\"DISABLED\"}");
            mock.clear(PRO_ELIG);
            st = QoderCheckin.status(account, open, f);
            ok(!"pro_upgrade".equals(st.optString("campaignId")), "404 eligibility means no pro endpoint");
            mock.set(PRO_ELIG, "{\"eligible\":true}");
            st = QoderCheckin.status(account, open, f);
            ok("claimable".equals(st.optString("outcome")) && QoderCheckin.PRO_CAMPAIGN_ID.equals(st.optString("campaignId")));
            mock.set(PRO_CLAIM, "{\"status\":\"GRANTED\"}");
            mock.quotaCalls.set(0);
            cl = QoderCheckin.claim(account, QoderCheckin.PRO_CAMPAIGN_ID, f);
            ok("claimed".equals(cl.optString("outcome")) && cl.optBoolean("verified") && cl.getInt("credit") == 1000);
            ok(cl.optString("message").contains("Pro") && mock.quotaCalls.get() == 2);

            // 6) claim 判定：replayed → already；409 ALREADY → already；failureCode / BLOCKED → 带文案的失败
            mock.set(CAMPAIGNS + "/x/claim", "{\"data\":{\"status\":\"CLAIMED\",\"replayed\":true}}");
            cl = QoderCheckin.claim(account, "x", f);
            ok("done".equals(cl.optString("outcome")) && cl.optBoolean("verified"));
            mock.set(CAMPAIGNS + "/x/claim", "{\"data\":{\"failureCode\":\"SAME_PERSON_ALREADY_CLAIMED\"}}", 409);
            cl = QoderCheckin.claim(account, "x", f);
            ok("done".equals(cl.optString("outcome")), "409 ALREADY is treated as already claimed");
            mock.set(CAMPAIGNS + "/x/claim", "{\"data\":{\"failureCode\":\"REDEMPTION_CODE_OUT_OF_STOCK\"}}");
            try { QoderCheckin.claim(account, "x", f); throw new AssertionError(); }
            catch (IOException err) { ok(err.getMessage().contains("今日名额已发完")); }
            mock.set(CAMPAIGNS + "/x/claim", "{\"data\":{\"status\":\"BLOCKED\",\"failureCode\":\"RISK_BLOCKED\"}}");
            try { QoderCheckin.claim(account, "x", f); throw new AssertionError(); }
            catch (IOException err) { ok(err.getMessage().contains("设备风控未通过")); }

            // 7) 隐藏面值：唯一可领活动用只读 /reward 核实为 CREDITS ≥1000 → 标成 Pro
            JSONObject hidden = new JSONObject("{\"campaignId\":\"hidden-1\",\"actionType\":\"CLAIM_BENEFIT\",\"title\":\"限时福利\","
                    + "\"startAt\":" + open + ",\"endAt\":" + (open + 86400000L) + ",\"claimStatus\":\"CLAIMABLE\","
                    + "\"benefit\":{\"kind\":\"CREDITS\",\"amount\":0}}");
            mock.set(CAMPAIGNS, new JSONObject().put("campaigns", new com.gaeul.allin.json.JSONArray().put(hidden)).toString());
            mock.set(CAMPAIGNS + "/hidden-1/reward", "{\"data\":{\"kind\":\"CREDITS\",\"amount\":1000}}");
            mock.clear(PRO_ELIG);
            st = QoderCheckin.status(account, open, f);
            ok("claimable".equals(st.optString("outcome")) && "hidden-1".equals(st.optString("campaignId"))
                    && st.optBoolean("proUpgrade") && st.optString("message").contains("1000"));
            // 面值读不到（404）→ 退回普通可领取
            mock.clear(CAMPAIGNS + "/hidden-1/reward");
            st = QoderCheckin.status(account, open, f);
            ok("claimable".equals(st.optString("outcome")) && !st.optBoolean("proUpgrade"));
        } finally {
            mock.stop();
        }
        System.out.println("QoderDailyPortOfflineTest PASS");
    }
}
