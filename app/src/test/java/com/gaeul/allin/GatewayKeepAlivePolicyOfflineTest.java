package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;

/** Unit tests for freeze detection, prompt suppression/escalation, and extended audio recovery. */
public final class GatewayKeepAlivePolicyOfflineTest {
    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. Heartbeat gap freeze detection
        GatewayKeepAlivePolicy.HeartbeatEvaluation normal = GatewayKeepAlivePolicy.evaluateHeartbeatGap(
                true, true, 10_000L, 55_000L, GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS);
        check(!normal.freezeDetected && normal.gapSeconds == 45L, "45s probe cadence is normal");

        GatewayKeepAlivePolicy.HeartbeatEvaluation stalled = GatewayKeepAlivePolicy.evaluateHeartbeatGap(
                true, true, 10_000L, 260_000L, GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS);
        check(stalled.freezeDetected && stalled.gapSeconds == 250L, "250s stall triggers freeze detection");

        GatewayKeepAlivePolicy.HeartbeatEvaluation disabled = GatewayKeepAlivePolicy.evaluateHeartbeatGap(
                false, true, 10_000L, 400_000L, GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS);
        check(!disabled.freezeDetected, "disabled gateway does not report freeze");

        GatewayKeepAlivePolicy.HeartbeatEvaluation rebootOrLongSuspend = GatewayKeepAlivePolicy.evaluateHeartbeatGap(
                true, true, 10_000L, 10_000L + 26L * 3600_000L, GatewayKeepAlivePolicy.STEADY_PROBE_INTERVAL_MS);
        check(!rebootOrLongSuspend.freezeDetected, "implausible multi-day jump ignored");

        // 2. Clean healthy device: never triggers upgrade prompt
        long now = 1_800_000_000_000L;
        GatewayKeepAlivePolicy.Snapshot clean = new GatewayKeepAlivePolicy.Snapshot();
        clean.now = now;
        clean.batteryKnown = true;
        clean.batteryIgnored = true;
        clean.notificationsKnown = true;
        clean.notificationsOk = true;
        clean.backgroundRestrictedKnown = true;
        clean.backgroundRestricted = false;
        clean.dataSaverKnown = true;
        clean.dataSaverRestricted = false;
        JSONObject cleanRes = GatewayKeepAlivePolicy.evaluateUpgradePrompt(clean);
        check(!cleanRes.optBoolean("shouldPrompt"), "healthy device stays quiet");

        // 3. Hard OS restriction immediately surfaces critical upgrade prompt
        clean.backgroundRestricted = true;
        JSONObject restrictedRes = GatewayKeepAlivePolicy.evaluateUpgradePrompt(clean);
        check(restrictedRes.optBoolean("shouldPrompt") && "critical".equals(restrictedRes.optString("severity")),
                "isBackgroundRestricted triggers critical prompt: " + restrictedRes);
        check(restrictedRes.getJSONArray("missingItems").toString().contains("powersave"),
                "prompts user to remove background restriction");

        // 4. Freeze count + battery whitelist absent => prompts even if backgroundRestricted wasn't flagged
        GatewayKeepAlivePolicy.Snapshot frozen = new GatewayKeepAlivePolicy.Snapshot();
        frozen.now = now;
        frozen.batteryKnown = true;
        frozen.batteryIgnored = false;
        frozen.notificationsKnown = true;
        frozen.notificationsOk = true;
        frozen.suspectedFreezeCount = 1;
        frozen.lastFreezeGapSeconds = 240;
        JSONObject freezeRes = GatewayKeepAlivePolicy.evaluateUpgradePrompt(frozen);
        check(freezeRes.optBoolean("shouldPrompt") && freezeRes.getJSONArray("missingItems").toString().contains("battery")
                        && freezeRes.getJSONArray("missingItems").toString().contains("audio"),
                "freeze + missing battery suggests battery & MediaSession audio: " + freezeRes);

        // 5. Cooldown respects 24h suppression, UNLESS freeze count worsens by >= 2
        frozen.dismissedAt = now - 3600_000L;
        frozen.dismissedEventCount = 1;
        JSONObject cooled = GatewayKeepAlivePolicy.evaluateUpgradePrompt(frozen);
        check(!cooled.optBoolean("shouldPrompt") && cooled.optBoolean("suppressedByCooldown"),
                "prompt respects 24h dismiss cooldown when unchanged");

