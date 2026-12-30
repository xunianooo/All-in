package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import com.gaeul.allin.json.JSONTokener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Qoder CN 每日奖励：移植自 L0NE-6/Qoder-Daily（MIT）。
 *
 * - 每日活动来自 GET /sash/api/v1/me/campaigns（CLAIM_BENEFIT + CREDITS + 每日特征），
 *   奖励实例每天 10:00（UTC+8）刷新：10:00 前不碰上一实例；
 * - 旧接口 /sash/api/v1/me/daily-check-in/status|claim 作为活动列表没下发每日奖励时的兜底；
 * - Pro 升级包：先 /pro-upgrade/eligibility → /pro-upgrade/claim，404 时从 campaigns 发现
 *   （标题含 pro/upgrade 或面值 ≥1000，隐藏面值用 GET /campaigns/{id}/reward 核实）；
 * - claim 结果按 Qoder-Daily 的 claim_response_verdict 解析（CLAIMED/GRANTED/SUCCESS、
 *   replayed、409 ALREADY、failureCode 文案）。
 * 不合成客户端设备身份（UMID），只使用账号已有的 access/device token + 最小头。
 */
final class QoderCheckin {
    static final String PROVIDER = "qoder_cn";
    private static final String API_BASE = "https://openapi.qoder.com.cn";
    private static final String URL = API_BASE + "/sash/api/v1/me/campaigns";
    private static final String REWARD_URL = API_BASE + "/sash/api/v1/me/campaigns/%s/reward";
    private static final String DAILY_URL = "https://gateway.qoder.com.cn/sash/api/v1/me/daily-check-in/status";
    private static final String DAILY_CLAIM_URL = API_BASE + "/sash/api/v1/me/daily-check-in/claim";
    private static final String PRO_ELIGIBILITY_URL = API_BASE + "/sash/api/v1/me/pro-upgrade/eligibility";
    private static final String PRO_CLAIM_URL = API_BASE + "/sash/api/v1/me/pro-upgrade/claim";
    private static final String QUOTA_URL = API_BASE + "/api/v2/quota/usage";
    private static final long DAY_MS = 24L * 60L * 60L * 1000L;
    private static final TimeZone CN = TimeZone.getTimeZone("GMT+08:00");
    private static final Pattern PRO_WORD = Pattern.compile("(^|[\\s_-])pro($|[\\s_-])");
    /** 旧 /daily-check-in 接口与 Pro 端点不是真实 campaignId：给 CheckinCenter 的伪 ID。 */
    static final String LEGACY_CAMPAIGN_ID = "legacy_daily_checkin";
    static final String PRO_CAMPAIGN_ID = "pro_upgrade";

    private QoderCheckin() { }

    static boolean eligible(JSONObject account) {
        return !token(account).isEmpty();
    }

    private static String token(JSONObject account) {
        if (account == null) return "";
        String device = account.optString("deviceToken", "").trim();
        if (!device.isEmpty()) return device;
        if (account.optBoolean("deviceChat", false) || "pat".equals(account.optString("authSource"))) {
            return account.optString("token", "").trim();
        }
        return "";
    }

    static JSONObject state(String outcome, String message) {
        return new JSONObject().put("outcome", outcome).put("message", message).put("claimPossible", false);
    }

    // ================= 状态查询 =================

