package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 治理页 CSV 导出离线与 HTTP 回归测试：
 * 1) 时间范围：today / 1d / 7d / 30d / day(YYYY-MM-DD) / all 及参数校验；
 * 2) 三类导出：调用流水(all) / 仅失败诊断(failed) / 按模型或供应商用量汇总(summary + TOTAL)；
 * 3) 供应商筛选、UTF-8 BOM、Excel 公式注入中和与安全建议文件名；
 * 4) GatewayServer /api/usage/csv 的 HTTP 200 响应头与 HTTP 400 越界拦截。
 */
public final class UsageCsvExportOfflineTest {
    static int checks = 0;

    static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    static void eq(long got, long want, String why) {
        checks++;
        if (got != want) throw new AssertionError(why + ": " + got + " != " + want);
    }

    static UsageLedger.Row row(long t, String id, String prov, String model, int status,
                               int in, int out, int cacheRead, long ttft, long decMs, int decOut, long ms, String err) {
        UsageLedger.Row r = new UsageLedger.Row();
        r.t = t;
        r.requestId = id;
        r.attempt = 1;
        r.terminal = true;
        r.prov = prov;
        r.model = model;
        r.req = model;
        r.status = status;
        r.usageSource = "known";
        r.inputKnown = true;
        r.outputKnown = true;
        r.in = in;
        r.out = out;
        if (cacheRead >= 0) {
            r.cacheSource = "known";
            r.cacheRead = cacheRead;
            r.cacheInputTokens = in;
        }
        r.ttft = ttft;
        r.decMs = decMs;
        r.decOut = decOut;
        r.ms = ms;
        r.err = err;
        return r;
    }

