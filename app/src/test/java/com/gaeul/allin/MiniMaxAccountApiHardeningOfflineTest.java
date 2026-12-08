package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

/**
 * Offline verification of MiniMax account-API hardening:
 * 1. agent.minimaxi.com -> agent.minimax.cn pre-send TLS/connect fallback (never on timeout, HTTP reply, or post-send POST)
 * 2. Login realUserID/displayName extraction, read-phase check-in 401/1000048 refresh retry, statusInfo.code, streak, malformed panel guard
 * 3. Device flow expired_in (seconds and epoch-ms) deadline parsing
 */
public final class MiniMaxAccountApiHardeningOfflineTest {
    private static int checks;
    private static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    private static final class MockConn extends HttpURLConnection {
        final int status;
        final String body;
        final IOException openStreamError;
        final IOException responseCodeError;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        boolean disconnected;

        MockConn(String url, int status, String body, IOException openStreamError, IOException responseCodeError) throws Exception {
            super(new URL(url));
            this.status = status;
            this.body = body == null ? "" : body;
            this.openStreamError = openStreamError;
            this.responseCodeError = responseCodeError;
        }
        IOException connectError;
        @Override public void connect() throws IOException {
            if (connectError != null) throw connectError;
        }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public OutputStream getOutputStream() throws IOException {
            if (openStreamError != null) throw openStreamError;
            return written;
        }
        @Override public int getResponseCode() throws IOException {
            if (responseCodeError != null) throw responseCodeError;
            return status;
        }
        @Override public InputStream getInputStream() {
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
        @Override public InputStream getErrorStream() {
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static JSONObject day(int no, int status, boolean today, int points) throws Exception {
        return new JSONObject().put("day_no", no).put("status", status).put("is_today", today).put("points", points);
    }

    private static JSONObject weekPanel(int todayNo, int todayStatus, int claimedBefore) throws Exception {
        JSONArray days = new JSONArray();
        // Deliberately emit out of order to verify day_no sorting.
        for (int n = 7; n >= 1; n--) {
            int st = n == todayNo ? todayStatus : (n < todayNo && n >= todayNo - claimedBefore ? 3 : (n < todayNo ? 4 : 1));
            days.put(day(n, st, n == todayNo, 50));
        }
        return new JSONObject().put("statusInfo", new JSONObject().put("code", 0))
                .put("data", new JSONObject().put("days", days));
    }

    private static void testAgentFallback() throws Exception {
        long now = 1794596400000L;

        // 1) signedGet: SSLHandshakeException on agent.minimaxi.com falls back once to agent.minimax.cn.
        List<String> urls = new ArrayList<>();
        List<MockConn> conns = new ArrayList<>();
        JSONObject res = MiniMaxAuth.signedGet("/v1/api/user/info", "tok", "", now, u -> {
            urls.add(u);
            if (u.startsWith(MiniMaxAuth.AGENT + "/")) {
                MockConn c = new MockConn(u, 0, "", null, null);
                c.connectError = new SSLHandshakeException("WoTrus CA untrusted");
                conns.add(c);
                return c;
            }
            MockConn c = new MockConn(u, 200, "{\"statusInfo\":{\"code\":0},\"data\":{\"userInfo\":{\"realUserID\":\"9988\"}}}", null, null);
            conns.add(c);
            return c;
        });
        check(urls.size() == 2 && urls.get(0).startsWith(MiniMaxAuth.AGENT + "/") && urls.get(1).startsWith(MiniMaxAuth.AGENT_FALLBACK + "/"),
                "signedGet falls back from agent.minimaxi.com to agent.minimax.cn on TLS error");
        check(res.getInt("_status") == 200 && conns.get(0).disconnected && conns.get(1).disconnected,
                "signedGet succeeds on fallback and closes both connections");
        check(conns.get(0).getRequestProperty("yy").equals(conns.get(1).getRequestProperty("yy")),
                "fallback keeps identical path+query yy signature");

        // 2) signedGet: both hosts unreachable reports both hosts.
        boolean threwBoth = false;
        try {
            MiniMaxAuth.signedGet("/v1/api/user/info", "tok", "", now, u -> {
                if (u.startsWith(MiniMaxAuth.AGENT + "/")) throw new SSLHandshakeException("cert fail");
                throw new ConnectException("refused");
            });
        } catch (IOException expected) {
            threwBoth = expected.getMessage().contains("agent.minimaxi.com") && expected.getMessage().contains("agent.minimax.cn");
        }
        check(threwBoth, "double unreached error names both hosts");

        // 3) signedGet & signedAllowanceGet: SocketTimeoutException NEVER falls back.
        AtomicInteger timeoutCalls = new AtomicInteger();
        boolean timedOut = false;
        try {
            MiniMaxAuth.signedGet("/v1/api/user/info", "tok", "", now, u -> {
                timeoutCalls.incrementAndGet();
                return new MockConn(u, 0, "", null, new SocketTimeoutException("read timed out"));
            });
        } catch (SocketTimeoutException expected) { timedOut = true; }
        check(timedOut && timeoutCalls.get() == 1, "signedGet does not fall back on timeout");

        AtomicInteger allowanceTimeoutCalls = new AtomicInteger();
        timedOut = false;
        try {
            MiniMaxAuth.signedAllowanceGet("/v1/api/user/info", "tok", "", now, u -> {
                allowanceTimeoutCalls.incrementAndGet();
                return new MockConn(u, 0, "", null, new SocketTimeoutException("connect timed out"));
            });
        } catch (SocketTimeoutException expected) { timedOut = true; }
        check(timedOut && allowanceTimeoutCalls.get() == 1, "signedAllowanceGet does not fall back on timeout");

        // 4) signedGet & signedAllowanceGet: HTTP 401/500 NEVER falls back.
        AtomicInteger http401Calls = new AtomicInteger();
        JSONObject r401 = MiniMaxAuth.signedGet("/v1/api/user/info", "tok", "", now, u -> {
            http401Calls.incrementAndGet();
            return new MockConn(u, 401, "{\"error\":\"invalid access token\"}", null, null);
        });
        check(r401.getInt("_status") == 401 && http401Calls.get() == 1, "signedGet never falls back on HTTP 401");

        AtomicInteger allowance401Calls = new AtomicInteger();
        boolean rejected401 = false;
        try {
            MiniMaxAuth.signedAllowanceGet("/v1/api/user/info", "tok", "", now, u -> {
                allowance401Calls.incrementAndGet();
                return new MockConn(u, 401, "{}", null, null);
            });
        } catch (IOException expected) { rejected401 = true; }
        check(rejected401 && allowance401Calls.get() == 1, "signedAllowanceGet never falls back on HTTP 401");

        // 5) MiniMaxAllowance.fetch works end-to-end when agent.minimaxi.com fails TLS handshake.
        List<String> allowanceHosts = new ArrayList<>();
        JSONObject allowance = MiniMaxAllowance.fetch("tok", "", u -> {
            allowanceHosts.add(new URL(u).getHost());
            if (u.startsWith(MiniMaxAuth.AGENT + "/")) throw new SSLHandshakeException("WoTrus CA error");
            if (u.contains("/v1/api/user/info?")) {
                return new MockConn(u, 200, "{\"data\":{\"userInfo\":{\"realUserID\":\"u-77\"}},\"statusInfo\":{\"code\":0}}", null, null);
            }
            return new MockConn(u, 200, "{\"data\":{\"details\":[{\"credit_type\":2,\"granted_amount\":\"100\",\"remaining_amount\":\"60\",\"expire_at_ms\":9999999999999}],\"total_count\":1},\"statusInfo\":{\"code\":0}}", null, null);
        });
        check(Math.abs(allowance.getDouble("remaining") - 60.0) < 1e-9, "MiniMaxAllowance recovers via agent.minimax.cn fallback");
        check(allowanceHosts.contains("agent.minimaxi.com") && allowanceHosts.contains("agent.minimax.cn"),
                "MiniMaxAllowance actually used fallback host");

        // 6) signedPost: TLS failure BEFORE getOutputStream() (0 bytes sent) falls back once.
        List<String> postPreUrls = new ArrayList<>();
        JSONObject postOk = MiniMaxAuth.signedPost("/minimax-cloud/api/v1/signin/claim", "tok", "u1", "{}", now, u -> {
            postPreUrls.add(u);
            if (u.startsWith(MiniMaxAuth.AGENT + "/")) {
                MockConn c = new MockConn(u, 0, "", null, null);
                c.connectError = new SSLHandshakeException("handshake failed before send");
                return c;
            }
            return new MockConn(u, 200, "{\"statusInfo\":{\"code\":0},\"data\":{\"claim_result\":1,\"points\":50}}", null, null);
        });
        check(postPreUrls.size() == 2 && postOk.getInt("_status") == 200,
                "signedPost falls back when TLS fails before writing any request bytes");

        // Opening the output stream may have written headers, even if it never returns a stream.
        AtomicInteger streamOpenCalls = new AtomicInteger();
        try {
            MiniMaxAuth.signedPost("/minimax-cloud/api/v1/signin/claim", "tok", "u1", "{}", now, u -> {
                streamOpenCalls.incrementAndGet();
                return new MockConn(u, 0, "", new SSLHandshakeException("output stream failed"), null);
            });
            throw new AssertionError("output stream failure should propagate");
        } catch (SSLHandshakeException expected) {
            check(streamOpenCalls.get() == 1, "signedPost does not fall back after output stream acquisition starts");
        }

        AtomicInteger responseCalls = new AtomicInteger();
        try {
            MiniMaxAuth.signedGet("/v1/api/user/info", "tok", "", now, u -> {
                responseCalls.incrementAndGet();
                return new MockConn(u, 0, "", null, new SSLHandshakeException("response failed"));
            });
            throw new AssertionError("GET response failure should propagate");
        } catch (SSLHandshakeException expected) {
            check(responseCalls.get() == 1, "signedGet does not change hosts after dispatch may have started");
        }

        // 7) signedPost: SSLException AFTER body was written (getResponseCode) NEVER replays!
        AtomicInteger postAfterSendCalls = new AtomicInteger();
        boolean postFailed = false;
        try {
            MiniMaxAuth.signedPost("/minimax-cloud/api/v1/signin/claim", "tok", "u1", "{}", now, u -> {
                postAfterSendCalls.incrementAndGet();
                return new MockConn(u, 0, "", null, new SSLException("peer reset after body written"));
            });
        } catch (SSLException expected) { postFailed = true; }
        check(postFailed && postAfterSendCalls.get() == 1,
                "signedPost NEVER replays to fallback after request bytes were written");
    }

    private static void testIdentityAndCheckin() throws Exception {
        long now = 1794596400000L;

        // 1) fetchIdentity parses realUserID + email/name and handles user_info / real_user_id aliases.
        MiniMaxAuth.Identity id1 = MiniMaxAuth.fetchIdentity("tok", now, u ->
                new MockConn(u, 200, "{\"statusInfo\":{\"code\":0},\"data\":{\"user_info\":{\"real_user_id\":\"10086\",\"user_email\":\"a@b.com\",\"user_name\":\"Alice\"}}}", null, null));
        check(id1 != null && "10086".equals(id1.realUserID) && "a@b.com".equals(id1.displayName()),
                "fetchIdentity parses snake_case user_info and prefers email displayName");

        MiniMaxAuth.Identity idRefused = MiniMaxAuth.fetchIdentity("tok", now, u ->
                new MockConn(u, 200, "{\"statusInfo\":{\"code\":1000048},\"data\":{\"userInfo\":{\"realUserID\":\"10086\"}}}", null, null));
        check(idRefused == null, "fetchIdentity rejects non-zero statusInfo.code");

        // 2) Check-in 401 on /signin/status sets _authRefusedBeforeClaim without calling /claim.
        AtomicInteger claimCalls = new AtomicInteger();
        JSONObject r401 = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            if (u.contains("/signin/claim")) claimCalls.incrementAndGet();
            return new MockConn(u, 401, "{\"error\":\"invalid access token\"}", null, null);
        });
        check(!r401.getBoolean("ok") && "auth_required".equals(r401.optString("outcome"))
                && r401.optBoolean("_authRefusedBeforeClaim") && claimCalls.get() == 0,
                "HTTP 401 during status read marks _authRefusedBeforeClaim with zero claims");

        // 3) statusInfo.code == 1000048 on HTTP 200 also marks _authRefusedBeforeClaim.
        JSONObject r1000048 = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            if (u.contains("/signin/claim")) claimCalls.incrementAndGet();
            return new MockConn(u, 200, "{\"statusInfo\":{\"code\":1000048,\"message\":\"token refused\"}}", null, null);
        });
        check(!r1000048.getBoolean("ok") && "auth_required".equals(r1000048.optString("outcome"))
                && r1000048.optBoolean("_authRefusedBeforeClaim") && claimCalls.get() == 0,
                "statusInfo.code=1000048 marks _authRefusedBeforeClaim");