        frozen.suspectedFreezeCount = 3;
        JSONObject worsened = GatewayKeepAlivePolicy.evaluateUpgradePrompt(frozen);
        check(worsened.optBoolean("shouldPrompt") && !worsened.optBoolean("suppressedByCooldown"),
                "worsening freezes penetrate cooldown to re-alert user: " + worsened);

        // 6. When already using MediaSession audio, repeated freezes escalate to optional Accessibility
        GatewayKeepAlivePolicy.Snapshot audioStillFrozen = new GatewayKeepAlivePolicy.Snapshot();
        audioStillFrozen.now = now;
        audioStillFrozen.batteryKnown = true;
        audioStillFrozen.batteryIgnored = true;
        audioStillFrozen.notificationsKnown = true;
        audioStillFrozen.notificationsOk = true;
        audioStillFrozen.audioEnabled = true;
        audioStillFrozen.suspectedFreezeCount = 2;
        audioStillFrozen.lastFreezeGapSeconds = 300;
        JSONObject escalate = GatewayKeepAlivePolicy.evaluateUpgradePrompt(audioStillFrozen);
        check(escalate.optBoolean("shouldPrompt")
                        && escalate.getJSONArray("missingItems").toString().contains("accessibility"),
                "repeated freezes with audio already on recommend optional accessibility: " + escalate);

        // 7. Once accessibility is enabled and no hard shortcomings remain, stop prompting
        audioStillFrozen.accessibilityEnabled = true;
        check(!GatewayKeepAlivePolicy.evaluateUpgradePrompt(audioStillFrozen).optBoolean("shouldPrompt"),
                "no prompt once accessibility and basics are complete");

        // 8. Extended audio recovery keeps original 5-step backoff + 60s tail
        AudioRetryPolicy policy = new AudioRetryPolicy();
        for (long expected : AudioRetryPolicy.DELAYS_MS) {
            check(policy.nextDelayWithExtendedMs() == expected, "preserves fast retry step " + expected);
        }
        check(policy.nextDelayWithExtendedMs() == AudioRetryPolicy.EXTENDED_RECOVERY_DELAY_MS,
                "extended recovery avoids permanent death");
        policy.onCallOrFocusResumed();
        check(policy.attemptsUsed() == 0, "focus recovery clears retry attempts");

        // 9. GatewayServer /api/permissions, /api/permissions/prompt-dismiss, and request activity hook
        JSONObject cfg = new JSONObject()
                .put("setup", new JSONObject().put("done", true))
                .put("server", new JSONObject().put("authKey", "fixture-auth"))
                .put("providers", new JSONArray());
        GatewayServer srv = RoutingSetupOfflineTest.server(cfg);
        java.util.List<Integer> activityEvents = new java.util.ArrayList<>();
        srv.setRequestActivityListener(activityEvents::add);
        try {
            fi.iki.elonen.NanoHTTPD.Response permResp = srv.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/api/permissions", "GET", "", null));
            check(permResp.getStatus().getRequestStatus() == 200, "/api/permissions returns 200");
            String permJson = new String(permResp.getData().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            JSONObject permBody = new JSONObject(permJson);
            check(permBody.optBoolean("ok") && permBody.has("freeze") && permBody.has("upgradePrompt"),
                    "permissions response exposes freeze & upgradePrompt: " + permJson);

            fi.iki.elonen.NanoHTTPD.Response dismissBad = srv.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/api/permissions/prompt-dismiss", "POST", "{bad", null));
            check(dismissBad.getStatus().getRequestStatus() == 400, "invalid prompt-dismiss JSON rejected");

            fi.iki.elonen.NanoHTTPD.Response dismissOk = srv.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/api/permissions/prompt-dismiss", "POST",
                    new JSONObject().put("totalIncidents", 3).toString(), null));
            check(dismissOk.getStatus().getRequestStatus() == 500,
                    "valid dismissal without an Android preference store must report persistence failure");

            fi.iki.elonen.NanoHTTPD.Response modelReject = srv.serve(RoutingSetupOfflineTest.request(
                    "127.0.0.1", "/v1/models", "GET", "", "fixture-auth"));
            modelReject.close();
            check(activityEvents.contains(1) && activityEvents.get(activityEvents.size() - 1) == 0,
                    "ForwardRequestGate notifies active > 0 then 0 on completion: " + activityEvents);
        } finally {
            srv.stop();
        }

        System.out.println("GatewayKeepAlivePolicyOfflineTest PASS");
    }
}