    static NanoHTTPD.IHTTPSession csvRequest(Map<String, String> params) {
        final Map<String, List<String>> paramMap = new LinkedHashMap<String, List<String>>();
        for (Map.Entry<String, String> e : params.entrySet()) {
            paramMap.put(e.getKey(), Collections.singletonList(e.getValue()));
        }
        return (NanoHTTPD.IHTTPSession) Proxy.newProxyInstance(
                UsageCsvExportOfflineTest.class.getClassLoader(),
                new Class[]{NanoHTTPD.IHTTPSession.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getRemoteIpAddress": return "127.0.0.1";
                        case "getUri": return "/api/usage/csv";
                        case "getMethod": return NanoHTTPD.Method.GET;
                        case "getHeaders": {
                            Map<String, String> h = new HashMap<String, String>();
                            h.put("host", "127.0.0.1:3425");
                            h.put("x-all-in-management", GatewayManagementCredential.get());
                            return h;
                        }
                        case "getParameters": return paramMap;
                        case "getInputStream": return new ByteArrayInputStream(new byte[0]);
                        default: return null;
                    }
                });
    }

    static void expectInvalid(String range, String day, String scope, String provider, String why) {
        try {
            UsageLedger.CsvQuery.of(range, 7, day, scope, "model", provider);
            throw new AssertionError("expected IllegalArgumentException: " + why);
        } catch (IllegalArgumentException expected) {
            checks++;
        }
    }

    public static void main(String[] args) throws Exception {
        TimeZone oldTz = TimeZone.getDefault();
        TimeZone utc = TimeZone.getTimeZone("UTC");
        TimeZone.setDefault(utc);
        try {
            File dir = Files.createTempDirectory("usage-csv-export").toFile();
            UsageLedger.init(dir);

            // 锚定到 UTC 2026-12-05 12:00:00
            Calendar anchor = Calendar.getInstance(utc, Locale.US);
            anchor.set(2026, Calendar.DECEMBER, 5, 12, 0, 0);
            anchor.set(Calendar.MILLISECOND, 0);
            long now = anchor.getTimeInMillis();
            long h = 3600000L;
            long d = 86400000L;

            // 1) 今天成功（含公式注入高危 error/model 文本与负数）
            UsageLedger.record(row(now - 2 * h, "req-today-ok", "workbuddy", "glm-5.3", 200,
                    100, 50, 40, 200, 1000, 50, 1400, ""));
            // 2) 今天失败（错误文本带 =CMD 公式注入）
            UsageLedger.record(row(now - h, "req-today-fail", "workbuddy", "=CMD()!A1", 429,
                    10, 0, 0, -1, -1, 0, 320, "=HYPERLINK(\"http://evil\")"));
            // 3) 昨天（距 now 16h：在 1d 内，但不在 today 内）
            UsageLedger.record(row(now - 16 * h, "req-1d-ok", "openai", "gpt-5.2", 200,
                    300, 200, 100, 300, 2000, 200, 2600, ""));
            // 4) 5 天前（在 7d 内，不在 1d 内；对应 2026-11-30）
            UsageLedger.record(row(now - 5 * d, "req-7d-fail", "openai", "+SUM(1,2)", 502,
                    20, 0, -1, -1, -1, 0, 900, "-evil_formula"));
            // 5) 20 天前（在 30d 内，不在 7d 内；req 含纯负数验证不误加单引号）
            UsageLedger.Row thirtyDayRow = row(now - 20 * d, "req-30d-ok", "minimax", "MiniMax-M2.7", 200,
                    500, 100, 50, 400, 1000, 100, 1500, "");
            thirtyDayRow.req = "-42";
            UsageLedger.record(thirtyDayRow);
            // 6) 40 天前（仅 all 内）
            UsageLedger.record(row(now - 40 * d, "req-all-ok", "minimax", "MiniMax-M2.7", 200,
                    1000, 500, 0, 500, 5000, 500, 6000, ""));

            // A. 范围边界验证
            UsageLedger.CsvResult todayRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("today", 7, "", "all", "model", ""), now, utc);
            check(todayRes.content.startsWith("\uFEFFtime,provider,model,"), "today CSV starts with UTF-8 BOM and header");
            eq(todayRes.rows, 2, "today rows");
            check(todayRes.content.contains("req-today-ok") && todayRes.content.contains("req-today-fail"), "today includes today rows");
            check(!todayRes.content.contains("req-1d-ok"), "today excludes yesterday row");
            check("allin-usage-today-2026-12-05.csv".equals(todayRes.suggestedFileName), "today filename: " + todayRes.suggestedFileName);

            // 公式注入中和验证
            check(todayRes.content.contains("'=CMD()!A1"), "model formula neutralized");
            check(todayRes.content.contains("\"'=HYPERLINK(\"\"http://evil\"\")\""), "error formula neutralized & quoted");

            UsageLedger.CsvResult oneDayRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("1d", 7, "", "all", "model", ""), now, utc);
            eq(oneDayRes.rows, 3, "1d rolling 24h rows");
            check(oneDayRes.content.contains("req-1d-ok") && !oneDayRes.content.contains("req-7d-fail"), "1d rolling window");

            UsageLedger.CsvResult sevenDayRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "all", "model", ""), now, utc);
            eq(sevenDayRes.rows, 4, "7d rows");
            check(sevenDayRes.content.contains("req-7d-fail") && !sevenDayRes.content.contains("req-30d-ok"), "7d window");
            check(sevenDayRes.content.contains("'+SUM(1,2)") && sevenDayRes.content.contains("'-evil_formula"), "+ and - formulas neutralized");

            UsageLedger.CsvResult thirtyDayRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("30d", 7, "", "all", "model", ""), now, utc);
            eq(thirtyDayRes.rows, 5, "30d rows");
            check(thirtyDayRes.content.contains(",-42,"), "plain negative number stays unprefixed");

            UsageLedger.CsvResult allRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("all", 7, "", "all", "model", ""), now, utc);
            eq(allRes.rows, 6, "all rows");
            check(allRes.content.contains("req-all-ok"), "all includes oldest row");

            UsageLedger.CsvResult dayRes = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("day", 7, "2026-11-30", "all", "model", ""), now, utc);
            eq(dayRes.rows, 1, "specific day rows");
            check(dayRes.content.contains("req-7d-fail") && !dayRes.content.contains("req-today-ok"), "specific day isolates 2026-11-30");
            check("allin-usage-day-2026-11-30.csv".equals(dayRes.suggestedFileName), "day filename: " + dayRes.suggestedFileName);

            // B. 仅失败诊断 + 供应商筛选
            UsageLedger.CsvResult failedAll = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "failed", "model", ""), now, utc);
            eq(failedAll.rows, 2, "failed 7d rows");
            check(failedAll.content.contains("req-today-fail") && failedAll.content.contains("req-7d-fail"), "failed includes only failures");
            check(!failedAll.content.contains("req-today-ok") && !failedAll.content.contains("req-1d-ok"), "failed excludes 200 ok");
            check("allin-failed-7d-2026-12-05.csv".equals(failedAll.suggestedFileName), "failed filename");

            UsageLedger.CsvResult failedWb = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "failed", "model", "workbuddy"), now, utc);
            eq(failedWb.rows, 1, "failed workbuddy rows");
            check(failedWb.content.contains("req-today-fail") && !failedWb.content.contains("req-7d-fail"), "provider filter isolates workbuddy");
            check("allin-failed-workbuddy-7d-2026-12-05.csv".equals(failedWb.suggestedFileName), "provider failed filename");

            // C. 按模型 / 按供应商用量汇总 CSV
            UsageLedger.CsvResult sumModel = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "summary", "model", ""), now, utc);
            eq(sumModel.rows, 4, "summary by model group count");
            check(sumModel.content.startsWith("\uFEFFdimension,name,requests,failed,attempts,attempt_failed,input_tokens,output_tokens,cache_read_tokens,cache_write_tokens,reasoning_tokens,total_tokens,cache_hit_rate_pct,avg_ttft_ms,avg_ms,decode_tok_per_sec\n"),
                    "summary header with BOM");
            String[] sumLines = sumModel.content.substring(1).trim().split("\n");
            // 首行数据应按 total_tokens 降序：gpt-5.2 (500) -> glm-5.3 (150) -> +SUM(1,2) (20) -> =CMD()!A1 (10) -> TOTAL (680)
            check(sumLines[1].startsWith("model,gpt-5.2,1,0,1,0,300,200,100,0,0,500,33.3,300,2600,100.0"), "first model row sorted & metrics exact: " + sumLines[1]);
            check(sumLines[2].startsWith("model,glm-5.3,1,0,1,0,100,50,40,0,0,150,40.0,200,1400,50.0"), "second model row exact: " + sumLines[2]);
            check(sumLines[sumLines.length - 1].startsWith("total,TOTAL,4,2,4,2,430,250,140,0,0,680,"), "grand TOTAL row exact: " + sumLines[sumLines.length - 1]);
            check("allin-summary-model-7d-2026-12-05.csv".equals(sumModel.suggestedFileName), "summary model filename");

            UsageLedger.CsvResult sumProv = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "summary", "provider", ""), now, utc);
            eq(sumProv.rows, 2, "summary by provider group count");
            String[] provLines = sumProv.content.substring(1).trim().split("\n");
            check(provLines[1].startsWith("provider,openai,2,1,2,1,320,200,100,0,0,520,"), "openai provider summary: " + provLines[1]);
            check(provLines[2].startsWith("provider,workbuddy,2,1,2,1,110,50,40,0,0,160,"), "workbuddy provider summary: " + provLines[2]);
            check("allin-summary-provider-7d-2026-12-05.csv".equals(sumProv.suggestedFileName), "summary provider filename");

            UsageLedger.CsvResult sumProvFiltered = UsageLedger.exportCsv(
                    UsageLedger.CsvQuery.of("7d", 7, "", "summary", "model", "workbuddy"), now, utc);
            eq(sumProvFiltered.rows, 2, "filtered summary group count");
            check(!sumProvFiltered.content.contains("gpt-5.2") && sumProvFiltered.content.contains("total,TOTAL,2,1,2,1,110,50,40,0,0,160,"),
                    "filtered summary TOTAL matches workbuddy only");

            // D. 参数越界校验（含不存在日历日期 2026-02-31）
            expectInvalid("99d", "", "all", "", "bad range");
            expectInvalid("day", "2026-02-31", "all", "", "impossible calendar day");
            expectInvalid("day", "not-a-date", "all", "", "malformed day");
            expectInvalid("7d", "", "unknown_scope", "", "bad scope");
            expectInvalid("7d", "", "all", "../etc", "bad provider");

            // E. GatewayServer /api/usage/csv 真实端点回归（200 响应头 + 400 非法参数）
            JSONObject cfg = new JSONObject()
                    .put("server", new JSONObject().put("authKey", "fixture"))
                    .put("setup", new JSONObject().put("done", true))
                    .put("providers", new JSONArray());
            GatewayServer server = RoutingSetupOfflineTest.server(cfg);

            Map<String, String> okParams = new LinkedHashMap<String, String>();
            okParams.put("range", "all");
            okParams.put("scope", "summary");
            okParams.put("group", "provider");
            try (NanoHTTPD.Response resp = server.serve(csvRequest(okParams))) {
                eq(resp.getStatus().getRequestStatus(), 200, "HTTP 200 on summary csv");
                check("no-store".equals(resp.getHeader("Cache-Control")), "Cache-Control no-store");
                check("3".equals(resp.getHeader("X-AllIn-Export-Rows")), "X-AllIn-Export-Rows=3");
                check("false".equals(resp.getHeader("X-AllIn-Export-Truncated")), "X-AllIn-Export-Truncated=false");
                String fn = resp.getHeader("X-AllIn-Export-Filename");
                check(fn != null && fn.startsWith("allin-summary-provider-all-") && fn.endsWith(".csv"), "filename header: " + fn);
                String body = new String(resp.getData().readAllBytes(), StandardCharsets.UTF_8);
                check(body.startsWith("\uFEFFdimension,name,") && body.contains("provider,minimax,2,0,2,0,1500,600,"),
                        "HTTP summary body valid: " + body);
            }

            Map<String, String> badParams = new LinkedHashMap<String, String>();
            badParams.put("range", "day");
            badParams.put("day", "2026-02-31");
            try (NanoHTTPD.Response resp = server.serve(csvRequest(badParams))) {
                eq(resp.getStatus().getRequestStatus(), 400, "HTTP 400 on impossible date");
            }

            // 防止静态状态串到后续测试
            UsageLedger.init(null);
            System.out.println("UsageCsvExportOfflineTest PASS (" + checks + " checks)");
        } finally {
            TimeZone.setDefault(oldTz);
        }
    }
}