        // 4) Non-zero statusInfo.code (non-auth) rejects without claiming.
        JSONObject rBizErr = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            if (u.contains("/signin/claim")) claimCalls.incrementAndGet();
            return new MockConn(u, 200, "{\"statusInfo\":{\"code\":5001},\"data\":{\"days\":[]}}", null, null);
        });
        check(!rBizErr.getBoolean("ok") && !rBizErr.optBoolean("_authRefusedBeforeClaim") && claimCalls.get() == 0,
                "non-zero statusInfo.code fails cleanly without claim");

        // 5) Unsorted 7-day panel claims today and computes streak accurately (3 prior + today = 4).
        JSONObject claimed = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            if (u.contains("/signin/status")) {
                return new MockConn(u, 200, weekPanel(4, 2, 3).toString(), null, null);
            }
            claimCalls.incrementAndGet();
            return new MockConn(u, 200, "{\"statusInfo\":{\"code\":0},\"data\":{\"claim_result\":1,\"points\":50}}", null, null);
        });
        check(claimed.getBoolean("ok") && "claimed".equals(claimed.getString("outcome"))
                && claimed.getBoolean("verified") && claimed.getInt("credit") == 50
                && claimed.getInt("streak") == 4 && claimCalls.get() == 1,
                "valid panel claims once and reports streak=4: " + claimed);

        // 6) Already-claimed panel computes streak=3 with zero claim calls.
        claimCalls.set(0);
        JSONObject done = MiniMaxAuth.checkin("tok", "u1", true, now, u ->
                new MockConn(u, 200, weekPanel(3, 3, 2).toString(), null, null));
        check(done.getBoolean("ok") && "done".equals(done.getString("outcome"))
                && done.getInt("streak") == 3 && claimCalls.get() == 0,
                "done panel computes streak=3 without claiming: " + done);

        // 7) Malformed panel (two is_today=true) refuses to claim.
        JSONArray dupToday = new JSONArray();
        for (int n = 1; n <= 7; n++) dupToday.put(day(n, n == 2 ? 2 : 1, n == 2 || n == 3, 50));
        JSONObject malformed = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            if (u.contains("/signin/claim")) claimCalls.incrementAndGet();
            return new MockConn(u, 200, new JSONObject().put("statusInfo", new JSONObject().put("code", 0))
                    .put("data", new JSONObject().put("days", dupToday)).toString(), null, null);
        });
        check(!malformed.getBoolean("ok") && "failed".equals(malformed.getString("outcome"))
                        && !malformed.optBoolean("claimPossible", true) && malformed.optBoolean("safeToRetry", false)
                        && claimCalls.get() == 0,
                "malformed panel with duplicate is_today never sends claim and stays retryable");

        JSONObject incomplete = MiniMaxAuth.checkin("tok", "u1", true, now, u -> {
            check(!u.contains("/signin/claim"), "an incomplete panel cannot authorize a claim");
            JSONArray days = new JSONArray().put(day(1, 2, true, 50));
            return new MockConn(u, 200, new JSONObject().put("data", new JSONObject().put("days", days)).toString(), null, null);
        });
        check("failed".equals(incomplete.optString("outcome"))
                        && !incomplete.optBoolean("claimPossible", true) && incomplete.optBoolean("safeToRetry", false),
                "incomplete panel returns retryable failed status without locking the whole day");

        // 8) End-to-end GatewayServer.performMiniMaxCheckin 401 force-refresh retry & canCommit validity.
        Path dir = Files.createTempDirectory("mini-checkin-401");
        Path cfg = dir.resolve("config.json");
        UsageLedger.init(dir.toFile());
        GatewayServer g = MiniMaxIntegrationHttpTest.setup(1, cfg, System.currentTimeMillis() + 3600_000L);
        AtomicInteger refreshCalls = new AtomicInteger();
        List<String> checkinTokens = new ArrayList<>();
        g.setMiniMaxRefreshForTests(rt -> {
            refreshCalls.incrementAndGet();
            MiniMaxAuth.SignIn next = new MiniMaxAuth.SignIn();
            next.access = "fresh-access";
            next.refresh = "fresh-refresh";
            next.expires = System.currentTimeMillis() + 3600_000L;
            return next;
        });
        g.setMiniMaxAuxForTests(new GatewayServer.MiniMaxAuxTransport() {
            @Override public List<String> models(String token) { return java.util.Collections.emptyList(); }
            @Override public JSONObject checkin(String token, String uid) throws Exception {
                checkinTokens.add(token);
                if ("old".equals(token)) {
                    return new JSONObject().put("ok", false).put("status", 401)
                            .put("outcome", "auth_required").put("_authRefusedBeforeClaim", true);
                }
                return new JSONObject().put("ok", true).put("outcome", "claimed")
                        .put("verified", true).put("credit", 50).put("streak", 2).put("uid", "real-42");
            }
        });
        JSONObject acc = MiniMaxIntegrationHttpTest.account(g);
        Method incMethod = GatewayServer.class.getDeclaredMethod("accountIncarnation", String.class, String.class);
        incMethod.setAccessible(true);
        long incarnation = (Long) incMethod.invoke(g, "minimax-code", "id:a");
        Method perform = GatewayServer.class.getDeclaredMethod("performMiniMaxCheckin", JSONObject.class, long.class);
        perform.setAccessible(true);
        CheckinCenter.MiniMaxAttempt attempt = (CheckinCenter.MiniMaxAttempt) perform.invoke(g, acc, incarnation);
        check(refreshCalls.get() == 1, "401 before claim triggers exactly one force refresh");
        check(checkinTokens.size() == 2 && "old".equals(checkinTokens.get(0)) && "fresh-access".equals(checkinTokens.get(1)),
                "checkin retries once with refreshed access token: " + checkinTokens);
        check("claimed".equals(attempt.raw.optString("outcome")) && !attempt.raw.has("_authRefusedBeforeClaim"),
                "retried checkin returns clean claimed result");
        check(attempt.canCommit.getAsBoolean(), "canCommit accepts renewed lease under unchanged incarnation");
        check("fresh-refresh".equals(MiniMaxIntegrationHttpTest.durable(cfg).getString("refresh")),
                "rotated refresh token durably persisted");

        // 9) Failure without _authRefusedBeforeClaim (e.g. post-claim error) NEVER refreshes or retries.
        checkinTokens.clear();
        g.setMiniMaxAuxForTests(new GatewayServer.MiniMaxAuxTransport() {
            @Override public List<String> models(String token) { return java.util.Collections.emptyList(); }
            @Override public JSONObject checkin(String token, String uid) throws Exception {
                checkinTokens.add(token);
                return new JSONObject().put("ok", false).put("claimStatus", 401).put("outcome", "unknown");
            }
        });
        JSONObject updatedAcc = MiniMaxIntegrationHttpTest.account(g);
        CheckinCenter.MiniMaxAttempt noRetry = (CheckinCenter.MiniMaxAttempt) perform.invoke(g, updatedAcc, incarnation);
        check(refreshCalls.get() == 1 && checkinTokens.size() == 1 && "unknown".equals(noRetry.raw.optString("outcome")),
                "post-claim failure never refreshes or retries");
    }

    private static void testDeviceDeadlineSeconds() {
        long now = 1_794_596_400_000L;
        check(MiniMaxAuth.deviceDeadlineSeconds(300L, 900L, now) == 300L, "explicit expires_in wins");
        check(MiniMaxAuth.deviceDeadlineSeconds(0L, 420L, now) == 420L, "expired_in in seconds supported");
        check(MiniMaxAuth.deviceDeadlineSeconds(0L, now + 300_500L, now) == 301L, "expired_in in epoch ms ceils to seconds");
        check(MiniMaxAuth.deviceDeadlineSeconds(0L, now - 1000L, now) == 600L, "past expired_in falls back to 600s");
        check(MiniMaxAuth.deviceDeadlineSeconds(0L, 0L, now) == 600L, "missing expiry falls back to 600s");
        check(MiniMaxAuth.deviceDeadlineSeconds(999_999L, 0L, now) == MiniMaxAuth.MAX_DEVICE_DEADLINE_SECONDS,
                "absurd expires_in clamped to MAX_DEVICE_DEADLINE_SECONDS");
        check(MiniMaxAuth.deviceDeadlineSeconds(0L, now + 999_999_000L, now) == MiniMaxAuth.MAX_DEVICE_DEADLINE_SECONDS,
                "absurd epoch ms expired_in clamped to MAX_DEVICE_DEADLINE_SECONDS");
        check(MiniMaxAuth.devicePollIntervalMs(true, 0L) == 5000L, "byUser missing interval falls back to 5000ms");
        check(MiniMaxAuth.devicePollIntervalMs(true, 2500L) == 2500L, "byUser keeps millisecond interval");
        check(MiniMaxAuth.devicePollIntervalMs(false, 0L) == 5000L, "standard missing interval falls back to 5000ms");
        check(MiniMaxAuth.devicePollIntervalMs(false, 3L) == 3000L, "standard converts seconds to ms");

        // Strict access token expires_in contract (finite integer seconds in [60s, 365d], no silent 3600s fallback)
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 3600), now) == now + 3600_000L, "valid 3600s");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 60), now) == now + 60_000L, "lower bound 60s");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", MiniMaxAuth.MAX_ACCESS_TTL_SECONDS), now) == now + MiniMaxAuth.MAX_ACCESS_TTL_SECONDS * 1000L, "upper bound 365d");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject(), now) == -1L, "missing expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 0), now) == -1L, "zero expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", -10), now) == -1L, "negative expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 59), now) == -1L, "sub-minute expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", MiniMaxAuth.MAX_ACCESS_TTL_SECONDS + 1L), now) == -1L, "over-365d expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 1796470000000L), now) == -1L, "epoch ms mistakenly passed as expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", Long.MAX_VALUE), now) == -1L, "Long.MAX_VALUE overflow rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", 120.5), now) == -1L, "fractional expires_in rejected");
        check(MiniMaxAuth.parseAccessExpiresAtMs(new JSONObject().put("expires_in", "3600"), now) == -1L, "string expires_in rejected");

        // refreshChecked rejects missing/invalid expires_in as OUTCOME_UNKNOWN
        for (String badBody : new String[]{
                "{\"access_token\":\"acc\",\"refresh_token\":\"rt_new\"}",
                "{\"access_token\":\"acc\",\"refresh_token\":\"rt_new\",\"expires_in\":0}",
                "{\"access_token\":\"acc\",\"refresh_token\":\"rt_new\",\"expires_in\":999999999999}"
        }) {
            boolean rejectedUnknown = false;
            try {
                MiniMaxAuth.refreshChecked("rt_old", u -> new MockConn(u, 200, badBody, null, null));
            } catch (MiniMaxAuth.RefreshFailure rf) {
                rejectedUnknown = rf.kind == MiniMaxAuth.RefreshFailure.Kind.OUTCOME_UNKNOWN && !rf.definitelyNotSent();
            }
            check(rejectedUnknown, "refreshChecked rejects invalid expires_in as OUTCOME_UNKNOWN: " + badBody);
        }
        // Aligned with opencode-minimax-auth 0.2.13: omitted or unchanged refresh_token keeps the existing value.
        for (String reuseBody : new String[]{
                "{\"access_token\":\"acc_reuse\",\"expires_in\":3600}",
                "{\"access_token\":\"acc_reuse\",\"refresh_token\":\"rt_old\",\"expires_in\":3600}"
        }) {
            MiniMaxAuth.SignIn reused;
            try {
                reused = MiniMaxAuth.refreshChecked("rt_old", u -> new MockConn(u, 200, reuseBody, null, null));
            } catch (MiniMaxAuth.RefreshFailure unexpected) {
                throw new AssertionError("refreshChecked should allow omitted/unchanged refresh_token: " + reuseBody, unexpected);
            }
            check("acc_reuse".equals(reused.access) && "rt_old".equals(reused.refresh) && reused.expires > now,
                    "refreshChecked keeps existing refresh_token when omitted/unchanged: " + reuseBody);
        }
        // Transient HTTP 429/502/503 returns TRANSIENT_REFUSAL (fenceReleasable=true, not signedOut).
        for (int transientStatus : new int[]{429, 500, 502, 503}) {
            boolean transientOk = false;
            try {
                MiniMaxAuth.refreshChecked("rt_old", u -> new MockConn(u, transientStatus, "{\"error\":\"rate_limit\"}", null, null));
            } catch (MiniMaxAuth.RefreshFailure rf) {
                transientOk = rf.kind == MiniMaxAuth.RefreshFailure.Kind.TRANSIENT_REFUSAL
                        && rf.fenceReleasable() && !rf.signedOut && !rf.definitelyNotSent();
            }
            check(transientOk, "refreshChecked classifies HTTP " + transientStatus + " as TRANSIENT_REFUSAL");
        }
    }

    private static void testJournalCapacityDoesNotPoisonOrBreakUnexpiredLease() throws Exception {
        Path dir = Files.createTempDirectory("mini-journal-cap");
        Path cfg = dir.resolve("config.json");
        UsageLedger.init(dir.toFile());
        // Pre-fill 1-segment MiniMax journal to full capacity (512 entries)
        MiniMaxRefreshJournal journal = MiniMaxTestJournal.fixture(dir.toFile(), 1);
        for (int i = 0; i < MiniMaxRefreshJournal.SEGMENT_RECORDS; i++) {
            MiniMaxRefreshJournal.Ticket t = journal.begin("hist-" + i, "hist-rt-" + i);
            journal.complete(t);
        }
        // Account expires in 5 minutes (inside 10-minute proactive ahead window, but still unexpired!)
        long expiresSoon = System.currentTimeMillis() + 300_000L;
        GatewayServer g = MiniMaxIntegrationHttpTest.setup(1, cfg, expiresSoon);
        g.setMiniMaxJournalForTests(journal);
        AtomicInteger refreshCalls = new AtomicInteger();
        g.setMiniMaxRefreshForTests(rt -> {
            refreshCalls.incrementAndGet();
            throw new AssertionError("full journal must never send refresh HTTP call");
        });
        try {
            // 1) Diagnostics exposes MiniMax journal full watermark cleanly
            fi.iki.elonen.NanoHTTPD.Response diagResp = g.serve(
                    RoutingSetupOfflineTest.request("127.0.0.1", "/api/providers/diagnostics", "GET", "", null));
            JSONObject diag = new JSONObject(ResponsesGatewayOfflineTest.read(diagResp.getData()));
            diagResp.close();
            JSONObject mmJournalDiag = diag.getJSONObject("refreshFence").getJSONObject("miniMaxJournal");
            check(mmJournalDiag.getInt("entries") == MiniMaxRefreshJournal.SEGMENT_RECORDS
                            && mmJournalDiag.getInt("limit") == MiniMaxRefreshJournal.SEGMENT_RECORDS
                            && mmJournalDiag.getInt("segments") == 1
                            && mmJournalDiag.getBoolean("full")
                            && "full".equals(mmJournalDiag.getString("status")),
                    "diagnostics surfaces MiniMax journal full watermark: " + mmJournalDiag);

            // 1b) Background scheduler stops ahead-renewal when journal >= 90%
            JSONObject acc = MiniMaxIntegrationHttpTest.account(g);
            Method schedDeadline = GatewayServer.class.getDeclaredMethod("scheduledTokenDeadline", String.class, JSONObject.class);
            schedDeadline.setAccessible(true);
            long dl = (Long) schedDeadline.invoke(g, "minimax-code", acc);
            check(dl == Long.MAX_VALUE, "background scheduledTokenDeadline pauses MiniMax ahead renewal when journal >= 90%");

            // 2) Proactive ahead renewal (!force, unexpired access) reuses still-valid lease and does NOT poison!
            Method miniLease = GatewayServer.class.getDeclaredMethod(
                    "miniLease", JSONObject.class, boolean.class, MiniMaxLifecycle.Lease.class);
            miniLease.setAccessible(true);
            MiniMaxLifecycle.Lease first = (MiniMaxLifecycle.Lease) miniLease.invoke(g, acc, false, null);
            check(first != null && "old".equals(first.credentials.access) && refreshCalls.get() == 0,
                    "unexpired lease reused when journal full without network call");

            // Calling again must STILL succeed (proves entry was NOT poisoned!)
            MiniMaxLifecycle.Lease second = (MiniMaxLifecycle.Lease) miniLease.invoke(g, acc, false, null);
            check(second != null && "old".equals(second.credentials.access) && refreshCalls.get() == 0,
                    "second acquire proves account was NOT poisoned by CapacityExceeded");

            // 3) Forced renewal (401) at full capacity throws RefreshNotSent (cause CapacityExceeded), STILL without poisoning!
            boolean gotRefreshNotSent = false;
            try {
                miniLease.invoke(g, acc, true, second);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                gotRefreshNotSent = cause instanceof MiniMaxLifecycle.RefreshNotSent
                        && cause.getCause() instanceof MiniMaxRefreshJournal.CapacityExceeded;
            }
            check(gotRefreshNotSent && refreshCalls.get() == 0,
                    "forced renewal at full journal surfaces RefreshNotSent(CapacityExceeded) with zero sends");

            // Even after forced renewal failed on CapacityExceeded, account is STILL not poisoned!
            MiniMaxLifecycle.Lease third = (MiniMaxLifecycle.Lease) miniLease.invoke(g, acc, false, null);
            check(third != null && "old".equals(third.credentials.access),
                    "forced CapacityExceeded still leaves account unpoisoned");
        } finally {
            g.retireForRestore();
        }
    }

    public static void main(String[] args) throws Exception {
        testAgentFallback();
        testIdentityAndCheckin();
        testDeviceDeadlineSeconds();
        testJournalCapacityDoesNotPoisonOrBreakUnexpiredLease();
        System.out.println("MiniMaxAccountApiHardeningOfflineTest PASS: " + checks + " checks");
    }
}