    static JSONObject status(JSONObject account, long now, GatewayServer.VendorConnectionFactory transport) throws IOException {
        JSONObject campaignsBody;
        try {
            campaignsBody = callUrl(account, URL, "GET", false, transport);
        } catch (IOException failure) {
            return state("failed", "Qoder CN 奖励活动查询失败，请稍后再查");
        }
        int http = campaignsBody.optInt("httpStatus", 0);
        if (http != 200) {
            return state(http == 401 || http == 403 ? "auth_required" : "failed", "Qoder CN 活动查询失败（HTTP " + http + "）");
        }
        JSONArray rows = campaignRows(campaignsBody);
        if (rows == null) throw new IOException("Missing campaign list");

        boolean windowOpen = utc8Hour(now) >= 10;   // 今日奖励实例 10:00（UTC+8）才刷新
        JSONObject dailyClaimable = null, dailyClaimed = null, otherClaimed = null;
        JSONObject proCampaignClaimable = null, proCampaignClaimed = null;
        List<JSONObject> otherClaimables = new ArrayList<>();
        long nextStart = Long.MAX_VALUE;

        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) throw new IOException("Malformed campaign");
            if (!"CLAIM_BENEFIT".equals(row.optString("actionType", ""))) continue;
            String id = row.optString("campaignId", "");
            long start = AccountRoutingPolicy.time(row.opt("startAt"));
            long end = AccountRoutingPolicy.time(row.opt("endAt"));
            if (!validId(id) || start <= 0 || end <= start) throw new IOException("Malformed campaign window");
            if (now < start) { nextStart = Math.min(nextStart, start); continue; }
            if (now >= end) continue;
            String claimStatus = row.optString("claimStatus", "").toUpperCase(Locale.ROOT);
            boolean claimed = "CLAIMED".equals(claimStatus);
            boolean claimable = "CLAIMABLE".equals(claimStatus);
            if (!claimed && !claimable) continue;
            if (campaignIsDaily(row)) {
                if (!windowOpen) continue;   // 10:00 前绝不请求上一实例
                if (claimable) {
                    if (dailyClaimable == null) dailyClaimable = campaignClaimable(row, start, end, "每日奖励可领取");
                } else if (dailyClaimed == null) {
                    dailyClaimed = campaignClaimed(row, start, end, "今日每日奖励已领取");
                }
            } else if (campaignLooksLikeProUpgrade(row)) {
                if (claimable) {
                    if (proCampaignClaimable == null) proCampaignClaimable = campaignClaimable(row, start, end, "Pro 升级包可领取");
                } else if (proCampaignClaimed == null) {
                    proCampaignClaimed = campaignClaimed(row, start, end, "Pro 升级包已领取过");
                }
            } else if (claimable) {
                otherClaimables.add(campaignClaimable(row, start, end, "本轮活动可领取"));
            } else {
                if (otherClaimed == null) otherClaimed = campaignClaimed(row, start, end, "本轮活动已领取");
            }
        }

        // 1) 今日每日活动（权威）
        if (dailyClaimable != null) return dailyClaimable;
        if (dailyClaimed != null) return dailyClaimed;

        // 1b) 其他任务中心活动：唯一可领取的直接返回（保持旧行为）；多个候选不猜、不提交领取
        if (otherClaimables.size() == 1) {
            JSONObject only = otherClaimables.get(0);
            JSONObject probed = probeReward(account, transport, only);
            if (probed != null) return probed;
            return only;
        }
        if (otherClaimables.size() > 1) {
            return state("failed", "奖励活动列表存在多个可领取活动，无法确定领取对象，未提交领取");
        }

        // 2) 旧 /daily-check-in 接口兜底
        JSONObject legacy;
        try { legacy = dailyStatus(account, now, transport); }
        catch (IOException failure) { legacy = state("failed", "每日签到状态暂时无法查询"); }
        if ("claimable".equals(legacy.optString("outcome")) || "done".equals(legacy.optString("outcome"))) {
            return legacy;
        }

        // 3) Pro 升级包：现行 eligibility 端点 → campaigns 发现 → /reward 探测
        JSONObject pro = proStatus(account, now, transport, proCampaignClaimable);
        if (pro != null) return pro;
        String proNote = proCampaignClaimed != null ? "Pro 升级包已领取过" : "";

        // 4) 其他已领取的 CLAIM_BENEFIT 活动（旧行为）
        if (otherClaimed != null) {
            otherClaimed.put("dailyQueryOutcome", legacy.optString("outcome"));
            return otherClaimed;
        }

        // 5) 没有可领取的
        JSONObject answer = state("not_offered", "官方奖励活动列表当前未提供可领取的每日奖励，不能据此判断签到功能不存在")
                .put("reasonCode", "no_reward_campaign");
        if (nextStart != Long.MAX_VALUE) answer.put("nextAt", nextStart);
        if (!windowOpen) {
            answer.put("outcome", "not_checked").put("reasonCode", "daily_window_not_open")
                    .put("message", "Qoder 今日奖励实例 10:00（UTC+8）才刷新，10:05 后再查询领取；当前不会请求上一实例。");
        } else if ("daily_disabled".equals(legacy.optString("outcome"))) {
            // 旧接口停用只是背景信息；今天真正的结论是活动列表没有下发每日奖励，不把它显示成故障。
            answer.put("outcome", "not_offered").put("reasonCode", "no_reward_campaign")
                    .put("message", "今日奖励活动列表未下发每日奖励（每天 10:00 UTC+8 刷新，可能今日已领取或本号未投放；旧签到接口已停用）。"
                            + (proNote.isEmpty() ? "" : proNote + "。")
                            + "可在官方客户端核对当前账号。");
        } else {
            // 旧签到状态 unknown/failed/auth_required：不猜、不自动尝试领取
            String legacyOutcome = legacy.optString("outcome");
            answer.put("outcome", "auth_required".equals(legacyOutcome) ? "auth_required" : "unknown")
                    .put("reasonCode", "daily_confirmation_required")
                    .put("message", "奖励活动列表未提供可领取的每日奖励；" + legacy.optString("message")
                            + "。请在官方客户端核对，不会自动尝试领取。");
        }
        answer.put("dailyQueryOutcome", legacy.optString("outcome"));
        for (String field : new String[]{"dailyStatus", "dailyNextAt"}) {
            if (legacy.has(field)) answer.put(field, legacy.opt(field));
        }
        return answer;
    }

    private static JSONArray campaignRows(JSONObject body) {
        JSONArray campaigns = body.optJSONArray("campaigns");
        JSONObject data = body.optJSONObject("data");
        if (campaigns == null && data != null) campaigns = data.optJSONArray("campaigns");
        return campaigns;
    }

    private static JSONObject campaignClaimable(JSONObject row, long start, long end, String message) {
        return state("claimable", message).put("campaignId", row.optString("campaignId", ""))
                .put("campaignStart", start).put("campaignEnd", end)
                .put("verified", false).put("claimPossible", true);
    }

    private static JSONObject campaignClaimed(JSONObject row, long start, long end, String message) {
        JSONObject answer = state("done", message).put("campaignId", row.optString("campaignId", ""))
                .put("campaignStart", start).put("campaignEnd", end)
                .put("verified", true).put("claimPossible", false);
        setCredit(answer, row.optJSONObject("benefit") == null ? row : row.optJSONObject("benefit"));
        return answer;
    }

    /** 每日活动判据（Qoder-Daily campaign_is_daily）：CLAIM_BENEFIT + CREDITS + 非限定范围 + 每日特征。 */
    static boolean campaignIsDaily(JSONObject row) {
        if (row == null) return false;
        if (!"CLAIM_BENEFIT".equals(row.optString("actionType", ""))) return false;
        JSONObject benefit = row.optJSONObject("benefit");
        if (benefit == null || !"CREDITS".equalsIgnoreCase(benefit.optString("kind", ""))) return false;
        if (!(row.opt("campaignId") instanceof String) || row.optString("campaignId", "").trim().isEmpty()) return false;
        if (campaignScopeIsLimited(row)) return false;
        String title = campaignTitle(row).toLowerCase(Locale.ROOT);
        if (title.contains("sonus") || title.contains("sota")) return false;
        if (title.contains("每日") || title.contains("每天") || title.contains("daily") || title.contains("every day")) return true;
        long start = AccountRoutingPolicy.time(row.opt("startAt"));
        long end = AccountRoutingPolicy.time(row.opt("endAt"));
        JSONObject validity = benefit.optJSONObject("validity");
        double days = validity == null ? 0 : number(validity.opt("days"));
        return start > 0 && end > start && end <= start + DAY_MS
                && number(benefit.opt("amount")) == 100.0 && days == 30.0;
    }

    static boolean campaignScopeIsLimited(JSONObject row) {
        if (row == null) return false;
        JSONObject benefit = row.optJSONObject("benefit");
        if (benefit == null) return false;
        JSONObject scope = benefit.optJSONObject("modelScope");
        if (scope == null || scope.length() == 0) return false;
        JSONObject series = scope.optJSONObject("modelSeries");
        return !(series != null && "ALL_MODELS".equals(series.optString("key", "")));
    }

    static boolean campaignLooksLikeProUpgrade(JSONObject row) {
        if (row == null || campaignScopeIsLimited(row)) return false;
        String title = campaignTitle(row).toLowerCase(Locale.ROOT);
        if (title.contains("sonus") || title.contains("sota")) return false;
        for (String key : new String[]{"campaignKey", "title", "name", "campaignName"}) {
            String value = row.optString(key, "").toLowerCase(Locale.ROOT);
            if (value.contains("upgrade") || PRO_WORD.matcher(value).find()) return true;
        }
        JSONObject benefit = row.optJSONObject("benefit");
        return benefit != null && "CREDITS".equalsIgnoreCase(benefit.optString("kind", ""))
                && number(benefit.opt("amount")) >= 1000;
    }

    private static String campaignTitle(JSONObject row) {
        for (String key : new String[]{"title", "name", "campaignName", "campaignKey"}) {
            String value = row.optString(key, "");
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return "";
    }

    // ================= 旧 /daily-check-in =================

    private static JSONObject dailyStatus(JSONObject account, long now, GatewayServer.VendorConnectionFactory transport) throws IOException {
        JSONObject body = callUrl(account, DAILY_URL, "GET", false, transport);
        int http = body.optInt("httpStatus", 0);
        if (http != 200) {
            return state(http == 401 || http == 403 ? "auth_required" : "failed", "每日签到查询失败（HTTP " + http + "）");
        }
        JSONObject data = body.optJSONObject("data");
        if (data != null) body = data;
        String status = body.optString("status", "").toUpperCase(Locale.ROOT);
        // Only the legacy endpoint contract is handled here; unknown states stay unknown.
        if (!status.matches("[A-Z_]{1,48}")) throw new IOException("Invalid daily status");
        double rewardCredits = number(body.opt("rewardCredits"));
        JSONObject result;
        if ("DISABLED".equals(status)) {
            result = state("daily_disabled", "官方旧每日签到接口当前停用（DISABLED）");
        } else if ("CLAIMED".equals(status) && claimedToday(body.opt("lastClaimedAt"), now)) {
            result = state("done", "旧版签到：今日已签到").put("verified", true).put("claimPossible", false)
                    .put("evidenceType", "official_daily_checkin");
            if (rewardCredits > 0) result.put("credit", rewardCredits).put("unit", "积分");
        } else if ("CLAIMABLE".equals(status) || "CLAIMED".equals(status)) {
            long[] bounds = dayBounds(now);
            result = state("claimable", "旧版每日签到可领取" + (rewardCredits > 0 ? "（+" + (long) rewardCredits + " 积分）" : ""))
                    .put("campaignId", LEGACY_CAMPAIGN_ID).put("campaignStart", bounds[0]).put("campaignEnd", bounds[1])
                    .put("verified", false).put("claimPossible", true);
        } else {
            result = state("unknown", "官方每日签到返回 " + status + "，需进一步核对领取规则");
        }
        result.put("dailyStatus", status);
        long next = AccountRoutingPolicy.time(body.opt("nextClaimAt"));
        if (next > now) result.put("dailyNextAt", next);
        // rewardCredits is configured reward, not evidence that any credit was claimed.
        return result;
    }

    // ================= Pro 升级包 =================

    /** 返回可领取的 Pro 状态；没有可领的返回 null（已领取过由调用方附注）。 */
    private static JSONObject proStatus(JSONObject account, long now, GatewayServer.VendorConnectionFactory transport,
                                       JSONObject campaignClaimable) {
        // 1) 官方现行 Pro 升级包接口
        try {
            JSONObject response = callUrl(account, PRO_ELIGIBILITY_URL, "GET", false, transport);
            if (response.optInt("httpStatus", 0) == 200) {
                JSONObject data = response.optJSONObject("data");
                if (data == null) data = response;
                if (Boolean.TRUE.equals(data.opt("eligible"))) {
                    long[] bounds = dayBounds(now);
                    return state("claimable", "官方 Pro 升级包可领取").put("campaignId", PRO_CAMPAIGN_ID)
                            .put("campaignStart", bounds[0]).put("campaignEnd", bounds[1])
                            .put("verified", false).put("claimPossible", true);
                }
            }
        } catch (IOException ignored) { }
        // 2) campaigns 里按标题/面值识别出来的 Pro 活动
        return campaignClaimable;
    }

    /** 只读 GET /campaigns/{id}/reward 核实面值；CREDITS 且 ≥1000 才认作 Pro 升级包。 */
    private static JSONObject probeReward(JSONObject account, GatewayServer.VendorConnectionFactory transport, JSONObject claimable) {
        String campaignId = claimable == null ? "" : claimable.optString("campaignId", "");
        if (!validId(campaignId)) return null;
        try {
            JSONObject reward = callUrl(account, String.format(Locale.ROOT, REWARD_URL, campaignId), "GET", false, transport);
            if (reward.optInt("httpStatus", 0) != 200) return null;
            JSONObject data = reward.optJSONObject("data");
            if (data == null) data = reward;
            JSONObject benefit = data.optJSONObject("benefit");
            String kind = firstText(data.optString("kind", ""), benefit == null ? "" : benefit.optString("kind", "")).toUpperCase(Locale.ROOT);
            double amount = number(benefit != null ? benefit.opt("amount") : data.opt("amount"));
            if (!"CREDITS".equals(kind) || amount < 1000) return null;
            return state("claimable", "Pro 升级包可领取（面值 " + (long) amount + " 积分）")
                    .put("campaignId", campaignId)
                    .put("campaignStart", claimable.optLong("campaignStart", 0))
                    .put("campaignEnd", claimable.optLong("campaignEnd", 0))
                    .put("verified", false).put("claimPossible", true)
                    .put("proUpgrade", true);
        } catch (IOException ignored) {
            return null;
        }
    }

    // ================= 领取 =================

    static JSONObject claim(JSONObject account, String id, GatewayServer.VendorConnectionFactory transport) throws IOException {
        if (LEGACY_CAMPAIGN_ID.equals(id)) return claimLegacy(account, transport);
        if (PRO_CAMPAIGN_ID.equals(id)) return claimProEndpoint(account, transport);
        if (!validId(id)) throw new IOException("Invalid campaign ID");
        JSONObject body = callUrl(account, URL + "/" + id + "/claim", "POST", true, transport);
        Verdict verdict = claimVerdict(body);
        if ("already".equals(verdict.kind)) {
            return state("done", verdict.message.isEmpty() ? "活动已领取" : verdict.message).put("verified", true).put("claimPossible", false);
        }
        if (!"claimed".equals(verdict.kind)) throw new IOException(verdict.message);
        JSONObject answer = state("claimed", verdict.message.isEmpty() ? "官方已确认本轮领取" : verdict.message).put("verified", true);
        if (verdict.amount > 0) answer.put("credit", verdict.amount).put("unit", "积分");
        else setCredit(answer, body.optJSONObject("benefit") != null ? body : (body.optJSONObject("data") == null ? body : body.optJSONObject("data")));
        return answer;
    }

    private static JSONObject claimLegacy(JSONObject account, GatewayServer.VendorConnectionFactory transport) throws IOException {
        JSONObject body = callUrl(account, DAILY_CLAIM_URL, "POST", true, transport);
        int http = body.optInt("httpStatus", 0);
        JSONObject data = body.optJSONObject("data");
        if (data == null) data = body;
        Verdict verdict = claimVerdict(body);
        if ("already".equals(verdict.kind)) {
            return state("done", "旧版签到：今日已签到").put("verified", true).put("claimPossible", false);
        }
        if ("ALREADY_CLAIMED".equalsIgnoreCase(data.optString("result", ""))) {
            return state("done", "旧版签到：今日已签到").put("verified", true).put("claimPossible", false);
        }
        // 旧接口无错误码的空体 409 按既有契约表示「今日已签到」；带明确 failureCode/errorCode 的冲突不冒充已签到。
        String failureCode = firstText(data.optString("failureCode", ""), body.optString("failureCode", ""),
                data.optString("errorCode", ""), body.optString("errorCode", "")).toUpperCase(Locale.ROOT);
        if (http == 409 && failureCode.isEmpty()) {
            return state("done", "旧版签到：今日已签到").put("verified", true).put("claimPossible", false);
        }
        // 空 200（{} / 非 JSON）不代表领取成功；必须显式 success:true 或官方 CLAIMED 状态。
        boolean explicitOk = Boolean.TRUE.equals(data.opt("success")) || "claimed".equals(verdict.kind);
        if (http != 200 || !explicitOk || Boolean.FALSE.equals(data.opt("success"))) {
            String detail = verdict.message.isEmpty() ? "" : ("：" + verdict.message);
            throw new IOException("旧版签到领取失败（HTTP " + http + detail + "）");
        }
        double reward = number(data.opt("rewardCredits"));
        JSONObject answer = state("claimed", reward > 0 ? "旧版签到成功 +" + (long) reward + " 积分" : "旧版签到已受理，积分到账待回读确认")
                .put("verified", true);
        if (reward > 0) answer.put("credit", reward).put("unit", "积分");
        return answer;
    }

    private static JSONObject claimProEndpoint(JSONObject account, GatewayServer.VendorConnectionFactory transport) throws IOException {
        Double before = quotaRemaining(account, transport);
        JSONObject body = callUrl(account, PRO_CLAIM_URL, "POST", true, transport);
        Verdict verdict = claimVerdict(body);
        if ("already".equals(verdict.kind)) {
            return state("done", "Pro 升级包已领取过").put("verified", true).put("claimPossible", false);
        }
        if (!"claimed".equals(verdict.kind)) throw new IOException("Pro 升级包领取失败：" + verdict.message);
        double credit = verdict.amount;
        if (before != null) {
            try { Thread.sleep(2000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            Double after = quotaRemaining(account, transport);
            if (after != null && after > before + 0.0001) credit = after - before;
        }
        JSONObject answer = state("claimed", "Pro 升级包领取成功" + (credit > 0 ? "（+" + (long) credit + " 积分）" : "")).put("verified", true);
        if (credit > 0) answer.put("credit", credit).put("unit", "积分");
        return answer;
    }

    /** 额度回读：未领取前的总剩余额度；失败返回 null。 */
    static Double quotaRemaining(JSONObject account, GatewayServer.VendorConnectionFactory transport) {
        try {
            JSONObject response = callUrl(account, QUOTA_URL, "GET", false, transport);
            if (response.optInt("httpStatus", 0) != 200) return null;
            JSONObject data = response.optJSONObject("data");
            if (data == null) data = response;
            if (data == null) return null;
            boolean seen = false;
            double total = 0;
            for (String key : new String[]{"userQuota", "addOnQuota"}) {
                JSONObject pool = data.optJSONObject(key);
                if (pool != null && pool.opt("remaining") != null) { total += number(pool.opt("remaining")); seen = true; }
            }
            JSONArray dedicated = data.optJSONArray("dedicatedResourcePackages");
            for (int i = 0; dedicated != null && i < dedicated.length(); i++) {
                JSONObject pool = dedicated.optJSONObject(i);
                if (pool != null && pool.opt("remaining") != null) { total += number(pool.opt("remaining")); seen = true; }
            }
            JSONObject org = data.optJSONObject("orgResourcePackage");
            if (org != null && org.opt("remaining") != null) { total += number(org.opt("remaining")); seen = true; }
            return seen ? total : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    // ================= claim 结果解析（Qoder-Daily claim_response_verdict） =================

    private static final class Verdict {
        String kind = "error";
        String message = "";
        double amount;
    }

    private static Verdict claimVerdict(JSONObject payload) {
        int http = payload.optInt("httpStatus", 200);
        JSONObject body = payload.optJSONObject("data");
        if (body == null) body = payload;
        String status = firstText(body.optString("status", ""), payload.optString("status", "")).toUpperCase(Locale.ROOT);
        String failure = firstText(body.optString("failureCode", ""), payload.optString("failureCode", ""),
                body.optString("errorCode", ""), payload.optString("errorCode", "")).toUpperCase(Locale.ROOT);
        String result = firstText(body.optString("result", ""), payload.optString("result", "")).toUpperCase(Locale.ROOT);
        String message = firstText(body.optString("message", ""), body.optString("msg", ""),
                payload.optString("message", ""), payload.optString("msg", ""));
        boolean replayed = Boolean.TRUE.equals(body.opt("replayed")) || Boolean.TRUE.equals(payload.opt("replayed"));
        Verdict verdict = new Verdict();
        if (result.contains("ALREADY") || result.contains("REPLAYED")) {
            verdict.kind = "already"; verdict.message = "活动已领取"; return verdict;
        }
        if (http == 409) {
            if (failure.contains("ALREADY") || failure.contains("REPLAYED") || replayed) {
                verdict.kind = "already"; verdict.message = "活动已领取"; return verdict;
            }
            verdict.kind = "error";
            verdict.message = message.isEmpty() ? ("HTTP 409 " + (failure.isEmpty() ? "领取冲突" : failure)) : message;
            return verdict;
        }
        if ("CLAIMED".equals(status) || "GRANTED".equals(status) || "SUCCESS".equals(status)) {
            if (replayed) { verdict.kind = "already"; verdict.message = "活动已领取"; return verdict; }
            String redemption = body.optString("redemptionCode", "");
            JSONObject benefit = body.optJSONObject("benefit");
            if (benefit == null) benefit = payload.optJSONObject("benefit");
            verdict.kind = "claimed";
            verdict.amount = benefit == null ? 0 : number(benefit.opt("amount"));
            verdict.message = !redemption.isEmpty() ? ("已领取兑换券：" + redemption)
                    : (message.isEmpty() ? "领取成功" : message);
            return verdict;
        }
        if ("BLOCKED".equals(status) || "SAME_PERSON_ALREADY_CLAIMED".equals(failure)) {
            verdict.kind = "blocked";
            String known = failureText(failure);
            verdict.message = known != null ? known : (message.isEmpty() ? "领取被阻塞" : message);
            return verdict;
        }
        String known = failureText(failure);
        if (known != null) { verdict.kind = "error"; verdict.message = known; return verdict; }
        if (http >= 200 && http < 300) { verdict.kind = "error"; verdict.message = message.isEmpty() ? "上游未确认成功" : message; return verdict; }
        verdict.kind = "error"; verdict.message = message.isEmpty() ? ("HTTP " + http) : message;
        return verdict;
    }

    private static String failureText(String failure) {
        if (failure == null) return null;
        switch (failure) {
            case "REDEMPTION_CODE_OUT_OF_STOCK": return "今日名额已发完，等待下一轮";
            case "SAME_PERSON_ALREADY_CLAIMED": return "同一设备身份下的其他账号已领取";
            case "CAMPAIGN_NOT_ACTIVE": return "活动尚未开放或已结束";
            case "ACHIEVEMENT_NOT_COMPLETED": return "活动条件尚未完成";
            case "RISK_BLOCKED": return "设备风控未通过";
            case "RISK_DEPENDENCY_UNAVAILABLE": return "设备风控依赖暂不可用";
            default: return null;
        }
    }

    // ================= 工具 =================

    private static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static void setCredit(JSONObject answer, JSONObject source) {
        if (source == null) return;
        JSONObject benefit = source.optJSONObject("benefit");
        Object value = benefit == null ? null : benefit.opt("amount");
        if (value instanceof Number && Double.isFinite(((Number) value).doubleValue()) && ((Number) value).doubleValue() > 0) {
            answer.put("credit", value).put("unit", "积分");
        }
    }

    private static double number(Object value) {
        if (value instanceof Number) {
            double n = ((Number) value).doubleValue();
            return Double.isFinite(n) ? n : 0;
        }
        try { return value == null ? 0 : Double.parseDouble(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String firstText(String... values) {
        if (values == null) return "";
        for (String value : values) if (value != null && !value.trim().isEmpty()) return value.trim();
        return "";
    }

    static int utc8Hour(long now) {
        Calendar calendar = Calendar.getInstance(CN);
        calendar.setTimeInMillis(now);
        return calendar.get(Calendar.HOUR_OF_DAY);
    }

    /** 今日 00:00 ~ 明日 00:00（UTC+8），作为旧接口/Pro 端点的稳定 campaign 窗口。 */
    static long[] dayBounds(long now) {
        Calendar calendar = Calendar.getInstance(CN);
        calendar.setTimeInMillis(now);
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        long start = calendar.getTimeInMillis();
        return new long[]{start, start + DAY_MS};
    }

    private static boolean claimedToday(Object lastClaimedAt, long now) {
        long stamp = AccountRoutingPolicy.time(lastClaimedAt);
        if (stamp <= 0) return false;
        return dayKey(stamp).equals(dayKey(now));
    }

    private static String dayKey(long millis) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(CN);
        return format.format(new Date(millis));
    }

    private static JSONObject callUrl(JSONObject account, String url, String method, boolean jsonBody,
                                      GatewayServer.VendorConnectionFactory transport) throws IOException {
        String access = token(account);
        if (access.isEmpty()) throw new IOException("Missing Qoder campaign credential");
        HttpURLConnection conn = transport.open(url);
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Authorization", "Bearer " + access);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cosy-ClientType", "10");
            conn.setRequestProperty("User-Agent", "Qoder");
            conn.setRequestProperty("Content-Type", "application/json");
            if ("POST".equals(method)) {
                conn.setDoOutput(true);
                byte[] body = (jsonBody ? "{}" : "").getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            JSONObject result = in == null ? null : readJson(in);
            if (result == null) result = new JSONObject();
            result.put("httpStatus", code);
            if (code >= 200 && code < 300 && result.has("code") && !"0".equals(result.optString("code"))) {
                throw new IOException("Campaign returned a business error");
            }
            return result;
        } finally {
            conn.disconnect();
        }
    }

    private static JSONObject readJson(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (out.size() + n > 262144) throw new IOException("Campaign response too large");
                out.write(buffer, 0, n);
            }
            String text = out.toString("UTF-8").trim();
            if (text.isEmpty()) return null;
            JSONTokener parser = new JSONTokener(text);
            Object parsed = parser.nextValue();
            if (!(parsed instanceof JSONObject) || parser.nextClean() != 0) return null;
            return (JSONObject) parsed;
        }
    }
}
